package me.timschneeberger.rootlessjamesdsp.fragment

import android.animation.LayoutTransition
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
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
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.resolveColorAttribute
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.util.Locale

class DspFragment : Fragment(), SharedPreferences.OnSharedPreferenceChangeListener {
    private enum class DspCategory { ALL, DYNAMICS, TONE, SPACE, STUDIO }

    private val prefsApp: Preferences.App by inject()
    private val prefsVar: Preferences.Var by inject()

    private lateinit var binding: FragmentDspBinding
    private var hudController: LiveHudController? = null
    private var updateNoticeOnClick: (() -> Unit)? = null
    private var updateNoticeOnCloseClick: (() -> Unit)? = null

    private var deviceProfilesAttached = false
    private var advancedFragmentsAttached = false
    private var selectedCategory: DspCategory = DspCategory.ALL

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
        savedInstanceState?.getString(STATE_CATEGORY)?.let { saved ->
            selectedCategory = runCatching { DspCategory.valueOf(saved) }.getOrDefault(DspCategory.ALL)
        }
        super.onCreate(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_CATEGORY, selectedCategory.name)
        super.onSaveInstanceState(outState)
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
            prefsApp = prefsApp,
            liveTelemetryCard = binding.liveTelemetryCard,
            hudStatusDot = binding.hudStatusDot,
            hudStatusText = binding.hudStatusText,
            hudUnderrunBadge = binding.hudUnderrunBadge,
            hudClipBadge = binding.hudClipBadge,
            hudEarSafetyBadge = binding.hudEarSafetyBadge,
            hudMetricsText = binding.hudMetricsText,
            hudBypassBtn = binding.hudBypassBtn,
            quickPresetCard = binding.quickPresetCard,
            quickPresetGrid = binding.quickPresetGrid,
            audioConflictCard = binding.audioConflictCard,
            audioConflictTitle = binding.audioConflictTitle,
            audioConflictBody = binding.audioConflictBody,
            audioConflictActionBtn = binding.audioConflictActionBtn,
            audioConflictDismissBtn = binding.audioConflictDismissBtn,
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

