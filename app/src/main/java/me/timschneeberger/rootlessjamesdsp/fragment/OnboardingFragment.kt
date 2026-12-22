package me.timschneeberger.rootlessjamesdsp.fragment

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Process.myUid
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import me.timschneeberger.rootlessjamesdsp.model.preference.AppTheme
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.transition.TransitionManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.transition.MaterialSharedAxis
import me.timschneeberger.hiddenapi_impl.ShizukuSystemServerApi
import me.timschneeberger.hiddenapi_impl.UserHandle
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.MainActivity
import me.timschneeberger.rootlessjamesdsp.activity.OnboardingActivity.Companion.EXTRA_ROOTLESS_REDO_ADB_SETUP
import me.timschneeberger.rootlessjamesdsp.adapter.TexturesPreferenceAdapter
import me.timschneeberger.rootlessjamesdsp.databinding.OnboardingFragmentBinding
import me.timschneeberger.rootlessjamesdsp.model.preference.ThemeMode
import me.timschneeberger.rootlessjamesdsp.utils.CustomFontManager
import me.timschneeberger.rootlessjamesdsp.utils.HyperOsSoundHelper
import me.timschneeberger.rootlessjamesdsp.utils.SdkCheck
import me.timschneeberger.rootlessjamesdsp.utils.SurfaceTextureEngine
import me.timschneeberger.rootlessjamesdsp.utils.UiMotion
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.isPackageInstalled
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.launchApp
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.openPlayStoreApp
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.resolveColorAttribute
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.PermissionExtensions.hasDumpPermission
import me.timschneeberger.rootlessjamesdsp.utils.extensions.PermissionExtensions.hasNotificationPermission
import me.timschneeberger.rootlessjamesdsp.utils.extensions.PermissionExtensions.hasProjectMediaAppOp
import me.timschneeberger.rootlessjamesdsp.utils.extensions.PermissionExtensions.hasRecordPermission
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import me.timschneeberger.rootlessjamesdsp.utils.sdkAbove
import org.koin.android.ext.android.inject
import rikka.shizuku.Shizuku
import timber.log.Timber


class OnboardingFragment : Fragment() {
    private lateinit var container: ViewGroup

    private val pageMap = mutableMapOf(
        PAGE_WELCOME                to R.id.onboarding_page1,
        PAGE_SURFACE                to R.id.onboarding_page_surface,
        PAGE_MODE_SELECT            to R.id.onboarding_page_mode,
        PAGE_LIMITATIONS            to R.id.onboarding_page2,
        PAGE_METHOD_SELECT          to R.id.onboarding_page3,
        PAGE_ADB_SETUP              to R.id.onboarding_page4,
        PAGE_RUNTIME_PERMISSIONS    to R.id.onboarding_page5,
        PAGE_PRIVACY                to R.id.onboarding_page_privacy,
        PAGE_READY                  to R.id.onboarding_page6,
    )

    private enum class SetupMethods {
        None,
        Shizuku,
        Adb,
    }

    private var selectedSetupMethod = SetupMethods.None

    private var currentPage = PAGE_WELCOME

    private lateinit var backButton: Button
    private lateinit var nextButton: Button
    private lateinit var stepIndicator: TextView
    private lateinit var runtimePermissionLauncher: ActivityResultLauncher<Array<String>>

    private var redoAdbSetup: Boolean = false
    private var shizukuAlive = false

