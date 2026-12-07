package me.timschneeberger.rootlessjamesdsp.fragment

import android.animation.LayoutTransition
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.databinding.FragmentDspBinding
import me.timschneeberger.rootlessjamesdsp.model.preset.Preset
import me.timschneeberger.rootlessjamesdsp.service.BaseAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.service.RootlessAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.broadcastPresetLoadEvent
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.dpToPx
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.resolveColorAttribute
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

class DspFragment : Fragment(), SharedPreferences.OnSharedPreferenceChangeListener {
    private val prefsApp: Preferences.App by inject()
    private val prefsVar: Preferences.Var by inject()

    private lateinit var binding: FragmentDspBinding
    private var updateNoticeOnClick: (() -> Unit)? = null
    private var updateNoticeOnCloseClick: (() -> Unit)? = null

    private var deviceProfilesAttached = false
    private var advancedFragmentsAttached = false
    private var activeQuickPresetName: String? = null
    private var lastPresetNames: List<String> = emptyList()

    private val presetChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Constants.ACTION_PRESET_LOADED) {
                refreshQuickPresetStrip(force = true)
            }
        }
    }

    private val hudHandler = Handler(Looper.getMainLooper())
    private var lastHudStatus: String? = null
    private var lastHudMetrics: String? = null
    private var lastHudBypass: String? = null
    private var lastHudDrops: String? = null
    private var lastHudClipText: String? = null
    private var lastHudDotState: Int = -1
    private val hudTick = object : Runnable {
        override fun run() {
            updateLiveHud()
            hudHandler.postDelayed(this, 180L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefsApp.registerOnSharedPreferenceChangeListener(this)
        requireContext().registerLocalReceiver(presetChangeReceiver, IntentFilter(Constants.ACTION_PRESET_LOADED))
        super.onCreate(savedInstanceState)
    }

    override fun onResume() {
        super.onResume()
        refreshQuickPresetStrip(force = false)
        if (isRootless() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            RootlessAudioProcessorService.liveHudActive = true
            hudHandler.removeCallbacks(hudTick)
            hudHandler.post(hudTick)
        }
    }

    override fun onPause() {
        hudHandler.removeCallbacks(hudTick)
        if (isRootless() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            RootlessAudioProcessorService.liveHudActive = false
        }
        super.onPause()
    }

    private fun updateLiveHud() {
        if (!::binding.isInitialized || !isAdded) return
        if (!isRootless() || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || BaseAudioProcessorService.activeServices <= 0) {
            binding.liveTelemetryCard.isVisible = false
            return
        }
        binding.liveTelemetryCard.isVisible = true
        val bypassed = RootlessAudioProcessorService.liveBypassed
        val idle = RootlessAudioProcessorService.liveIdleGated
        val sr = RootlessAudioProcessorService.liveSampleRate
        val lat = RootlessAudioProcessorService.liveLatencyMs
        val peakL = RootlessAudioProcessorService.livePeakLeftDb
        val peakR = RootlessAudioProcessorService.livePeakRightDb
        val limGr = RootlessAudioProcessorService.liveLimiterGrDb
        val clip = RootlessAudioProcessorService.liveClipping
        val underruns = RootlessAudioProcessorService.liveUnderruns

        val dotState = when {
            bypassed -> 2
            idle -> 1
            else -> 0
        }
        if (dotState != lastHudDotState) {
            lastHudDotState = dotState
            val ctx = requireContext()
            val dotColor = when (dotState) {
                2 -> ctx.resolveColorAttribute(com.google.android.material.R.attr.colorSecondary)
                1 -> ctx.resolveColorAttribute(com.google.android.material.R.attr.colorOutline)
                else -> ctx.resolveColorAttribute(com.google.android.material.R.attr.colorPrimary)
            }
            binding.hudStatusDot.backgroundTintList = ColorStateList.valueOf(dotColor)
            binding.hudStatusText.setTextColor(dotColor)
        }

        val statusStr = when {
            bypassed -> getString(R.string.hud_status_bypassed)
            idle -> getString(R.string.hud_status_idle)
            else -> getString(R.string.hud_status_active)
        }
        if (statusStr != lastHudStatus) {
            lastHudStatus = statusStr
            binding.hudStatusText.text = statusStr
        }

        val submixTag = if (RootlessAudioProcessorService.liveSubmixActive) " · Submix" else ""
        val dropsStr = "· $underruns drops$submixTag"
        if (dropsStr != lastHudDrops) {
            lastHudDrops = dropsStr
            binding.hudUnderrunBadge.text = dropsStr
        }

        val showClip = clip && !idle
        if (binding.hudClipBadge.isVisible != showClip) {
            binding.hudClipBadge.isVisible = showClip
        }
        if (showClip) {
            val clipText = if (limGr <= -2.5f) {
                "LIM ${limGr.roundToInt()}dB"
            } else {
                getString(R.string.hud_clip_badge)
            }
            if (clipText != lastHudClipText) {
                lastHudClipText = clipText
                binding.hudClipBadge.text = clipText
            }
        }

        val bypassStr = getString(if (bypassed) R.string.action_resume_dsp else R.string.action_bypass)
        if (bypassStr != lastHudBypass) {
            lastHudBypass = bypassStr
            binding.hudBypassBtn.text = bypassStr
        }

        val srStr = if (sr > 0) {
            if (sr % 1000 == 0) "${sr / 1000}k" else String.format(Locale.ENGLISH, "%.1fk", sr / 1000f)
        } else "--k"
        val latStr = if (lat > 0f) String.format(Locale.ENGLISH, "%.0fms", lat) else "--ms"
        val peakStr = if (idle) "standby" else String.format(Locale.ENGLISH, "L %+.0f / R %+.0f dB", peakL, peakR)
        val metricsStr = "$srStr · $latStr · $peakStr"
        if (metricsStr != lastHudMetrics) {
            lastHudMetrics = metricsStr
            binding.hudMetricsText.text = metricsStr
        }
    }

    override fun onDestroy() {
        hudHandler.removeCallbacks(hudTick)
        prefsApp.unregisterOnSharedPreferenceChangeListener(this)
        try { requireContext().unregisterLocalReceiver(presetChangeReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun refreshQuickPresetStrip(force: Boolean) {
        if (!::binding.isInitialized || !isAdded) return
        val appCtx = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val presetFiles = withContext(Dispatchers.IO) {
                val dir = File(appCtx.getExternalFilesDir(null), "Presets")
                dir.listFiles { f -> f.isFile && f.extension.equals("tar", ignoreCase = true) }
                    ?.sortedBy { it.nameWithoutExtension.lowercase(Locale.ROOT) }
                    ?: emptyList()
            }
            if (!isAdded || !::binding.isInitialized) return@launch
            val names = presetFiles.map { it.nameWithoutExtension }
            if (!force && names == lastPresetNames) return@launch
            lastPresetNames = names

            if (presetFiles.isEmpty()) {
                binding.quickPresetStrip.isVisible = false
                return@launch
            }

            val ctx = requireContext()
            val surfaceColor = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorSurface)
            val primaryColor = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorPrimary)
            val outlineColor = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorOutlineVariant)
            val onSurface = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorOnSurface)
            val primaryContainer = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorPrimaryContainer)

            binding.quickPresetChips.removeAllViews()
            presetFiles.forEach { file ->
                val label = file.nameWithoutExtension
                val isActive = label == activeQuickPresetName
                val chip = Chip(ctx).apply {
                    text = label
                    isCheckable = true
                    isChecked = isActive
                    chipMinHeight = 32.dpToPx.toFloat()
                    chipCornerRadius = 10.dpToPx.toFloat()
                    chipStrokeWidth = 1.dpToPx.toFloat()
                    chipStrokeColor = ColorStateList.valueOf(if (isActive) primaryColor else outlineColor)
                    chipBackgroundColor = ColorStateList.valueOf(if (isActive) primaryContainer else surfaceColor)
                    setTextColor(if (isActive) primaryColor else onSurface)
                    textSize = 12f
                    setEnsureMinTouchTargetSize(false)
                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        loadQuickPreset(file.name, label)
                    }
                }
                binding.quickPresetChips.addView(chip)
            }
            binding.quickPresetStrip.isVisible = true
        }
    }

    private fun loadQuickPreset(fileName: String, displayName: String) {
        val ctx = context ?: return
        activeQuickPresetName = displayName
        viewLifecycleOwner.lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                try {
                    Preset(fileName).load()
                    true
                } catch (ex: Exception) {
                    Timber.e(ex, "Quick preset load failed: $fileName")
                    false
                }
            }
            if (!isAdded) return@launch
            if (loaded) {
                ctx.broadcastPresetLoadEvent()
                ctx.toast(getString(R.string.filelibrary_preset_loaded, displayName), false)
                refreshQuickPresetStrip(force = true)
            } else {
                ctx.toast(getString(R.string.filelibrary_preset_load_failed, displayName), false)
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        binding = FragmentDspBinding.inflate(layoutInflater, container, false)

        binding.translationNotice.setOnCloseClickListener(::hideTranslationNotice)
        binding.translationNotice.setOnRootClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://crowdin.com/project/rootlessjamesdsp")))
            hideTranslationNotice()
        }

        binding.updateNotice.setOnCloseClickListener {
            updateNoticeOnCloseClick?.invoke()
        }
        binding.updateNotice.setOnRootClickListener {
            updateNoticeOnClick?.invoke()
        }

        binding.hudBypassBtn.setOnClickListener {
            requireContext().sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_TOGGLE_BYPASS))
            hudHandler.postDelayed({ updateLiveHud() }, 50L)
        }

        binding.easyModeShowAllBtn.setOnClickListener {
            prefsApp.set(R.string.key_appearance_advanced_mode, true)
        }

        binding.translationNotice.isVisible =
            prefsVar.get<Long>(R.string.key_snooze_translation_notice) < (System.currentTimeMillis() / 1000L) &&
                !Locale.getDefault().language.equals("en")
        binding.updateNotice.isVisible = false

        val transition = LayoutTransition()
        transition.enableTransitionType(LayoutTransition.CHANGING)
        binding.cardContainer.layoutTransition = transition

        // Attach ONLY the core 7 Easy-mode DSP cards at startup (cuts cold-start RecyclerViews in half!)
        val tx = childFragmentManager.beginTransaction()
        if (childFragmentManager.findFragmentById(R.id.card_output_control) == null) {
            tx.replace(R.id.card_output_control, PreferenceGroupFragment.newInstance(Constants.PREF_OUTPUT, R.xml.dsp_output_control_preferences))
                .replace(R.id.card_bass, PreferenceGroupFragment.newInstance(Constants.PREF_BASS, R.xml.dsp_bass_preferences))
                .replace(R.id.card_peq, PreferenceGroupFragment.newInstance(Constants.PREF_PEQ, R.xml.dsp_parametriceq_preferences))
                .replace(R.id.card_convolver, PreferenceGroupFragment.newInstance(Constants.PREF_CONVOLVER, R.xml.dsp_convolver_preferences))
                .replace(R.id.card_tube, PreferenceGroupFragment.newInstance(Constants.PREF_TUBE, R.xml.dsp_tube_preferences))
                .replace(R.id.card_stereowide, PreferenceGroupFragment.newInstance(Constants.PREF_STEREOWIDE, R.xml.dsp_stereowide_preferences))
                .replace(R.id.card_crossfeed, PreferenceGroupFragment.newInstance(Constants.PREF_CROSSFEED, R.xml.dsp_crossfeed_preferences))
        }
        deviceProfilesAttached = childFragmentManager.findFragmentById(R.id.card_device_profiles) != null
        advancedFragmentsAttached = childFragmentManager.findFragmentById(R.id.card_compressor) != null
        tx.commit()

        // Apply visibility and lazily attach optional/studio fragments only when enabled
        arrayOf(
            R.string.key_device_profiles_enable,
            R.string.key_appearance_advanced_mode,
        ).forEach {
            onSharedPreferenceChanged(null, getString(it))
        }

        return binding.root
    }

    private fun ensureDeviceProfilesAttached() {
        if (deviceProfilesAttached || !isAdded) return
        deviceProfilesAttached = true
        childFragmentManager.beginTransaction()
            .replace(R.id.card_device_profiles, DeviceProfilesCardFragment.newInstance())
            .commitAllowingStateLoss()
    }

    private fun ensureAdvancedFragmentsAttached() {
        if (advancedFragmentsAttached || !isAdded) return
        advancedFragmentsAttached = true
        childFragmentManager.beginTransaction()
            .replace(R.id.card_compressor, PreferenceGroupFragment.newInstance(Constants.PREF_COMPANDER, R.xml.dsp_compander_preferences))
            .replace(R.id.card_eq, PreferenceGroupFragment.newInstance(Constants.PREF_EQ, R.xml.dsp_equalizer_preferences))
            .replace(R.id.card_geq, PreferenceGroupFragment.newInstance(Constants.PREF_GEQ, R.xml.dsp_graphiceq_preferences))
            .replace(R.id.card_ddc, PreferenceGroupFragment.newInstance(Constants.PREF_DDC, R.xml.dsp_ddc_preferences))
            .replace(R.id.card_liveprog, PreferenceGroupFragment.newInstance(Constants.PREF_LIVEPROG, R.xml.dsp_liveprog_preferences))
            .replace(R.id.card_reverb, PreferenceGroupFragment.newInstance(Constants.PREF_REVERB, R.xml.dsp_reverb_preferences))
            .commitAllowingStateLoss()
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (!::binding.isInitialized) return
        when (key) {
            getString(R.string.key_device_profiles_enable) -> {
                val enabled = prefsApp.get<Boolean>(R.string.key_device_profiles_enable)
                if (enabled) ensureDeviceProfilesAttached()
                (binding.cardDeviceProfiles.parent as ViewGroup).isVisible = enabled
            }
            getString(R.string.key_appearance_advanced_mode) -> {
                val showAdvanced = prefsApp.get<Boolean>(R.string.key_appearance_advanced_mode)
                if (showAdvanced) ensureAdvancedFragmentsAttached()
                listOf(
                    binding.cardCompressor,
                    binding.cardEq,
                    binding.cardGeq,
                    binding.cardDdc,
                    binding.cardLiveprog,
                    binding.cardReverb,
                ).forEach { container ->
                    (container.parent as ViewGroup).isVisible = showAdvanced
                }
                binding.easyModeFooterCard.isVisible = !showAdvanced
            }
        }
    }

    private fun hideTranslationNotice() {
        binding.translationNotice.isVisible = false
        prefsVar.set<Long>(R.string.key_snooze_translation_notice, (System.currentTimeMillis() / 1000L) + 31536000L)
    }

    fun setUpdateCardVisible(visible: Boolean) {
        binding.updateNotice.isVisible = visible
    }

    fun setUpdateCardTitle(title: String) {
        binding.updateNotice.titleText = title
    }

    fun setUpdateCardOnClick(onClick: () -> Unit) {
        updateNoticeOnClick = onClick
    }

    fun setUpdateCardOnCloseClick(onClick: () -> Unit) {
        updateNoticeOnCloseClick = onClick
    }

    fun restartFragment(id: Int, newFragment: Fragment) {
        CoroutineScope(Dispatchers.Main).launch {
            try {
                childFragmentManager.beginTransaction()
                    .replace(id, newFragment)
                    .commitAllowingStateLoss()
            } catch (ex: IllegalStateException) {
                Timber.e("Failed to restart fragment")
                Timber.i(ex)
            }
        }
    }

    companion object {
        fun newInstance(): DspFragment {
            return DspFragment()
        }
    }
}