        binding.dspScrollview.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            (activity as? me.timschneeberger.rootlessjamesdsp.activity.MainActivity)
                ?.onMainContentScrolled(scrollY - oldScrollY)
        }

        binding.translationNotice.isVisible =
            prefsVar.get<Long>(R.string.key_snooze_translation_notice) < (System.currentTimeMillis() / 1000L) &&
                !Locale.getDefault().language.equals("en")
        binding.updateNotice.isVisible = false

        val transition = LayoutTransition()
        transition.enableTransitionType(LayoutTransition.CHANGING)
        binding.cardContainer.layoutTransition = transition

        // Attach core Easy-mode DSP cards at startup (studio cards attach lazily on demand)
        val tx = childFragmentManager.beginTransaction()
        if (childFragmentManager.findFragmentById(R.id.card_output_control) == null) {
            tx.replace(R.id.card_output_control, PreferenceGroupFragment.newInstance(Constants.PREF_OUTPUT, R.xml.dsp_output_control_preferences))
                .replace(R.id.card_loudness, PreferenceGroupFragment.newInstance(Constants.PREF_LOUDNESS, R.xml.dsp_loudness_preferences))
                .replace(R.id.card_ear_safety, PreferenceGroupFragment.newInstance(Constants.PREF_EAR_SAFETY, R.xml.dsp_ear_safety_preferences))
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

        setupCategoryFilter()
        applyDeckVisibility()

        return binding.root
    }

    private fun setupCategoryFilter() {
        val segments: List<Pair<DspCategory, TextView>> = listOf(
            DspCategory.ALL to binding.segCatAll,
            DspCategory.DYNAMICS to binding.segCatDynamics,
            DspCategory.TONE to binding.segCatTone,
            DspCategory.SPACE to binding.segCatSpace,
            DspCategory.STUDIO to binding.segCatStudio,
        )
        segments.forEach { (cat, view) ->
            view.setOnClickListener {
                if (selectedCategory == cat) return@setOnClickListener
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                selectedCategory = cat
                renderCategorySwitchBank(segments)
                applyDeckVisibility()
                binding.dspScrollview.smoothScrollTo(0, 0)
            }
        }
        renderCategorySwitchBank(segments)
    }

    private fun renderCategorySwitchBank(segments: List<Pair<DspCategory, TextView>>) {
        val ctx = requireContext()
        val primary = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorPrimary)
        val onPrimary = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorOnPrimary)
        val onSurfaceVar = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorOnSurfaceVariant)

        segments.forEach { (cat, view) ->
            val active = cat == selectedCategory
            if (active) {
                view.setBackgroundColor(primary)
                view.setTextColor(onPrimary)
                view.setTypeface(view.typeface, Typeface.BOLD)
            } else {
                view.background = null
                view.setTextColor(onSurfaceVar)
                view.setTypeface(view.typeface, Typeface.NORMAL)
            }
        }

        binding.catReadoutText.text = when (selectedCategory) {
            DspCategory.ALL -> getString(R.string.dsp_readout_all)
            DspCategory.DYNAMICS -> getString(R.string.dsp_readout_dynamics)
            DspCategory.TONE -> getString(R.string.dsp_readout_tone)
            DspCategory.SPACE -> getString(R.string.dsp_readout_space)
            DspCategory.STUDIO -> getString(R.string.dsp_readout_studio)
        }
    }

    private fun setCardVisible(container: View, visible: Boolean) {
        (container.parent as? ViewGroup)?.isVisible = visible
    }

    private fun applyDeckVisibility() {
        if (!::binding.isInitialized) return
        val deviceProfilesEnabled = prefsApp.get<Boolean>(R.string.key_device_profiles_enable)
        val showAdvancedPref = prefsApp.get<Boolean>(R.string.key_appearance_advanced_mode)
        val revealStudio = showAdvancedPref || selectedCategory == DspCategory.STUDIO

        if (deviceProfilesEnabled) ensureDeviceProfilesAttached()
        if (revealStudio) ensureAdvancedFragmentsAttached()

        val cat = selectedCategory
        val showDynamics = cat == DspCategory.ALL || cat == DspCategory.DYNAMICS
        val showTone = cat == DspCategory.ALL || cat == DspCategory.TONE
        val showSpace = cat == DspCategory.ALL || cat == DspCategory.SPACE
        val showStudioOnly = cat == DspCategory.STUDIO || (cat == DspCategory.ALL && showAdvancedPref)

        setCardVisible(binding.cardDeviceProfiles, deviceProfilesEnabled && cat == DspCategory.ALL)

        // Group 1: Output & dynamics
        binding.sectionHeaderDynamics.isVisible = showDynamics && cat == DspCategory.ALL
        setCardVisible(binding.cardOutputControl, showDynamics)
        setCardVisible(binding.cardLoudness, showDynamics)
        setCardVisible(binding.cardEarSafety, showDynamics)
        setCardVisible(binding.cardBass, showDynamics)
        setCardVisible(binding.cardCompressor, (showDynamics && showAdvancedPref) || cat == DspCategory.STUDIO)

        // Group 2: Tone & equalization
        binding.sectionHeaderTone.isVisible = showTone && cat == DspCategory.ALL
        setCardVisible(binding.cardPeq, showTone)
        setCardVisible(binding.cardConvolver, showTone)
        setCardVisible(binding.cardTube, showTone)
        setCardVisible(binding.cardEq, (showTone && showAdvancedPref) || cat == DspCategory.STUDIO)
        setCardVisible(binding.cardGeq, (showTone && showAdvancedPref) || cat == DspCategory.STUDIO)

        // Group 3: Space & imaging
        binding.sectionHeaderSpace.isVisible = showSpace && cat == DspCategory.ALL
        setCardVisible(binding.cardStereowide, showSpace)
        setCardVisible(binding.cardCrossfeed, showSpace)
        setCardVisible(binding.cardReverb, (showSpace && showAdvancedPref) || cat == DspCategory.STUDIO)

        // Group 4: Studio & labs
        binding.sectionHeaderStudio.isVisible = showStudioOnly && cat == DspCategory.ALL
        setCardVisible(binding.cardDdc, showStudioOnly)
        setCardVisible(binding.cardLiveprog, showStudioOnly)

        binding.easyModeFooterCard.isVisible = !showAdvancedPref && cat != DspCategory.STUDIO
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
        if (key == getString(R.string.key_device_profiles_enable) ||
            key == getString(R.string.key_appearance_advanced_mode)
        ) {
            applyDeckVisibility()
        } else if (key == getString(R.string.key_hud_enable) ||
            key == getString(R.string.key_hud_show_meters) ||
            key == getString(R.string.key_hud_show_format) ||
            key == getString(R.string.key_hud_show_drops) ||
            key == getString(R.string.key_hud_show_bypass_btn)
        ) {
            hudController?.updateHud()
        } else if (key == getString(R.string.key_hud_show_preset_strip)) {
            if (view != null) {
                hudController?.refreshQuickPresetStrip(viewLifecycleOwner.lifecycleScope, force = true)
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
        private const val STATE_CATEGORY = "selected_dsp_category"

        fun newInstance(): DspFragment {
            return DspFragment()
        }
    }
}
