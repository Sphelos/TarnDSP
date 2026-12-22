package me.timschneeberger.rootlessjamesdsp.fragment

import android.animation.LayoutTransition
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.databinding.FragmentDspBinding
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.UiMotion
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.resolveColorAttribute
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.text.Collator

class DspFragment : Fragment(), SharedPreferences.OnSharedPreferenceChangeListener {
    private enum class DspCategory { ALL, DYNAMICS, TONE, SPACE, STUDIO }

    private data class EffectCard(
        val wrapper: View,
        val titleRes: Int,
        val category: DspCategory,
        val preferenceNamespace: String?,
        val enableKeyRes: Int?,
        val stableId: String? = null,
        val requiresAdvancedMode: Boolean = false,
        val pinnedTop: Boolean = false,
    )

    private data class DeckVisibilityState(
        val category: DspCategory,
        val advancedMode: Boolean,
        val activeFirstSort: Boolean,
        val deviceProfilesEnabled: Boolean,
        val hiddenCardIds: Set<String>,
    )

    private val prefsApp: Preferences.App by inject()

    private lateinit var binding: FragmentDspBinding
    private lateinit var cards: List<EffectCard>
    private lateinit var hiddenCardsHint: TextView
    private lateinit var canonicalCardContainerOrder: List<View>
    private var hudController: LiveHudController? = null
    private var updateNoticeOnClick: (() -> Unit)? = null
    private var updateNoticeOnCloseClick: (() -> Unit)? = null

    private var deviceProfilesAttached = false
    private var advancedFragmentsAttached = false
    private var selectedCategory: DspCategory = DspCategory.ALL
    private var pendingTopOverlayInsetPx: Int? = null
    private var pendingBottomOverlayInsetPx: Int? = null
    private var lastDeckState: DeckVisibilityState? = null
    private val labelCollator: Collator by lazy {
        Collator.getInstance().apply { strength = Collator.PRIMARY }
    }

    private val dspPreferenceStores = linkedMapOf<String, SharedPreferences>()
    private val deckRefreshHandler = Handler(Looper.getMainLooper())
    private val deckRefresh = Runnable {
        if (::binding.isInitialized && view != null) applyDeckVisibility(resort = true)
    }
    private val activeCountRefresh = Runnable {
        if (::binding.isInitialized && view != null) updateTopCapsuleActiveCountOnly()
    }

