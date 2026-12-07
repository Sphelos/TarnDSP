package me.timschneeberger.rootlessjamesdsp.fragment

import android.animation.LayoutTransition
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.databinding.FragmentDspBinding
import me.timschneeberger.rootlessjamesdsp.service.BaseAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.service.RootlessAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.resolveColorAttribute
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.util.Locale

class DspFragment : Fragment(), SharedPreferences.OnSharedPreferenceChangeListener {
    private val prefsApp: Preferences.App by inject()
    private val prefsVar: Preferences.Var by inject()

    private lateinit var binding: FragmentDspBinding
    private var updateNoticeOnClick: (() -> Unit)? = null
    private var updateNoticeOnCloseClick: (() -> Unit)? = null

    private var deviceProfilesAttached = false
    private var advancedFragmentsAttached = false

    private val hudHandler = Handler(Looper.getMainLooper())
    private var lastHudStatus: String? = null
    private var lastHudMetrics: String? = null
    private var lastHudBypass: String? = null
    private var lastHudDrops: String? = null
    private var lastHudDotState: Int = -1
    private val hudTick = object : Runnable {
        override fun run() {
            updateLiveHud()
            hudHandler.postDelayed(this, 180L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefsApp.registerOnSharedPreferenceChangeListener(this)
        super.onCreate(savedInstanceState)
    }

    override fun onResume() {
        super.onResume()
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

        val dropsStr = "· $underruns drops"
        if (dropsStr != lastHudDrops) {
            lastHudDrops = dropsStr
            binding.hudUnderrunBadge.text = dropsStr
        }

        val showClip = clip && !idle
        if (binding.hudClipBadge.isVisible != showClip) {
            binding.hudClipBadge.isVisible = showClip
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
        super.onDestroy()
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
