package me.timschneeberger.rootlessjamesdsp.fragment

import android.animation.LayoutTransition
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.databinding.FragmentDspBinding
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.util.Locale

class DspFragment : Fragment(), SharedPreferences.OnSharedPreferenceChangeListener {
    private val prefsApp: Preferences.App by inject()
    private val prefsVar: Preferences.Var by inject()

    private lateinit var binding: FragmentDspBinding
    private var hudController: LiveHudController? = null
    private var updateNoticeOnClick: (() -> Unit)? = null
    private var updateNoticeOnCloseClick: (() -> Unit)? = null

    private var deviceProfilesAttached = false
    private var advancedFragmentsAttached = false

    private val presetChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Constants.ACTION_PRESET_LOADED && view != null) {
                hudController?.refreshQuickPresetStrip(viewLifecycleOwner.lifecycleScope, force = true)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefsApp.registerOnSharedPreferenceChangeListener(this)
        requireContext().registerLocalReceiver(presetChangeReceiver, IntentFilter(Constants.ACTION_PRESET_LOADED))
        super.onCreate(savedInstanceState)
    }

    override fun onResume() {
        super.onResume()
        hudController?.refreshQuickPresetStrip(viewLifecycleOwner.lifecycleScope, force = false)
        hudController?.start()
    }

    override fun onPause() {
        hudController?.stop()
        super.onPause()
    }

    override fun onDestroy() {
        hudController?.stop()
        prefsApp.unregisterOnSharedPreferenceChangeListener(this)
        try { requireContext().unregisterLocalReceiver(presetChangeReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        binding = FragmentDspBinding.inflate(layoutInflater, container, false)

        hudController = LiveHudController(
            liveTelemetryCard = binding.liveTelemetryCard,
            hudStatusDot = binding.hudStatusDot,
            hudStatusText = binding.hudStatusText,
            hudUnderrunBadge = binding.hudUnderrunBadge,
            hudClipBadge = binding.hudClipBadge,
            hudMetricsText = binding.hudMetricsText,
            hudBypassBtn = binding.hudBypassBtn,
            quickPresetStrip = binding.quickPresetStrip,
            quickPresetChips = binding.quickPresetChips,
            isAttached = { ::binding.isInitialized && isAdded },
        )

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
            hudController?.scheduleImmediateUpdate(50L)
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

        // Attach ONLY the core Easy-mode DSP cards at startup (cuts cold-start RecyclerViews in half)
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
