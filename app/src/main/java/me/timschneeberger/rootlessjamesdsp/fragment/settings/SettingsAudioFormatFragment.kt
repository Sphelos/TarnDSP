package me.timschneeberger.rootlessjamesdsp.fragment.settings

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ReplacementSpan
import rikka.shizuku.Shizuku
import me.timschneeberger.rootlessjamesdsp.service.ShizukuSubmixClient
import androidx.preference.ListPreference
import androidx.preference.Preference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.OnboardingActivity
import me.timschneeberger.rootlessjamesdsp.interop.BenchmarkManager
import me.timschneeberger.rootlessjamesdsp.preference.MaterialSeekbarPreference
import me.timschneeberger.rootlessjamesdsp.preference.MaterialSwitchPreference
import me.timschneeberger.rootlessjamesdsp.service.RootAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.requestIgnoreBatteryOptimizations
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.PermissionExtensions.hasDumpPermission
import me.timschneeberger.rootlessjamesdsp.utils.isRoot
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.android.ext.android.inject
import timber.log.Timber

class SettingsAudioFormatFragment : SettingsBaseFragment() {

    private val encoding by lazy { findPreference<ListPreference>(getString(R.string.key_audioformat_encoding)) }
    private val bufferSize by lazy { findPreference<MaterialSeekbarPreference>(getString(R.string.key_audioformat_buffersize)) }
    private val legacyMode by lazy { findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_processing)) }
    private val enhancedMode by lazy { findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_enhanced_processing)) }
    private val enhancedModeInfo by lazy { findPreference<Preference>(getString(R.string.key_audioformat_enhanced_processing_info)) }
    private val benchmark by lazy { findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_optimization_benchmark)) }
    private val benchmarkRefresh by lazy { findPreference<Preference>(getString(R.string.key_audioformat_optimization_refresh)) }

    private val preferences: Preferences.App by inject()
    private var submixPrefRef: MaterialSwitchPreference? = null

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == 2001) {
            Handler(Looper.getMainLooper()).post {
                val ctx = context ?: return@post
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    submixPrefRef?.isChecked = true
                    ctx.toast("Shizuku Submix permission granted!", false)
                } else {
                    submixPrefRef?.isChecked = false
                    ctx.toast(R.string.shizuku_submix_unavailable, false)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Shizuku.addRequestPermissionResultListener(shizukuPermListener)
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermListener)
        super.onDestroy()
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = Constants.PREF_APP
        setPreferencesFromResource(R.xml.app_audio_format_preferences, rootKey)

        // Rootless-only sections: Live notification monitor & Smart auto-bypass
        findPreference<Preference>(getString(R.string.key_notif_live_monitor))?.parent?.isVisible = isRootless()
        findPreference<Preference>(getString(R.string.key_audioformat_bypass_games))?.parent?.isVisible = isRootless()
        findPreference<Preference>(getString(R.string.key_powersave_suspend))?.isVisible = isRootless()
        val submixPref = findPreference<MaterialSwitchPreference>(getString(R.string.key_shizuku_submix_mode))
        submixPrefRef = submixPref
        submixPref?.parent?.isVisible = isRootless()
        submixPref?.title = buildTestBadgedTitle(getString(R.string.shizuku_submix_title), "TEST")
        submixPref?.setOnPreferenceChangeListener { _, newValue ->
            val enable = newValue as? Boolean ?: false
            if (enable && !ShizukuSubmixClient.isShizukuReady()) {
                try {
                    if (Shizuku.pingBinder() && !Shizuku.isPreV11() &&
                        Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                    ) {
                        Shizuku.requestPermission(2001)
                    } else {
                        requireContext().toast(R.string.shizuku_submix_unavailable, false)
                    }
                } catch (_: Throwable) {
                    requireContext().toast(R.string.shizuku_submix_unavailable, false)
                }
            }
            if (me.timschneeberger.rootlessjamesdsp.service.BaseAudioProcessorService.activeServices > 0 &&
                android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q
            ) {
                me.timschneeberger.rootlessjamesdsp.service.RootlessAudioProcessorService.stop(requireContext())
            }
            true
        }

        // Root: Hide audio format & benchmark items
        encoding?.isVisible = isRootless()
        bufferSize?.isVisible = isRootless()
        benchmark?.isVisible = !isRoot()
        benchmarkRefresh?.isVisible = !isRoot()
        encoding?.parent?.isVisible = !isRoot()

        // Rootless: Hide audio processing category
        legacyMode?.parent?.isVisible = isRoot()
        legacyMode?.setOnPreferenceChangeListener { _, newValue ->
            if (!(newValue as Boolean))
                requireContext().requestIgnoreBatteryOptimizations()
            else
                enhancedMode?.isChecked = false

            RootAudioProcessorService.updateLegacyMode(requireContext(), newValue)
            true
        }
        enhancedMode?.setOnPreferenceChangeListener { _, newValue ->
            if (newValue as Boolean) {
                // Check DUMP permissions
                if(!requireContext().hasDumpPermission()) {
                    Timber.i("Launching enhanced processing onboarding")

                    Intent(requireContext(), OnboardingActivity::class.java).let {
                        it.putExtra(OnboardingActivity.EXTRA_ROOT_SETUP_DUMP_PERM, true)
                        startActivity(it)
                    }
                    return@setOnPreferenceChangeListener false
                }

                RootAudioProcessorService.startServiceEnhanced(requireContext())
            }
            else {
                requireContext().toast(R.string.audio_format_media_apps_need_restart)
                RootAudioProcessorService.stopService(requireContext())
            }
            true
        }
        enhancedModeInfo?.setOnPreferenceClickListener {
            context?.showAlert(
                R.string.audio_format_enhanced_processing_info_title,
                R.string.audio_format_enhanced_processing_info_content
            )
            true
        }

        fun runBenchmark() = context?.let { ctx ->
            BenchmarkManager.runBenchmarks(ctx) {
                CoroutineScope(Dispatchers.Main).launch {
                    benchmark?.isChecked = BenchmarkManager.hasBenchmarksCached()
                }
            }
        }

        benchmark?.isChecked = BenchmarkManager.hasBenchmarksCached()
        benchmark?.setOnPreferenceChangeListener { _, newValue ->
            if(newValue as Boolean)
                runBenchmark()
            else
                BenchmarkManager.clearBenchmarks()
            true
        }
        benchmarkRefresh?.setOnPreferenceClickListener {
            runBenchmark()
            true
        }

        bufferSize?.setDefaultValue(preferences.getDefault<Float>(R.string.key_audioformat_buffersize))
        bufferSize?.setOnPreferenceChangeListener { _, newValue ->
            if((newValue as Float) <= 1024){
                requireContext().toast(R.string.audio_format_buffer_size_warning_low_value, false)
            }
            // Post so SharedPreferences persists the new value before the service restarts
            Handler(Looper.getMainLooper()).post {
                context?.sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_HARD_REBOOT_CORE))
            }
            true
        }
        encoding?.setOnPreferenceChangeListener { _, _ ->
            Handler(Looper.getMainLooper()).post {
                context?.sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_HARD_REBOOT_CORE))
            }
            true
        }
    }

    private fun buildTestBadgedTitle(title: String, tag: String): CharSequence {
        val density = resources.displayMetrics.density
        val sb = SpannableStringBuilder(title).append("  ")
        val start = sb.length
        sb.append(tag)
        sb.setSpan(
            RoundedRedTagSpan(
                bgColor = Color.parseColor("#C62828"),
                textColor = Color.parseColor("#FFF5F5"),
                padH = 6f * density,
                padV = 2f * density,
                cornerRadius = 5f * density,
                textScale = 0.68f,
            ),
            start,
            sb.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        return sb
    }

    private class RoundedRedTagSpan(
        private val bgColor: Int,
        private val textColor: Int,
        private val padH: Float,
        private val padV: Float,
        private val cornerRadius: Float,
        private val textScale: Float,
    ) : ReplacementSpan() {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = bgColor
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textColor
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        private val rect = RectF()

        override fun getSize(
            paint: Paint,
            text: CharSequence,
            start: Int,
            end: Int,
            fm: Paint.FontMetricsInt?,
        ): Int {
            textPaint.textSize = paint.textSize * textScale
            val labelWidth = textPaint.measureText(text, start, end)
            return (labelWidth + padH * 2f).toInt()
        }

        override fun draw(
            canvas: Canvas,
            text: CharSequence,
            start: Int,
            end: Int,
            x: Float,
            top: Int,
            y: Int,
            bottom: Int,
            paint: Paint,
        ) {
            textPaint.textSize = paint.textSize * textScale
            val labelWidth = textPaint.measureText(text, start, end)
            val pfm = paint.fontMetrics
            val tfm = textPaint.fontMetrics
            val centerY = y + (pfm.ascent + pfm.descent) * 0.5f
            val tagHeight = (tfm.descent - tfm.ascent) + padV * 2f
            rect.set(
                x,
                centerY - tagHeight * 0.5f,
                x + labelWidth + padH * 2f,
                centerY + tagHeight * 0.5f,
            )
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, bgPaint)
            val textBaseline = centerY - (tfm.ascent + tfm.descent) * 0.5f
            canvas.drawText(text, start, end, x + padH, textBaseline, textPaint)
        }
    }

    companion object {
        fun newInstance(): SettingsAudioFormatFragment {
            return SettingsAudioFormatFragment()
        }
    }
}