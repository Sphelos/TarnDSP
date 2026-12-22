package me.timschneeberger.rootlessjamesdsp.fragment.settings

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ReplacementSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import rikka.shizuku.Shizuku
import me.timschneeberger.rootlessjamesdsp.service.ShizukuSubmixClient
import androidx.lifecycle.lifecycleScope
import androidx.preference.ListPreference
import androidx.preference.Preference
import kotlinx.coroutines.launch
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.interop.BenchmarkManager
import me.timschneeberger.rootlessjamesdsp.preference.MaterialSeekbarPreference
import me.timschneeberger.rootlessjamesdsp.preference.MaterialSwitchPreference
import me.timschneeberger.rootlessjamesdsp.service.BaseAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityAdvisor
import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityAdvisor.StabilitySampleReport
import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityAdvisor.StabilityVerdict
import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityAdvisor.UsageScenario
import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityAdvisor.VerdictSeverity
import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityMonitor
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.HyperOsSoundHelper
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.dpToPx
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.getResourceColor
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.android.ext.android.inject

class SettingsAudioFormatFragment : SettingsBaseFragment() {

    private val encoding by lazy { findPreference<ListPreference>(getString(R.string.key_audioformat_encoding)) }
    private val bufferSize by lazy { findPreference<MaterialSeekbarPreference>(getString(R.string.key_audioformat_buffersize)) }
    private val legacyMode by lazy { findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_processing)) }
    private val benchmark by lazy { findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_optimization_benchmark)) }
    private val benchmarkRefresh by lazy { findPreference<Preference>(getString(R.string.key_audioformat_optimization_refresh)) }
    private val stabilityTuner by lazy { findPreference<Preference>(getString(R.string.key_audioformat_stability_tuner)) }

    private val preferences: Preferences.App by inject()
    private var submixPrefRef: MaterialSwitchPreference? = null
    private var stabilityDialog: AlertDialog? = null
    private var stabilityDialogMode: StabilityDialogMode? = null
    private var runningCountdownView: TextView? = null
    private var runningBlocksView: TextView? = null
    private var runningProgressView: LinearProgressIndicator? = null

    private enum class StabilityDialogMode {
        PICKER,
        RUNNING,
        RESULT,
    }

    private val stabilityListener = object : AudioStabilityMonitor.Listener {
        override fun onStabilityUpdate(
            state: AudioStabilityMonitor.State,
            remainingSec: Int,
            activeBlocks: Int,
            report: StabilitySampleReport?,
            verdict: StabilityVerdict?,
        ) {
            if (!isAdded) return
            updateStabilityPreferenceSummary(state, remainingSec, verdict)
            when (state) {
                AudioStabilityMonitor.State.RUNNING -> {
                    if (stabilityDialog?.isShowing == true && stabilityDialogMode == StabilityDialogMode.RUNNING) {
                        updateRunningDialogViews(remainingSec, activeBlocks)
                    }
                }
                AudioStabilityMonitor.State.FINISHED -> {
                    if (stabilityDialog?.isShowing == true &&
                        stabilityDialogMode == StabilityDialogMode.RUNNING &&
                        report != null &&
                        verdict != null
                    ) {
                        showStabilityResultDialog(report, verdict)
                    }
                }
                AudioStabilityMonitor.State.IDLE -> {
                    if (stabilityDialog?.isShowing == true && stabilityDialogMode == StabilityDialogMode.RUNNING) {
                        dismissStabilityDialog()
                    }
                }
            }
        }
    }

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

    override fun onStart() {
        super.onStart()
        AudioStabilityMonitor.setListener(stabilityListener)
        refreshStabilitySummaryFromMonitor()
    }

    override fun onStop() {
        AudioStabilityMonitor.setListener(null)
        super.onStop()
    }

    override fun onDestroyView() {
        dismissStabilityDialog()
        super.onDestroyView()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermListener)
        super.onDestroy()
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = Constants.PREF_APP
        setPreferencesFromResource(R.xml.app_audio_format_preferences, rootKey)

        // Rootless-only sections: Smart auto-bypass & battery saver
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
        stabilityTuner?.isVisible = isRootless()
        benchmark?.isVisible = true
        benchmarkRefresh?.isVisible = true
        encoding?.parent?.isVisible = true

        refreshStabilitySummaryFromMonitor()
        stabilityTuner?.setOnPreferenceClickListener {
            openStabilityTunerDialog()
            true
        }

        val miSoundPref = findPreference<Preference>(getString(R.string.key_audioformat_misound_shortcut))
        val miSoundAvailable = HyperOsSoundHelper.isMiSoundAvailable(requireContext())
        miSoundPref?.isVisible = miSoundAvailable
        miSoundPref?.parent?.isVisible = miSoundAvailable
        miSoundPref?.setOnPreferenceClickListener {
            HyperOsSoundHelper.openMiSoundSettings(requireContext())
            true
        }

        // Rootless: Hide audio processing category
        legacyMode?.parent?.isVisible = false

        fun runBenchmark() = context?.let { ctx ->
            BenchmarkManager.runBenchmarks(ctx) {
                if (!isAdded || view == null) return@runBenchmarks
                viewLifecycleOwner.lifecycleScope.launch {
                    if (!isAdded || view == null) return@launch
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

    private fun refreshStabilitySummaryFromMonitor() {
        val state = when {
            AudioStabilityMonitor.isRunning -> AudioStabilityMonitor.State.RUNNING
            AudioStabilityMonitor.lastVerdict != null -> AudioStabilityMonitor.State.FINISHED
            else -> AudioStabilityMonitor.State.IDLE
        }
        updateStabilityPreferenceSummary(state, AudioStabilityMonitor.remainingSec, AudioStabilityMonitor.lastVerdict)
    }

    private fun updateStabilityPreferenceSummary(
        state: AudioStabilityMonitor.State,
        remainingSec: Int,
        verdict: StabilityVerdict?,
    ) {
        val pref = stabilityTuner ?: return
        pref.summary = when {
            state == AudioStabilityMonitor.State.RUNNING ->
                getString(R.string.stability_tuner_summary_running, remainingSec)
            verdict != null ->
                getString(R.string.stability_tuner_summary_last, verdict.headline)
            else ->
                getString(R.string.stability_tuner_summary_idle)
        }
    }

    private fun openStabilityTunerDialog() {
        val lastReport = AudioStabilityMonitor.lastReport
        val lastVerdict = AudioStabilityMonitor.lastVerdict
        when {
            AudioStabilityMonitor.isRunning ->
                showStabilityRunningDialog(
                    AudioStabilityMonitor.remainingSec,
                    AudioStabilityMonitor.getActiveBlocksSnapshot(),
                )
            AudioStabilityMonitor.hasUnseenVerdict && lastReport != null && lastVerdict != null ->
                showStabilityResultDialog(lastReport, lastVerdict)
            else ->
                showStabilityPickerDialog()
        }
    }

    private fun showStabilityPickerDialog() {
        val ctx = context ?: return
        dismissStabilityDialog()

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24.dpToPx, 8.dpToPx, 24.dpToPx, 8.dpToPx)
        }

        val intro = TextView(ctx).apply {
            text = getString(R.string.stability_tuner_intro)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(ctx.getResourceColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            setLineSpacing(0f, 1.2f)
        }
        container.addView(intro)

        val radioGroup = RadioGroup(ctx).apply {
            orientation = RadioGroup.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = 14.dpToPx
            }
        }

        val options = listOf(
            Triple(UsageScenario.POCKET_SCREEN_OFF, R.string.stability_tuner_scenario_pocket, R.string.stability_tuner_scenario_pocket_desc),
            Triple(UsageScenario.EVERYDAY_SCROLLING, R.string.stability_tuner_scenario_scrolling, R.string.stability_tuner_scenario_scrolling_desc),
            Triple(UsageScenario.GAMING_HEAVY, R.string.stability_tuner_scenario_gaming, R.string.stability_tuner_scenario_gaming_desc),
        )
        val initialScenario = AudioStabilityMonitor.currentScenario
        val buttonIds = HashMap<Int, UsageScenario>()

        for ((scenario, titleRes, descRes) in options) {
            val id = View.generateViewId()
            buttonIds[id] = scenario
            val radio = RadioButton(ctx).apply {
                this.id = id
                text = SpannableStringBuilder(getString(titleRes)).apply {
                    append("\n")
                    val start = length
                    append(getString(descRes))
                    setSpan(
                        android.text.style.ForegroundColorSpan(
                            ctx.getResourceColor(com.google.android.material.R.attr.colorOnSurfaceVariant)
                        ),
                        start,
                        length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                    setSpan(
                        android.text.style.RelativeSizeSpan(0.86f),
                        start,
                        length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
                setTextColor(ctx.getResourceColor(com.google.android.material.R.attr.colorOnSurface))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding(6.dpToPx, 10.dpToPx, 4.dpToPx, 10.dpToPx)
                isChecked = scenario == initialScenario
            }
            radioGroup.addView(radio)
        }
        container.addView(radioGroup)

        val scroll = ScrollView(ctx).apply { addView(container) }
        val builder = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.stability_tuner_title)
            .setView(scroll)
            .setPositiveButton(R.string.stability_tuner_start) { _, _ ->
                if (BaseAudioProcessorService.activeServices <= 0) {
                    showServiceOffDialog()
                    return@setPositiveButton
                }
                val selected = buttonIds[radioGroup.checkedRadioButtonId] ?: UsageScenario.EVERYDAY_SCROLLING
                AudioStabilityMonitor.start(ctx, selected)
                showStabilityRunningDialog(AudioStabilityMonitor.TEST_DURATION_SEC, 0)
            }
            .setNegativeButton(android.R.string.cancel, null)

        val lastReport = AudioStabilityMonitor.lastReport
        val lastVerdict = AudioStabilityMonitor.lastVerdict
        if (lastReport != null && lastVerdict != null) {
            builder.setNeutralButton(R.string.stability_tuner_view_last) { _, _ ->
                showStabilityResultDialog(lastReport, lastVerdict)
            }
        }

        stabilityDialogMode = StabilityDialogMode.PICKER
        stabilityDialog = builder.show()
    }

    private fun showServiceOffDialog() {
        val ctx = context ?: return
        dismissStabilityDialog()
        stabilityDialogMode = null
        stabilityDialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.stability_tuner_service_off_title)
            .setMessage(R.string.stability_tuner_service_off_body)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showStabilityRunningDialog(remainingSec: Int, activeBlocks: Int) {
        val ctx = context ?: return
        dismissStabilityDialog()

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24.dpToPx, 12.dpToPx, 24.dpToPx, 8.dpToPx)
        }

        val countdown = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(ctx.getResourceColor(com.google.android.material.R.attr.colorPrimary))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        runningCountdownView = countdown
        container.addView(countdown)

        val progress = LinearProgressIndicator(ctx).apply {
            max = AudioStabilityMonitor.TEST_DURATION_SEC
            isIndeterminate = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = 14.dpToPx
                bottomMargin = 14.dpToPx
            }
        }
        runningProgressView = progress
        container.addView(progress)

        val blocksText = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(ctx.getResourceColor(com.google.android.material.R.attr.colorOnSurface))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        runningBlocksView = blocksText
        container.addView(blocksText)

        val subtitle = TextView(ctx).apply {
            text = getString(R.string.stability_tuner_running_subtitle)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(ctx.getResourceColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            setLineSpacing(0f, 1.2f)
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = 12.dpToPx
            }
        }
        container.addView(subtitle)

        updateRunningDialogViews(remainingSec, activeBlocks)

        stabilityDialogMode = StabilityDialogMode.RUNNING
        stabilityDialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.stability_tuner_running_title)
            .setView(container)
            .setNeutralButton(R.string.stability_tuner_run_in_background, null)
            .setNegativeButton(R.string.stability_tuner_stop_cancel) { _, _ ->
                AudioStabilityMonitor.cancel()
            }
            .show()
    }

    private fun updateRunningDialogViews(remainingSec: Int, activeBlocks: Int) {
        val safeRemaining = remainingSec.coerceIn(0, AudioStabilityMonitor.TEST_DURATION_SEC)
        runningCountdownView?.text = getString(R.string.stability_tuner_running_countdown, safeRemaining)
        runningProgressView?.setProgressCompat(AudioStabilityMonitor.TEST_DURATION_SEC - safeRemaining, true)
        runningBlocksView?.text = if (activeBlocks > 0) {
            getString(R.string.stability_tuner_running_blocks, activeBlocks)
        } else {
            getString(R.string.stability_tuner_running_waiting)
        }
    }

    private fun showStabilityResultDialog(report: StabilitySampleReport, verdict: StabilityVerdict) {
        val ctx = context ?: return
        AudioStabilityMonitor.markVerdictSeen(ctx)
        dismissStabilityDialog()

        val accentColor = when (verdict.severity) {
            VerdictSeverity.EXCELLENT,
            VerdictSeverity.GOOD -> ctx.getResourceColor(com.google.android.material.R.attr.colorPrimary)
            VerdictSeverity.TIGHT -> Color.parseColor("#E08E00")
            VerdictSeverity.WARNING -> ctx.getResourceColor(com.google.android.material.R.attr.colorError)
            VerdictSeverity.INSUFFICIENT_AUDIO -> ctx.getResourceColor(com.google.android.material.R.attr.colorOnSurfaceVariant)
        }

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24.dpToPx, 10.dpToPx, 24.dpToPx, 8.dpToPx)
        }

        val scenarioBadge = TextView(ctx).apply {
            text = AudioStabilityAdvisor.formatScenarioName(report.scenario)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(accentColor)
        }
        container.addView(scenarioBadge)

        val statsPill = TextView(ctx).apply {
            text = AudioStabilityAdvisor.formatSummaryLine(report)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(ctx.getResourceColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            setPadding(12.dpToPx, 8.dpToPx, 12.dpToPx, 8.dpToPx)
            background = GradientDrawable().apply {
                setColor(ctx.getResourceColor(com.google.android.material.R.attr.colorSurfaceVariant))
                cornerRadius = 10.dpToPx.toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = 10.dpToPx
                bottomMargin = 12.dpToPx
            }
        }
        container.addView(statsPill)

        val bodyView = TextView(ctx).apply {
            text = verdict.body
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTextColor(ctx.getResourceColor(com.google.android.material.R.attr.colorOnSurface))
            setLineSpacing(0f, 1.25f)
        }
        container.addView(bodyView)

        val tipText = verdict.tip
        if (!tipText.isNullOrBlank()) {
            val tipView = TextView(ctx).apply {
                text = tipText
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(ctx.getResourceColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
                setLineSpacing(0f, 1.2f)
                setPadding(12.dpToPx, 10.dpToPx, 12.dpToPx, 10.dpToPx)
                background = GradientDrawable().apply {
                    setColor(ctx.getResourceColor(com.google.android.material.R.attr.colorSurfaceVariant))
                    cornerRadius = 10.dpToPx.toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = 12.dpToPx
                }
            }
            container.addView(tipView)
        }

        val scroll = ScrollView(ctx).apply { addView(container) }
        val builder = MaterialAlertDialogBuilder(ctx)
            .setTitle(verdict.headline)
            .setView(scroll)
            .setNeutralButton(R.string.stability_tuner_run_again) { _, _ ->
                showStabilityPickerDialog()
            }

        val recommended = verdict.recommendedBufferSamples
        if (recommended != null && AudioStabilityAdvisor.isValidBufferSize(recommended)) {
            val formatted = AudioStabilityAdvisor.formatSamples(recommended)
            builder.setPositiveButton(getString(R.string.stability_tuner_apply_buffer, formatted)) { _, _ ->
                applyRecommendedBuffer(recommended)
            }
            builder.setNegativeButton(R.string.stability_tuner_done, null)
        } else {
            builder.setPositiveButton(R.string.stability_tuner_done, null)
        }

        stabilityDialogMode = StabilityDialogMode.RESULT
        stabilityDialog = builder.show()
    }

    private fun applyRecommendedBuffer(samples: Int) {
        val target = samples.toFloat()
        preferences.set(R.string.key_audioformat_buffersize, target)
        bufferSize?.setValue(target)
        val formatted = AudioStabilityAdvisor.formatSamples(samples)
        context?.toast(getString(R.string.stability_tuner_applied_toast, formatted), false)
        Handler(Looper.getMainLooper()).post {
            context?.sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_HARD_REBOOT_CORE))
        }
    }

    private fun dismissStabilityDialog() {
        runningCountdownView = null
        runningBlocksView = null
        runningProgressView = null
        stabilityDialogMode = null
        stabilityDialog?.dismiss()
        stabilityDialog = null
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