    private val prefsApp: Preferences.App by inject()
    private val prefsVar: Preferences.Var by inject()

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Timber.d("Shizuku binder received")
        shizukuAlive = true
        view?.post { updateSetupInstructions() }
    }
    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Timber.d("Shizuku binder died")
        shizukuAlive = false
        view?.post { updateSetupInstructions() }
    }
    private val requestPermissionResultListener = OnRequestPermissionResult()

    private lateinit var binding: OnboardingFragmentBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        runtimePermissionLauncher = registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { isGranted ->
            if (isGranted.all { it.value }) {
                // This callback is async, call goToPage directly from here
                if(currentPage == PAGE_RUNTIME_PERMISSIONS)
                {
                    changePage(forward = true, ignoreConditions = true)
                }
            } else {
                requireContext().showAlert(R.string.onboarding_perm_missing_title,
                    R.string.onboarding_perm_missing)
            }
        }
    }

    override fun onCreateView(
        layoutInflater: LayoutInflater,
        viewGroup: ViewGroup?,
        bundle: Bundle?
    ): View {
        redoAdbSetup = requireActivity().intent.getBooleanExtra(EXTRA_ROOTLESS_REDO_ADB_SETUP, false)
        binding = OnboardingFragmentBinding.inflate(layoutInflater, viewGroup, false)
        return binding.root
    }

    override fun onViewCreated(view: View, bundle: Bundle?) {
        val controlsLayout = view.findViewById<View>(R.id.controls_layout)
        container = view.findViewById(R.id.onboarding_container)
        backButton = controlsLayout.findViewById(R.id.back_button)
        nextButton = controlsLayout.findViewById(R.id.next_button)
        stepIndicator = controlsLayout.findViewById(R.id.step_indicator)
        backButton.setOnClickListener { changePage(false) }
        nextButton.setOnClickListener { changePage(true) }

        setupEdgeToEdgeInsets(view, controlsLayout)
        setupWelcomePaletteSwatches()
        setupWelcomeAmoledAndTextures()
        setupWelcomeFontChips()
        setupHyperOsMiSoundChip()
        setupExperienceModeCards()
        setupPrivacyPage()
        updateStepIndicator(currentPage)

        bundle?.getString("selectedSetupMethod")?.let { savedName ->
            runCatching { SetupMethods.valueOf(savedName) }.getOrNull()?.let {
                selectedSetupMethod = it
            }
        }

        if(redoAdbSetup) {
            pageMap.remove(PAGE_RUNTIME_PERMISSIONS)
            pageMap.remove(PAGE_PRIVACY)
            pageMap.remove(PAGE_READY)
            goToPage(PAGE_METHOD_SELECT)
        }

        // Method selection page
        val methodPage = binding.methodSelect
        methodPage.methodsShizukuBody.text = getString(R.string.onboarding_methods_rootless_shizuku)
        methodPage.methodsAdbBody.text = getString(R.string.onboarding_methods_rootless_adb)
        val selectedStroke = requireContext().resolveColorAttribute(com.google.android.material.R.attr.colorPrimary)
        val defaultStroke = requireContext().resolveColorAttribute(com.google.android.material.R.attr.colorOutlineVariant)
        val dp = resources.displayMetrics.density

        if(!SdkCheck.isQ) {
            methodPage.methodsShizukuCard.isEnabled = false
            methodPage.methodsShizukuCard.isClickable = false
            methodPage.methodsShizukuCard.isFocusable = false
            methodPage.methodsShizukuCard.alpha = 0.5f
            methodPage.methodsShizukuCard.strokeColor = defaultStroke
            methodPage.methodsShizukuCard.strokeWidth = (1f * dp).toInt()
            methodPage.methodsShizukuBadge.isVisible = false
            methodPage.methodsShizukuBody.isEnabled = false
            methodPage.methodsShizukuTitle.isEnabled = false
            methodPage.methodsShizukuTitle.text = "${getString(R.string.onboarding_methods_shizuku_title)} (${getString(R.string.onboarding_methods_unsupported_append)})"
        } else {
            methodPage.methodsShizukuCard.strokeColor = selectedStroke
            methodPage.methodsShizukuCard.strokeWidth = (2f * dp).toInt()
            methodPage.methodsShizukuBadge.isVisible = true
            UiMotion.attachPressScale(methodPage.methodsShizukuCard)
        }

        methodPage.methodsAdbCard.strokeColor = defaultStroke
        methodPage.methodsAdbCard.strokeWidth = (1f * dp).toInt()
        UiMotion.attachPressScale(methodPage.methodsAdbCard)

        methodPage.methodsShizukuCard.setOnClickListener {
            selectedSetupMethod = SetupMethods.Shizuku
            changePage(true)
        }
        methodPage.methodsAdbCard.setOnClickListener {
            selectedSetupMethod = SetupMethods.Adb
            changePage(true)
        }

        // ADB permission page
        val adbPage = binding.adbSetup
        adbPage.step1.setOnButtonClickListener {
            if (selectedSetupMethod == SetupMethods.Adb) {
                try {
                    // Open developer settings
                    startActivity(Intent("android.settings.APPLICATION_DEVELOPMENT_SETTINGS"))
                } catch (e: ActivityNotFoundException) {
                    context?.toast(getString(R.string.no_activity_found))
                }
            } else {
                // Open Shizuku play store page
                viewShizukuInMarket()
            }
        }
        adbPage.step2.setOnButtonClickListener {
            // Launch Shizuku
            if(!requireContext().launchApp(SHIZUKU_PKG))
            {
                requestShizukuInstallation()
            }
        }
        adbPage.step3.setOnButtonClickListener {
            if(!requireContext().isPackageInstalled(SHIZUKU_PKG))
            {
                requestShizukuInstallation()
                return@setOnButtonClickListener
            }

            if(!shizukuAlive)
            {
                requireContext().showAlert(R.string.onboarding_adb_shizuku_grant_fail_server_dead_title,
                    R.string.onboarding_adb_shizuku_grant_fail_server_dead)
                return@setOnButtonClickListener
            }

            if(Shizuku.isPreV11())
            {
                val alert = MaterialAlertDialogBuilder(requireContext())
                alert.setMessage(getString(R.string.onboarding_adb_shizuku_grant_fail_version))
                alert.setTitle(getString(R.string.onboarding_adb_shizuku_grant_fail_version_title))
                alert.setPositiveButton(getString(R.string.update)) { _, _ -> viewShizukuInMarket() }
                alert.setNegativeButton(android.R.string.ok, null)
                alert.create().show()
                return@setOnButtonClickListener
            }

            if(checkPermission(REQUEST_CODE_SHIZUKU_GRANT))
            {
                // Permission already granted
                changePage(true)
            }
        }

        bundle?.let { goToPage(it.getInt("currentPage")) }

        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(requestPermissionResultListener)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("currentPage", currentPage)
        outState.putString("selectedSetupMethod", selectedSetupMethod.name)
        super.onSaveInstanceState(outState)
    }

    private fun requestShizukuInstallation(){
        val alert = MaterialAlertDialogBuilder(requireContext())
        alert.setMessage(getString(R.string.onboarding_adb_shizuku_not_installed))
        alert.setTitle(getString(R.string.onboarding_adb_shizuku_not_installed_title))
        alert.setPositiveButton(getString(R.string.install)) { _, _ -> viewShizukuInMarket() }
        alert.setNegativeButton(android.R.string.cancel, null)
        alert.create().show()
    }

    override fun onDestroyView() {
        super.onDestroyView()

        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(requestPermissionResultListener)
    }

    fun onBackPressed(): Boolean {
        if (!isFirstPage) {
            changePage(false)
            return true
        }
        return false
    }

    private fun checkPermission(code: Int): Boolean {
        if (Shizuku.isPreV11()) {
            return false
        }
        try {
            return if (Shizuku.checkSelfPermission() == PERMISSION_GRANTED) {
                true
            } else if (Shizuku.shouldShowRequestPermissionRationale()) {
                showDeniedMessage()
                false
            } else {
                Shizuku.requestPermission(code)
                false
            }
        } catch (e: Throwable) {
            e.printStackTrace()
        }

        showDeniedMessage()
        return false
    }

    private fun showDeniedMessage(){
        requireContext().showAlert(R.string.onboarding_adb_shizuku_grant_fail_denied_title,
            R.string.onboarding_adb_shizuku_grant_fail_denied)
    }

    private fun viewShizukuInMarket(){
        requireContext().openPlayStoreApp(SHIZUKU_PKG)
    }

    private inner class OnRequestPermissionResult : Shizuku.OnRequestPermissionResultListener
    {
        override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
            view?.post {
                if (!isAdded || view == null || !::binding.isInitialized) return@post
                if (grantResult == PERMISSION_GRANTED) {
                    when (requestCode) {
                        REQUEST_CODE_SHIZUKU_GRANT -> {
                            changePage(true)
                        }
                    }
                } else {
                    showDeniedMessage()
                }
            }
        }
    }

    @SuppressLint("ApplySharedPref")
    private fun finishSetup() {

        if(!redoAdbSetup) {
            val intent = context?.let { Intent(it, MainActivity::class.java) } ?: return
            intent.putExtra(MainActivity.EXTRA_FORCE_SHOW_CAPTURE_PROMPT, true)
            startActivity(intent)
        }
        activity?.finish()

        // Mark setup as done
        prefsVar.set(R.string.key_first_boot, false)
    }

    private fun goToPage(number: Int)
    {
        // Check if we're finished
        if(number > pageMap.size)
        {
            finishSetup()
            return
        }

        // Prepare pages
        if(number == PAGE_ADB_SETUP) {
            updateSetupInstructions()
        }
        else if(number == PAGE_RUNTIME_PERMISSIONS) {
            val pageBinding = binding.onboardingPage5
            if(!SdkCheck.isTiramisu) {
                pageBinding.findViewById<View>(R.id.onboarding_notification_permission).visibility = View.GONE
            }
        }
        else if(number == PAGE_PRIVACY) {
            setupPrivacyPage()
            prefsVar.set(R.string.key_crash_report_prompt_shown, true)
        }

        // Hide next button because user should continue by choosing a setup method
        nextButton.isVisible = number != PAGE_METHOD_SELECT

        val prev = pageMap[currentPage]
        val next = pageMap[number]
        if(prev == null || next == null) {
            Timber.e("Unknown page resource (prev=$prev; next=$next)")
            return
        }

        val prevView = view?.findViewById<View>(prev)
        val nextView = view?.findViewById<View>(next)
        if(prevView == null || nextView == null) {
            Timber.e("View is null (prev=$prev; next=$next)")
            return
        }

        // Change the visibility of the start and end views, animating using a shared axis transition.
        if (prevView !== nextView) {
            val sharedAxis = createTransition(currentPage <= number, prevView, nextView)
            TransitionManager.beginDelayedTransition(container, sharedAxis)

            prevView.visibility = View.GONE
            nextView.visibility = View.VISIBLE
        }

        currentPage = number

        backButton.isEnabled = !isFirstPage
        nextButton.text = getString(if (isLastPage) R.string.onboarding_finish else R.string.onboarding_next)
        updateStepIndicator(currentPage)
    }

    private fun setupEdgeToEdgeInsets(root: View, controlsLayout: View) {
        val pageViews = pageMap.values.mapNotNull { root.findViewById<View>(it) }
        val initialRootLeft = root.paddingLeft
        val initialRootRight = root.paddingRight
        val initialPageTops = pageViews.associateWith { it.paddingTop }
        val initialControlsBottom = controlsLayout.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, windowInsets ->
            val bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            root.updatePadding(
                left = initialRootLeft + bars.left,
                right = initialRootRight + bars.right,
            )
            pageViews.forEach { pageView ->
                pageView.updatePadding(top = (initialPageTops[pageView] ?: 0) + bars.top)
            }
            controlsLayout.updatePadding(bottom = initialControlsBottom + bars.bottom)
            windowInsets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun updateStepIndicator(page: Int) {
        if (::stepIndicator.isInitialized) {
            val total = pageMap.size
            stepIndicator.text = "$page / $total"
        }
    }

    private fun setupWelcomePaletteSwatches() {
        val welcome = binding.welcomePage
        val swatches = listOf(
            Triple(welcome.swatchSailor, welcome.swatchSailorLabel, AppTheme.SAILOR_TANGERINE),
            Triple(welcome.swatchSummerwood, welcome.swatchSummerwoodLabel, AppTheme.SUMMERWOOD_WREATH),
            Triple(welcome.swatchWoodland, welcome.swatchWoodlandLabel, AppTheme.WOODLAND_SAGE),
            Triple(welcome.swatchRiverdelta, welcome.swatchRiverdeltaLabel, AppTheme.RIVER_DELTA),
            Triple(welcome.swatchAmethyst, welcome.swatchAmethystLabel, AppTheme.AMETHYST),
            Triple(welcome.swatchHydrangea, welcome.swatchHydrangeaLabel, AppTheme.HYDRANGEA),
        )
        val activeTheme = AppTheme.fromNameSafe(prefsApp.get<String>(R.string.key_appearance_app_theme))
        val selectedStroke = requireContext().resolveColorAttribute(com.google.android.material.R.attr.colorPrimary)
        val defaultStroke = requireContext().resolveColorAttribute(com.google.android.material.R.attr.colorOutlineVariant)
        val selectedText = selectedStroke
        val defaultText = requireContext().resolveColorAttribute(com.google.android.material.R.attr.colorOnSurface)
        val dp = resources.displayMetrics.density
        val customTf = CustomFontManager.getTypeface(requireContext(), prefsApp)

        swatches.forEach { (card, label, theme) ->
            val selected = theme == activeTheme
            card.strokeColor = if (selected) selectedStroke else defaultStroke
            card.strokeWidth = ((if (selected) 2f else 1f) * dp).toInt()
            label.setTextColor(if (selected) selectedText else defaultText)
            val style = if (selected) Typeface.BOLD else Typeface.NORMAL
            if (customTf != null) {
                label.typeface = CustomFontManager.getStyledTypeface(customTf, style)
            } else {
                label.setTypeface(label.typeface, style)
            }
            UiMotion.attachPressScale(card)
            card.setOnClickListener {
                if (AppTheme.fromNameSafe(prefsApp.get<String>(R.string.key_appearance_app_theme)) != theme) {
                    prefsApp.set(R.string.key_appearance_app_theme, theme.name)
                }
            }
        }
    }

    private fun setupWelcomeFontChips() {
        val welcome = binding.surfacePage
        val selectedStroke = requireContext().resolveColorAttribute(com.google.android.material.R.attr.colorPrimary)
        val defaultStroke = requireContext().resolveColorAttribute(com.google.android.material.R.attr.colorOutlineVariant)
        val selectedBg = requireContext().resolveColorAttribute(com.google.android.material.R.attr.colorSecondaryContainer)
        val defaultBg = requireContext().resolveColorAttribute(com.google.android.material.R.attr.colorSurface)
        val selectedFg = requireContext().resolveColorAttribute(com.google.android.material.R.attr.colorOnSecondaryContainer)
        val defaultPreviewFg = requireContext().resolveColorAttribute(com.google.android.material.R.attr.colorOnSurface)
        val defaultLabelFg = requireContext().resolveColorAttribute(com.google.android.material.R.attr.colorOnSurfaceVariant)
        val dp = resources.displayMetrics.density

        val hasCustomFont = prefsApp.get<Boolean>(R.string.key_appearance_custom_font_enabled)
        val isHighClarity = !hasCustomFont && prefsApp.get<Boolean>(R.string.key_appearance_high_clarity)
        val isReykFont = !hasCustomFont && !isHighClarity && prefsApp.get<Boolean>(R.string.key_appearance_reyk_font)
        val isMonoFont = !hasCustomFont && !isHighClarity && !isReykFont && prefsApp.get<Boolean>(R.string.key_appearance_mono_font)

        val chips = listOf(
            Triple(welcome.fontStandardCard, welcome.fontStandardPreview to welcome.fontStandardLabel, !hasCustomFont && !isHighClarity && !isReykFont && !isMonoFont),
            Triple(welcome.fontClarityCard, welcome.fontClarityPreview to welcome.fontClarityLabel, isHighClarity),
            Triple(welcome.fontMonoCard, welcome.fontMonoPreview to welcome.fontMonoLabel, isReykFont),
        )

        chips.forEach { (card, texts, selected) ->
            val (preview, label) = texts
            card.strokeColor = if (selected) selectedStroke else defaultStroke
            card.strokeWidth = ((if (selected) 2f else 1f) * dp).toInt()
            card.setCardBackgroundColor(if (selected) selectedBg else defaultBg)
            preview.setTextColor(if (selected) selectedFg else defaultPreviewFg)
            label.setTextColor(if (selected) selectedFg else defaultLabelFg)
            UiMotion.attachPressScale(card)
        }

        fun applyFontChoice(highClarity: Boolean, reykFont: Boolean) {
            val currentCustom = prefsApp.get<Boolean>(R.string.key_appearance_custom_font_enabled)
            val currentClarity = prefsApp.get<Boolean>(R.string.key_appearance_high_clarity)
            val currentReyk = prefsApp.get<Boolean>(R.string.key_appearance_reyk_font)
            val currentMono = prefsApp.get<Boolean>(R.string.key_appearance_mono_font)
            if (!currentCustom && !currentMono && currentClarity == highClarity && currentReyk == reykFont) return
            if (currentCustom) {
                CustomFontManager.clearCustomFont(requireContext(), prefsApp)
            }
            if (currentMono) {
                prefsApp.set(R.string.key_appearance_mono_font, false)
            }
            if (!highClarity && currentClarity) {
                prefsApp.set(R.string.key_appearance_high_clarity, false)
            }
            if (!reykFont && currentReyk) {
                prefsApp.set(R.string.key_appearance_reyk_font, false)
            }
            if (highClarity && !currentClarity) {
                prefsApp.set(R.string.key_appearance_high_clarity, true)
            }
            if (reykFont && !currentReyk) {
                prefsApp.set(R.string.key_appearance_reyk_font, true)
            }
        }

        welcome.fontStandardCard.setOnClickListener { applyFontChoice(highClarity = false, reykFont = false) }
        welcome.fontClarityCard.setOnClickListener { applyFontChoice(highClarity = true, reykFont = false) }
        welcome.fontMonoCard.setOnClickListener { applyFontChoice(highClarity = false, reykFont = true) }
    }

    private fun setupHyperOsMiSoundChip() {
        val surface = binding.surfacePage
        val available = HyperOsSoundHelper.isMiSoundAvailable(requireContext())
        surface.welcomeMisoundCard.isVisible = available
        if (available) {
            UiMotion.attachPressScale(surface.welcomeMisoundCard)
            surface.welcomeMisoundCard.setOnClickListener {
                HyperOsSoundHelper.openMiSoundSettings(requireContext())
            }
        }
    }

    private fun setupWelcomeAmoledAndTextures() {
        val welcome = binding.welcomePage
        val surface = binding.surfacePage

        // Pure black (AMOLED) toggle — on Page 1 right under color palettes
        val themeMode = prefsApp.get<String>(R.string.key_appearance_theme_mode)
            .toIntOrNull()?.let(ThemeMode::fromInt) ?: ThemeMode.FollowSystem
        welcome.welcomeAmoledCard.isVisible = themeMode != ThemeMode.Light
        welcome.welcomeAmoledSwitch.setOnCheckedChangeListener(null)
        welcome.welcomeAmoledSwitch.isChecked = prefsApp.get<Boolean>(R.string.key_appearance_pure_black)
        welcome.welcomeAmoledSwitch.setOnCheckedChangeListener { _, checked ->
            if (prefsApp.get<Boolean>(R.string.key_appearance_pure_black) != checked) {
                prefsApp.set(R.string.key_appearance_pure_black, checked)
            }
        }
        welcome.welcomeAmoledCard.setOnClickListener { welcome.welcomeAmoledSwitch.toggle() }
        UiMotion.attachPressScale(welcome.welcomeAmoledCard)

        // Background texture preview carousel — on Page 2 (Texture & Reading)
        val styles = SurfaceTextureEngine.Style.values().toList()
        var textureAdapter: TexturesPreferenceAdapter? = null
        fun syncRandomizeVisibility(style: SurfaceTextureEngine.Style) {
            surface.welcomeRandomizeTextureCard.isVisible = style != SurfaceTextureEngine.Style.NONE
        }

        textureAdapter = TexturesPreferenceAdapter(object : TexturesPreferenceAdapter.OnItemClickListener {
            override fun onItemClick(position: Int) {
                val chosen = styles.getOrNull(position) ?: return
                if (SurfaceTextureEngine.currentStyle(prefsApp) != chosen) {
                    prefsApp.set(R.string.key_appearance_bg_texture, chosen.prefValue)
                }
                syncRandomizeVisibility(chosen)
                textureAdapter?.refreshPreviews()
            }
        }).apply {
            setItems(styles)
        }
        surface.welcomeTextureRecycler.apply {
            layoutManager = LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
            adapter = textureAdapter
            val selectedIndex = styles.indexOf(SurfaceTextureEngine.currentStyle(prefsApp)).coerceAtLeast(0)
            scrollToPosition(selectedIndex)
        }

        // Randomize texture pattern on open toggle
        syncRandomizeVisibility(SurfaceTextureEngine.currentStyle(prefsApp))
        surface.welcomeRandomizeTextureSwitch.setOnCheckedChangeListener(null)
        surface.welcomeRandomizeTextureSwitch.isChecked =
            prefsApp.get<Boolean>(R.string.key_appearance_bg_texture_randomize_on_open)
        surface.welcomeRandomizeTextureSwitch.setOnCheckedChangeListener { _, checked ->
            if (prefsApp.get<Boolean>(R.string.key_appearance_bg_texture_randomize_on_open) != checked) {
                prefsApp.set(R.string.key_appearance_bg_texture_randomize_on_open, checked)
            }
        }
        surface.welcomeRandomizeTextureCard.setOnClickListener { surface.welcomeRandomizeTextureSwitch.toggle() }
        UiMotion.attachPressScale(surface.welcomeRandomizeTextureCard)
    }

    private fun setupPrivacyPage() {
        val privacy = binding.privacyPage

        privacy.privacyCounterSwitch.setOnCheckedChangeListener(null)
        privacy.privacyCounterSwitch.isChecked = prefsApp.get<Boolean>(R.string.key_anonymous_install_counter)
        privacy.privacyCounterSwitch.setOnCheckedChangeListener { _, checked ->
            if (prefsApp.get<Boolean>(R.string.key_anonymous_install_counter) != checked) {
                prefsApp.set(R.string.key_anonymous_install_counter, checked)
            }
        }
        privacy.privacyCounterCard.setOnClickListener { privacy.privacyCounterSwitch.toggle() }
        UiMotion.attachPressScale(privacy.privacyCounterCard)

        val crashEnabled = prefsApp.get<Boolean>(R.string.key_share_crash_reports)
        privacy.privacyDeviceCard.isVisible = crashEnabled
        privacy.privacyDeviceSwitch.setOnCheckedChangeListener(null)
        privacy.privacyDeviceSwitch.isChecked = crashEnabled && prefsApp.get<Boolean>(R.string.key_crash_report_include_device)
        privacy.privacyDeviceSwitch.setOnCheckedChangeListener { _, checked ->
            if (prefsApp.get<Boolean>(R.string.key_crash_report_include_device) != checked) {
                prefsApp.set(R.string.key_crash_report_include_device, checked)
            }
        }
        privacy.privacyDeviceCard.setOnClickListener { privacy.privacyDeviceSwitch.toggle() }
        UiMotion.attachPressScale(privacy.privacyDeviceCard)

        privacy.privacyCrashSwitch.setOnCheckedChangeListener(null)
        privacy.privacyCrashSwitch.isChecked = crashEnabled
        privacy.privacyCrashSwitch.setOnCheckedChangeListener { _, checked ->
            Timber.d("Should share crash reports? $checked")
            prefsApp.set(R.string.key_share_crash_reports, checked)
            prefsVar.set(R.string.key_crash_report_prompt_shown, true)
            privacy.privacyDeviceCard.isVisible = checked
            if (!checked) {
                privacy.privacyDeviceSwitch.isChecked = false
                prefsApp.set(R.string.key_crash_report_include_device, false)
            }
        }
        privacy.privacyCrashCard.setOnClickListener { privacy.privacyCrashSwitch.toggle() }
        UiMotion.attachPressScale(privacy.privacyCrashCard)
    }

    private fun setupExperienceModeCards() {
        val modePage = binding.modeSelect
        val easyCard = modePage.modeEasyCard
        val advCard = modePage.modeAdvancedCard
        val selectedStroke = requireContext().resolveColorAttribute(com.google.android.material.R.attr.colorPrimary)
        val defaultStroke = requireContext().resolveColorAttribute(com.google.android.material.R.attr.colorOutlineVariant)
        val dp = resources.displayMetrics.density

        fun renderSelection(isAdvanced: Boolean) {
            easyCard.strokeColor = if (!isAdvanced) selectedStroke else defaultStroke
            easyCard.strokeWidth = ((if (!isAdvanced) 2f else 1f) * dp).toInt()
            advCard.strokeColor = if (isAdvanced) selectedStroke else defaultStroke
            advCard.strokeWidth = ((if (isAdvanced) 2f else 1f) * dp).toInt()
        }

        UiMotion.attachPressScale(easyCard)
        UiMotion.attachPressScale(advCard)
        renderSelection(prefsApp.get<Boolean>(R.string.key_appearance_advanced_mode))
        easyCard.setOnClickListener {
            prefsApp.set(R.string.key_appearance_advanced_mode, false)
            renderSelection(false)
        }
        advCard.setOnClickListener {
            prefsApp.set(R.string.key_appearance_advanced_mode, true)
            renderSelection(true)
        }
    }

    private fun changePage(forward: Boolean, ignoreConditions: Boolean = false) {
        val nextIndex = if (forward) requestNextPage(currentPage + 1, forward) else requestNextPage(currentPage - 1, forward)
        if(nextIndex < 1) {
            Timber.w("Page index out of range ($nextIndex)")
            return
        }

        if(forward && !canAccessNextPage(currentPage) && !ignoreConditions) {
            Timber.d("Next page not ready; instructions not yet fulfilled by the user")
            return
        }

        // Rootless re-setup; cut-off first two pages
        if(redoAdbSetup && !forward && (currentPage - 1) <= PAGE_LIMITATIONS) {
            requireActivity().finish()
            return
        }

        goToPage(nextIndex)
    }

    private fun areAdbPermissionsGranted(): Boolean {
        return requireContext().hasDumpPermission() &&
                // Android 15+ doesn't allow keyguard recording without PROJECT_MEDIA
                requireContext().hasProjectMediaAppOp()
    }

    private fun requestNextPage(nextPage: Int, forward: Boolean): Int
    {
        val shouldSkip = when (nextPage) {
            // Don't skip ADB setup if redoAdbSetup is set
            PAGE_METHOD_SELECT -> areAdbPermissionsGranted() && !redoAdbSetup
            PAGE_ADB_SETUP -> areAdbPermissionsGranted() && !redoAdbSetup
            PAGE_RUNTIME_PERMISSIONS -> {
               requireContext().hasNotificationPermission() && requireContext().hasRecordPermission()
            }
            else -> false
        }

        Timber.d("requestNextPage: shouldSkip $nextPage? $shouldSkip")

        if(!shouldSkip)
            return nextPage

        return requestNextPage(if(forward) nextPage + 1 else nextPage - 1, forward)
    }

    private fun canAccessNextPage(currentPage: Int): Boolean
    {
        return when (currentPage) {
            PAGE_ADB_SETUP -> ensureAdbPermissions()
            PAGE_RUNTIME_PERMISSIONS -> ensureRuntimePermissions()
            else -> true
        }
    }

    private fun ensureAdbPermissions(): Boolean {
        /* Permission already granted?
         * Note: If were are redoing the ADB setup, make sure that the Shizuku setup
         *       can run regardless to grant optional permissions
         */
        if(areAdbPermissionsGranted() && (!redoAdbSetup || selectedSetupMethod != SetupMethods.Shizuku)) {
            Timber.d("ADB permissions already granted")
            return true
        }

        // If not, use Shizuku to grant it if connected
        if(shizukuAlive && Shizuku.checkSelfPermission() == PERMISSION_GRANTED) {
            val pkg = requireContext().packageName
            val uid = myUid()
            Timber
                .d("Granting DUMP via Shizuku (uid ${Shizuku.getUid()}) for $pkg")

            // Grant DUMP as shell
            ShizukuSystemServerApi.PermissionManager_grantRuntimePermission(
                pkg,
                Manifest.permission.DUMP,
                UserHandle.USER_SYSTEM
            )

            // Grant SYSTEM_ALERT_WINDOW as shell
            try {
                ShizukuSystemServerApi.PermissionManager_grantRuntimePermission(
                    pkg,
                    Manifest.permission.SYSTEM_ALERT_WINDOW,
                    UserHandle.USER_SYSTEM
                )
            }
            catch (ex: Exception) {
                Timber.e(ex)
            }

            // Grant permanent SYSTEM_ALERT_WINDOW op as shell
            try {
                ShizukuSystemServerApi.AppOpsService_setMode(
                    ShizukuSystemServerApi.APP_OPS_OP_SYSTEM_ALERT_WINDOW,
                    uid,
                    pkg,
                    ShizukuSystemServerApi.APP_OPS_MODE_ALLOW
                )
            }
            catch (ex: Exception) {
                Timber.e("AppOpsService_setMode for system_alert_window threw an exception")
                Timber.e(ex)
                ShizukuSystemServerApi.exec("appops set $pkg SYSTEM_ALERT_WINDOW allow")
            }

            // Grant permanent PROJECT_MEDIA op as shell
            try {
                ShizukuSystemServerApi.AppOpsService_setMode(
                    ShizukuSystemServerApi.APP_OPS_OP_PROJECT_MEDIA,
                    uid,
                    pkg,
                    ShizukuSystemServerApi.APP_OPS_MODE_ALLOW
                )
            }
            catch (ex: Exception) {
                Timber.e("AppOpsService_setMode threw an exception")
                Timber.e(ex)
                ShizukuSystemServerApi.exec("appops set $pkg PROJECT_MEDIA allow")
            }

            // Re-check permission
            return if (areAdbPermissionsGranted()) {
                Timber.d("ADB permissions via Shizuku granted")
                true
            } else {
                Timber.e("ADB permissions not granted")
                requireContext().showAlert(R.string.onboarding_adb_shizuku_no_dump_perm_title,
                    R.string.onboarding_adb_shizuku_no_dump_perm)
                false
            }
        }

        // Regular ADB setup
        if(!requireContext().hasDumpPermission()) {
            requireContext().showAlert(R.string.onboarding_adb_not_granted_title,
                R.string.onboarding_adb_dump_permission_not_granted)
        }
        else if(!requireContext().hasProjectMediaAppOp()) {
            requireContext().showAlert(R.string.onboarding_adb_not_granted_title,
                R.string.onboarding_adb_project_media_not_granted)
        }

        return false
    }

    private fun ensureRuntimePermissions(): Boolean
    {
        val requestedPermissions = arrayListOf<String>()
        if(!requireContext().hasRecordPermission()) {
            requestedPermissions.add(Manifest.permission.RECORD_AUDIO)
        }

        sdkAbove(Build.VERSION_CODES.TIRAMISU) {
            if(!requireContext().hasNotificationPermission())
                requestedPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        return if(requestedPermissions.isNotEmpty()) {
            runtimePermissionLauncher.launch(requestedPermissions.toTypedArray())
            false
        }
        else {
            true
        }
    }

    private fun updateSetupInstructions() {
        if (!isAdded || view == null || !::binding.isInitialized) return
        val ctx = context ?: return
        val page = binding.adbSetup

        page.step4.isVisible = selectedSetupMethod == SetupMethods.Adb
        page.step6.isVisible = selectedSetupMethod == SetupMethods.Adb
        page.step5b.isVisible = selectedSetupMethod == SetupMethods.Adb
        page.step5cOptional.isVisible = selectedSetupMethod == SetupMethods.Adb

        if(selectedSetupMethod == SetupMethods.Shizuku) {
            val installed = ctx.isPackageInstalled(SHIZUKU_PKG)
            page.step1.buttonEnabled = !installed
            if(installed) {
                page.step1.buttonText = getString(R.string.onboarding_adb_shizuku_install_button_done)
                page.step1.iconSrc = R.drawable.ic_twotone_check_circle_24dp
            }
            else {
                page.step1.buttonText = getString(R.string.onboarding_adb_shizuku_install_button)
                page.step1.iconSrc = R.drawable.ic_numeric_1_circle_outline
            }

            page.step2.buttonEnabled = !(shizukuAlive && installed)
            if(shizukuAlive && installed) {
                page.step2.buttonText = getString(R.string.onboarding_adb_shizuku_open_button_done)
                page.step2.iconSrc = R.drawable.ic_twotone_check_circle_24dp
            }
            else {
                page.step2.buttonText = getString(R.string.onboarding_adb_shizuku_open_button)
                page.step2.iconSrc = R.drawable.ic_numeric_2_circle_outline
            }

            page.step3.buttonText = getString(R.string.onboarding_adb_shizuku_grant_button)

            page.step1.bodyText = getString(R.string.onboarding_adb_shizuku_install_instruction)
            page.step2.bodyText = getString(R.string.onboarding_adb_shizuku_open_instruction)
            page.step3.bodyText = getString(R.string.onboarding_adb_shizuku_grant_instruction)

            page.title.text = getString(R.string.onboarding_adb_shizuku_title)
        }
        else {
            page.step1.iconSrc = R.drawable.ic_numeric_1_circle_outline
            page.step2.iconSrc = R.drawable.ic_numeric_2_circle_outline

            page.step1.buttonText = getString(R.string.onboarding_adb_manual_step1_button)
            page.step2.buttonText = null
            page.step3.buttonText = null
            page.step1.bodyText = getString(R.string.onboarding_adb_manual_step1)
            page.step2.bodyText = getString(R.string.onboarding_adb_manual_step2)
            page.step3.bodyText = getString(R.string.onboarding_adb_manual_step3)
            page.step4.bodyText = getString(R.string.onboarding_adb_manual_step4, ctx.packageName)
            page.step6.bodyText = getString(R.string.onboarding_adb_manual_step5)
            page.step5b.bodyText = getString(R.string.onboarding_adb_manual_step5b_required, ctx.packageName)
            page.step5cOptional.bodyText = getString(R.string.onboarding_adb_manual_step5c, ctx.packageName)

            page.title.text = getString(R.string.onboarding_adb_adb_title)
        }
    }

    private fun createTransition(entering: Boolean, start: View, end: View): MaterialSharedAxis {
        val transition = MaterialSharedAxis(MaterialSharedAxis.X, entering)
        transition.duration = UiMotion.DURATION_STANDARD
        transition.interpolator = UiMotion.EASE_OUT

        // Add targets for this transition to explicitly run transitions only on these views. Without
        // targeting, a MaterialSharedAxis transition would be run for every view in the
        // the ViewGroup's layout.
        transition.addTarget(start)
        transition.addTarget(end)
        return transition
    }

    private val isFirstPage: Boolean
        get() = currentPage == 1
    private val isLastPage: Boolean
        get() = currentPage == pageMap.size

    companion object
    {
        fun newInstance() = OnboardingFragment()

        const val SHIZUKU_PKG = "moe.shizuku.privileged.api"

        const val REQUEST_CODE_SHIZUKU_GRANT = 1

        const val PAGE_WELCOME = 1
        const val PAGE_SURFACE = 2
        const val PAGE_MODE_SELECT = 3
        const val PAGE_LIMITATIONS = 4
        const val PAGE_METHOD_SELECT = 5
        const val PAGE_ADB_SETUP = 6
        const val PAGE_RUNTIME_PERMISSIONS = 7
        const val PAGE_PRIVACY = 8
        const val PAGE_READY = 9
    }
}