    private val presetChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Constants.ACTION_PRESET_LOADED -> {
                    if (view != null) {
                        hudController?.refreshQuickPresetStrip(viewLifecycleOwner.lifecycleScope, force = true)
                    }
                    scheduleDeckRefresh(80L)
                }
                Constants.ACTION_PREFERENCES_UPDATED -> scheduleActiveCountRefresh()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefsApp.registerOnSharedPreferenceChangeListener(this)
        val filter = IntentFilter(Constants.ACTION_PRESET_LOADED).apply {
            addAction(Constants.ACTION_PREFERENCES_UPDATED)
        }
        requireContext().registerLocalReceiver(presetChangeReceiver, filter)
        registerPreferenceStores(basePreferenceNamespaces())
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
        // Re-sort cleanly on app resume (calm no-jump rule).
        if (::binding.isInitialized && view != null) {
            applyDeckVisibility(resort = true)
        }
    }

    override fun onPause() {
        hudController?.stop()
        super.onPause()
    }

    override fun onDestroy() {
        hudController?.stop()
        deckRefreshHandler.removeCallbacks(deckRefresh)
        deckRefreshHandler.removeCallbacks(activeCountRefresh)
        dspPreferenceStores.values.forEach { it.unregisterOnSharedPreferenceChangeListener(this) }
        dspPreferenceStores.clear()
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
        binding.dspScrollview.clipToPadding = false
        val hintBg = android.util.TypedValue().also {
            requireContext().theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true)
        }.resourceId
        val hintPad = (16 * resources.displayMetrics.density).toInt()
        hiddenCardsHint = TextView(requireContext()).apply {
            text = getString(R.string.hide_effects_empty_hint)
            setTextColor(requireContext().resolveColorAttribute(com.google.android.material.R.attr.colorOnSurfaceVariant))
            textSize = 14f
            setPadding(hintPad, hintPad, hintPad, hintPad)
            isClickable = true
            isFocusable = true
            if (hintBg != 0) setBackgroundResource(hintBg)
            setOnClickListener { (activity as? me.timschneeberger.rootlessjamesdsp.activity.MainActivity)?.openHideEffectsDialog() }
        }
        binding.cardContainer.addView(hiddenCardsHint)
        canonicalCardContainerOrder = (0 until binding.cardContainer.childCount)
            .map(binding.cardContainer::getChildAt)
        cards = createEffectCards()

        val chromeViews = (activity as? me.timschneeberger.rootlessjamesdsp.activity.MainActivity)?.getHomeChromeViews()
        hudController = LiveHudController(
            prefsApp = prefsApp,
            chrome = chromeViews,
            audioConflictCard = binding.audioConflictCard,
            audioConflictTitle = binding.audioConflictTitle,
            audioConflictBody = binding.audioConflictBody,
            audioConflictActionBtn = binding.audioConflictActionBtn,
            audioConflictDismissBtn = binding.audioConflictDismissBtn,
            isAttached = { ::binding.isInitialized && isAdded },
        )

        binding.translationNotice.isVisible = false
        binding.updateNotice.setOnCloseClickListener { updateNoticeOnCloseClick?.invoke() }
        binding.updateNotice.setOnRootClickListener { updateNoticeOnClick?.invoke() }

        binding.easyModeShowAllBtn.setOnClickListener {
            prefsApp.set(R.string.key_appearance_advanced_mode, true)
        }
        binding.dspScrollview.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            (activity as? me.timschneeberger.rootlessjamesdsp.activity.MainActivity)
                ?.onMainContentScrolled(scrollY - oldScrollY, scrollY)
        }

        binding.updateNotice.isVisible = false

        val transition = LayoutTransition().apply {
            UiMotion.configureLayoutTransition(this)
            enableTransitionType(LayoutTransition.CHANGING)
        }
        binding.cardContainer.layoutTransition = transition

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
        if (advancedFragmentsAttached) {
            registerPreferenceStores(advancedPreferenceNamespaces())
        }
        tx.commit()

        applyTopOverlayInset()
        applyBottomOverlayInset()
        applyDeckVisibility(resort = true)
        return binding.root
    }

    fun selectCategory(categoryName: String) {
        selectedCategory = runCatching { DspCategory.valueOf(categoryName) }.getOrDefault(DspCategory.ALL)
        if (::binding.isInitialized && view != null) {
            applyDeckVisibility(resort = true)
            binding.dspScrollview.smoothScrollTo(0, 0)
        }
    }

    fun resortAndScrollToTop() {
        if (::binding.isInitialized && view != null) {
            applyDeckVisibility(resort = true)
            binding.dspScrollview.smoothScrollTo(0, 0)
        }
    }

    fun selectedCategoryName(): String = selectedCategory.name

    fun refreshHiddenCards() { if (::binding.isInitialized && view != null) applyDeckVisibility(resort = true) }

    fun hideableEffectOptions(): List<Pair<String, Int>> {
        if (!::cards.isInitialized) return emptyList()
        val hidden = getHiddenCardIds()
        val advanced = prefsApp.get<Boolean>(R.string.key_appearance_advanced_mode)
        return cards.mapNotNull { card ->
            val id = card.stableId ?: return@mapNotNull null
            val visibleInMode = !card.requiresAdvancedMode || advanced ||
                (selectedCategory == DspCategory.STUDIO && card.category == DspCategory.STUDIO) ||
                id in hidden
            if (visibleInMode) id to card.titleRes else null
        }
    }

    private fun getHiddenCardIds(): Set<String> = prefsApp.get<String>(R.string.key_appearance_hidden_cards)
        .split(',').map(String::trim).filter(String::isNotEmpty).toSet()

    fun scrollToTop() {
        if (::binding.isInitialized && view != null) {
            binding.dspScrollview.smoothScrollTo(0, 0)
        }
    }

    private fun createEffectCards(): List<EffectCard> = listOf(
        EffectCard(binding.cardOutputControl.parent as View, R.string.output_control_header, DspCategory.DYNAMICS, null, null, pinnedTop = true),
        EffectCard(binding.cardLoudness.parent as View, R.string.hide_effect_loudness, DspCategory.DYNAMICS, Constants.PREF_LOUDNESS, R.string.key_loudness_enable, "loudness"),
        EffectCard(binding.cardEarSafety.parent as View, R.string.hide_effect_ear_safety, DspCategory.DYNAMICS, Constants.PREF_EAR_SAFETY, R.string.key_earsafety_enable, "ear_safety"),
        EffectCard(binding.cardBass.parent as View, R.string.hide_effect_bass, DspCategory.DYNAMICS, Constants.PREF_BASS, R.string.key_bass_enable, "bass"),
        EffectCard(binding.cardCompressor.parent as View, R.string.hide_effect_compander, DspCategory.DYNAMICS, Constants.PREF_COMPANDER, R.string.key_compander_enable, "compander", true),
        EffectCard(binding.cardPeq.parent as View, R.string.hide_effect_peq, DspCategory.TONE, Constants.PREF_PEQ, R.string.key_peq_enable, "peq"),
        EffectCard(binding.cardConvolver.parent as View, R.string.hide_effect_convolver, DspCategory.TONE, Constants.PREF_CONVOLVER, R.string.key_convolver_enable, "convolver"),
        EffectCard(binding.cardTube.parent as View, R.string.hide_effect_tube, DspCategory.TONE, Constants.PREF_TUBE, R.string.key_tube_enable, "tube"),
        EffectCard(binding.cardEq.parent as View, R.string.hide_effect_eq, DspCategory.TONE, Constants.PREF_EQ, R.string.key_eq_enable, "eq", true),
        EffectCard(binding.cardGeq.parent as View, R.string.hide_effect_geq, DspCategory.TONE, Constants.PREF_GEQ, R.string.key_geq_enable, "geq", true),
        EffectCard(binding.cardStereowide.parent as View, R.string.hide_effect_stereowide, DspCategory.SPACE, Constants.PREF_STEREOWIDE, R.string.key_stereowide_enable, "stereowide"),
        EffectCard(binding.cardCrossfeed.parent as View, R.string.hide_effect_crossfeed, DspCategory.SPACE, Constants.PREF_CROSSFEED, R.string.key_crossfeed_enable, "crossfeed"),
        EffectCard(binding.cardReverbWrapper, R.string.hide_effect_reverb, DspCategory.SPACE, Constants.PREF_REVERB, R.string.key_reverb_enable, "reverb", true),
        EffectCard(binding.cardDdc.parent as View, R.string.hide_effect_ddc, DspCategory.STUDIO, Constants.PREF_DDC, R.string.key_ddc_enable, "ddc", true),
        EffectCard(binding.cardLiveprog.parent as View, R.string.hide_effect_liveprog, DspCategory.STUDIO, Constants.PREF_LIVEPROG, R.string.key_liveprog_enable, "liveprog", true),
    )

    private fun basePreferenceNamespaces(): List<String> = listOf(
        Constants.PREF_LOUDNESS,
        Constants.PREF_EAR_SAFETY,
        Constants.PREF_BASS,
        Constants.PREF_PEQ,
        Constants.PREF_CONVOLVER,
        Constants.PREF_TUBE,
        Constants.PREF_STEREOWIDE,
        Constants.PREF_CROSSFEED,
    )

    private fun advancedPreferenceNamespaces(): List<String> = listOf(
        Constants.PREF_COMPANDER,
        Constants.PREF_EQ,
        Constants.PREF_GEQ,
        Constants.PREF_REVERB,
        Constants.PREF_DDC,
        Constants.PREF_LIVEPROG,
    )

    private fun registerPreferenceStores(namespaces: List<String>) {
        val ctx = context ?: return
        namespaces.forEach { namespace ->
            if (namespace !in dspPreferenceStores) {
                ctx.getSharedPreferences(namespace, Context.MODE_PRIVATE).also {
                    it.registerOnSharedPreferenceChangeListener(this)
                    dspPreferenceStores[namespace] = it
                }
            }
        }
    }

    private fun updateTopCapsuleActiveCountOnly() {
        if (!::cards.isInitialized || !isAdded) return
        val activeTotal = cards.count { it.stableId != null && isEffectEnabled(it) }
        (activity as? me.timschneeberger.rootlessjamesdsp.activity.MainActivity)
            ?.updateTopCapsuleActiveCount(activeTotal)
    }

    private fun applyDeckVisibility(resort: Boolean = true) {
        if (!::binding.isInitialized || !::cards.isInitialized || !isAdded) return
        val deviceProfilesEnabled = prefsApp.get<Boolean>(R.string.key_device_profiles_enable)
        val showAdvancedPref = prefsApp.get<Boolean>(R.string.key_appearance_advanced_mode)
        val activeFirstSort = prefsApp.get<Boolean>(R.string.key_appearance_active_first_sort)
        val hiddenCardIds = getHiddenCardIds()
        val revealStudio = showAdvancedPref || selectedCategory == DspCategory.STUDIO
        if (deviceProfilesEnabled) ensureDeviceProfilesAttached()
        if (revealStudio) ensureAdvancedFragmentsAttached()

        val category = selectedCategory
        cards.forEach { card ->
            val categoryMatches = category == DspCategory.ALL || category == card.category
            val advancedMatches = !card.requiresAdvancedMode || showAdvancedPref ||
                (category == DspCategory.STUDIO && card.category == DspCategory.STUDIO)
            card.wrapper.isVisible = categoryMatches && advancedMatches && card.stableId !in hiddenCardIds
        }
        (binding.cardDeviceProfiles.parent as? View)?.isVisible =
            deviceProfilesEnabled && category == DspCategory.ALL
        binding.easyModeFooterCard.isVisible = !showAdvancedPref && category != DspCategory.STUDIO

        updateTopCapsuleActiveCountOnly()

        hiddenCardsHint.isVisible = category != DspCategory.ALL && cards.none { it.wrapper.isVisible } &&
            cards.any { it.category == category && it.stableId in hiddenCardIds }

        val currentState = DeckVisibilityState(
            category = category,
            advancedMode = showAdvancedPref,
            activeFirstSort = activeFirstSort,
            deviceProfilesEnabled = deviceProfilesEnabled,
            hiddenCardIds = hiddenCardIds,
        )
        if (resort || currentState != lastDeckState) {
            if (activeFirstSort) {
                applyActiveFirstSort()
            } else {
                applyCategoryOrder(showAdvancedPref)
            }
            lastDeckState = currentState
        }
    }

    private fun applyActiveFirstSort() {
        val visible = cards.filter { it.wrapper.isVisible }
        val activeAll = visible.filter(::isEffectEnabled)
        // Pin Output control permanently at the top of Active.
        val pinnedActive = activeAll.filter { it.pinnedTop }
        val sortableActive = activeAll.filterNot { it.pinnedTop }
            .sortedWith { left, right -> labelCollator.compare(getString(left.titleRes), getString(right.titleRes)) }
        val active = pinnedActive + sortableActive
        val inactive = visible.filterNot(::isEffectEnabled)
            .sortedWith { left, right -> labelCollator.compare(getString(left.titleRes), getString(right.titleRes)) }

        binding.sectionHeaderActive.text = getString(R.string.dsp_section_active, active.size)
        binding.sectionHeaderActive.isVisible = active.isNotEmpty()
        binding.sectionHeaderInactive.text = getString(R.string.dsp_section_inactive)
        binding.sectionHeaderInactive.isVisible = inactive.isNotEmpty()
        binding.sectionHeaderDynamics.isVisible = false
        binding.sectionHeaderTone.isVisible = false
        binding.sectionHeaderSpace.isVisible = false
        binding.sectionHeaderStudio.isVisible = false

        val effectWrappers = cards.mapTo(mutableSetOf()) { it.wrapper }
        val categoryHeaders = listOf(
            binding.sectionHeaderDynamics,
            binding.sectionHeaderTone,
            binding.sectionHeaderSpace,
            binding.sectionHeaderStudio,
        )
        val excluded = effectWrappers + categoryHeaders +
            setOf(binding.sectionHeaderActive, binding.sectionHeaderInactive)
        val fixedViews = canonicalCardContainerOrder.filterNot { it in excluded }
        val targetOrder = fixedViews +
            listOf(binding.sectionHeaderActive) + active.map { it.wrapper } +
            listOf(binding.sectionHeaderInactive) + inactive.map { it.wrapper } + categoryHeaders
        reorderCardContainer(targetOrder)
    }

    private fun applyCategoryOrder(showAdvancedPref: Boolean) {
        val visible = cards.filter { it.wrapper.isVisible }
        val counts = DspCategory.entries.associateWith { category -> visible.count { it.category == category } }
        binding.sectionHeaderActive.isVisible = false
        binding.sectionHeaderInactive.isVisible = false
        binding.sectionHeaderDynamics.isVisible = selectedCategory == DspCategory.ALL && (counts[DspCategory.DYNAMICS] ?: 0) > 0
        binding.sectionHeaderTone.isVisible = selectedCategory == DspCategory.ALL && (counts[DspCategory.TONE] ?: 0) > 0
        binding.sectionHeaderSpace.isVisible = selectedCategory == DspCategory.ALL && (counts[DspCategory.SPACE] ?: 0) > 0
        binding.sectionHeaderStudio.isVisible = selectedCategory == DspCategory.ALL && showAdvancedPref && (counts[DspCategory.STUDIO] ?: 0) > 0
        restoreCanonicalCardOrder()
    }

    private fun isEffectEnabled(card: EffectCard): Boolean {
        val namespace = card.preferenceNamespace ?: return true
        val keyRes = card.enableKeyRes ?: return true
        val store = dspPreferenceStores[namespace]
            ?: requireContext().getSharedPreferences(namespace, Context.MODE_PRIVATE)
        return store.getBoolean(getString(keyRes), false)
    }

    private fun scheduleDeckRefresh(delayMs: Long = DECK_REFRESH_DEBOUNCE_MS) {
        if (!::binding.isInitialized) return
        deckRefreshHandler.removeCallbacks(deckRefresh)
        deckRefreshHandler.postDelayed(deckRefresh, delayMs)
    }

    private fun scheduleActiveCountRefresh(delayMs: Long = ACTIVE_COUNT_DEBOUNCE_MS) {
        if (!::binding.isInitialized) return
        deckRefreshHandler.removeCallbacks(activeCountRefresh)
        deckRefreshHandler.postDelayed(activeCountRefresh, delayMs)
    }

    private fun restoreCanonicalCardOrder() {
        if (::canonicalCardContainerOrder.isInitialized) reorderCardContainer(canonicalCardContainerOrder)
    }

    private fun reorderCardContainer(targetOrder: List<View>) {
        val container = binding.cardContainer
        if (targetOrder.size != container.childCount) return
        val currentOrder = (0 until container.childCount).map(container::getChildAt)
        if (currentOrder == targetOrder) return
        val savedTransition = container.layoutTransition
        container.layoutTransition = null
        try {
            targetOrder.forEachIndexed { targetIndex, child ->
                if (container.getChildAt(targetIndex) !== child) {
                    container.removeView(child)
                    container.addView(child, targetIndex)
                }
            }
        } finally {
            container.layoutTransition = savedTransition
        }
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
        registerPreferenceStores(advancedPreferenceNamespaces())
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
        if (!isAdded || !::binding.isInitialized) return
        if (sharedPreferences !== prefsApp.preferences) {
            // Calm no-jump rule: keep cards right under the user's thumb while toggling/tweaking.
            // Update only the top capsule active count; re-sort on category switch, capsule tap, or resume.
            scheduleActiveCountRefresh()
            return
        }
        if (key == getString(R.string.key_device_profiles_enable) ||
            key == getString(R.string.key_appearance_advanced_mode) ||
            key == getString(R.string.key_appearance_active_first_sort) ||
            key == getString(R.string.key_appearance_hidden_cards)
        ) {
            scheduleDeckRefresh()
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

    fun refreshQuickPresets() {
        if (view != null) {
            hudController?.refreshQuickPresetStrip(viewLifecycleOwner.lifecycleScope, force = true)
        }
    }

    fun setTopOverlayInsetPx(topPx: Int) {
        pendingTopOverlayInsetPx = topPx
        if (::binding.isInitialized) {
            applyTopOverlayInset()
        }
    }

    fun setBottomOverlayInsetPx(bottomPx: Int) {
        pendingBottomOverlayInsetPx = bottomPx
        if (::binding.isInitialized) {
            applyBottomOverlayInset()
        }
    }

    private fun applyTopOverlayInset() {
        val topPx = pendingTopOverlayInsetPx ?: return
        binding.dspScrollview.setPadding(
            binding.dspScrollview.paddingLeft,
            topPx,
            binding.dspScrollview.paddingRight,
            binding.dspScrollview.paddingBottom,
        )
        binding.dspLeftRail?.let { rail ->
            rail.setPadding(
                rail.paddingLeft,
                topPx,
                rail.paddingRight,
                rail.paddingBottom,
            )
        }
    }

    private fun applyBottomOverlayInset() {
        val bottomPx = pendingBottomOverlayInsetPx ?: return
        binding.dspScrollview.setPadding(
            binding.dspScrollview.paddingLeft,
            binding.dspScrollview.paddingTop,
            binding.dspScrollview.paddingRight,
            bottomPx,
        )
        binding.dspLeftRail?.let { rail ->
            rail.setPadding(
                rail.paddingLeft,
                rail.paddingTop,
                rail.paddingRight,
                bottomPx,
            )
        }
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
        if (!isAdded) return
        val scope = viewLifecycleOwnerLiveData.value?.lifecycleScope ?: lifecycleScope
        scope.launch {
            if (!isAdded || isStateSaved) return@launch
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
        private const val DECK_REFRESH_DEBOUNCE_MS = 240L
        private const val ACTIVE_COUNT_DEBOUNCE_MS = 80L

        fun newInstance(): DspFragment = DspFragment()
    }
}
