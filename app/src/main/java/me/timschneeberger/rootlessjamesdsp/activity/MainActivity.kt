package me.timschneeberger.rootlessjamesdsp.activity

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PersistableBundle
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import androidx.core.graphics.ColorUtils
import android.annotation.SuppressLint
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.core.content.getSystemService
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.preference.DialogPreference.TargetFragment
import androidx.preference.Preference
import androidx.transition.ChangeBounds
import androidx.transition.Transition
import androidx.transition.TransitionListenerAdapter
import androidx.transition.TransitionManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.backup.BackupManager
import me.timschneeberger.rootlessjamesdsp.databinding.ActivityDspMainBinding
import me.timschneeberger.rootlessjamesdsp.flavor.UpdateManager
import me.timschneeberger.rootlessjamesdsp.fragment.DspFragment
import me.timschneeberger.rootlessjamesdsp.fragment.FileLibraryDialogFragment
import me.timschneeberger.rootlessjamesdsp.fragment.HomeChromeViews
import me.timschneeberger.rootlessjamesdsp.fragment.LibraryLoadErrorFragment
import me.timschneeberger.rootlessjamesdsp.interop.JamesDspWrapper
import me.timschneeberger.rootlessjamesdsp.model.ProcessorMessage
import me.timschneeberger.rootlessjamesdsp.model.preset.Preset
import me.timschneeberger.rootlessjamesdsp.preference.FileLibraryPreference
import me.timschneeberger.rootlessjamesdsp.service.BaseAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.service.RootlessAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.service.ShizukuSubmixClient
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.AnonymousCounterManager
import me.timschneeberger.rootlessjamesdsp.utils.CrashReportManager
import me.timschneeberger.rootlessjamesdsp.utils.CustomFontManager
import me.timschneeberger.rootlessjamesdsp.utils.Result
import me.timschneeberger.rootlessjamesdsp.utils.SdkCheck
import me.timschneeberger.rootlessjamesdsp.utils.UiMotion
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AssetManagerExtensions.installPrivateAssets
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.broadcastPresetLoadEvent
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.check
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.dpToPx
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.getAppName
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.resolveColorAttribute
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.restoreDspSettings
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showSingleChoiceAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showYesNoAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.PermissionExtensions.hasDumpPermission
import me.timschneeberger.rootlessjamesdsp.utils.extensions.PermissionExtensions.hasProjectMediaAppOp
import me.timschneeberger.rootlessjamesdsp.utils.extensions.PermissionExtensions.hasRecordPermission
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import me.timschneeberger.rootlessjamesdsp.utils.sdkAbove
import me.timschneeberger.rootlessjamesdsp.utils.storage.StorageUtils
import me.timschneeberger.rootlessjamesdsp.utils.storage.Tar
import me.timschneeberger.rootlessjamesdsp.view.FloatingToggleButton
import me.timschneeberger.rootlessjamesdsp.view.LiquidGlassView
import org.koin.core.component.inject
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.util.Timer
import kotlin.concurrent.schedule


class MainActivity : BaseActivity() {
    override val edgeToEdgeTopBar = true

    /* UI bindings */
    lateinit var binding: ActivityDspMainBinding
    private lateinit var dspFragment: DspFragment
    private var topCapsuleActiveCount: Int = 0
    private var topCapsuleSampleRate: Int = 0

    /* Rootless version */
    private lateinit var mediaProjectionManager: MediaProjectionManager
    private lateinit var capturePermissionLauncher: ActivityResultLauncher<Intent>

    private var hasLoadFailed = false
    private var navHideOnScroll = false
    private var topCapsuleHidden = false
    private var bottomDockHidden = false
    private var lastTopInsetPx = 0
    private var isMonitorExpanded = false
    private var monitorPanelAnimator: ValueAnimator? = null
    private var monitorPanelTargetHeight = 0
    private val updateManager: UpdateManager by inject()
    private val topSignalDotDrawable = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private val activeDockCategoryDrawable by lazy {
        GradientDrawable().apply { cornerRadius = 4.dpToPx.toFloat() }
    }
    private val dockRippleRes by lazy { R.drawable.ripple_control_4dp }
    private val topDotPrimaryColor by lazy { resolveColorAttribute(com.google.android.material.R.attr.colorPrimary) }
    private val topDotSecondaryColor by lazy { resolveColorAttribute(com.google.android.material.R.attr.colorSecondary) }
    private val topDotOutlineColor by lazy { resolveColorAttribute(com.google.android.material.R.attr.colorOutlineVariant) }

    private val isTabletSplitMode: Boolean
        get() = ::binding.isInitialized && binding.tabletSplitRoot != null

    private var processorService: BaseAudioProcessorService? = null
    private var processorServiceBound: Boolean = false

    private val processorServiceConnection by lazy {
        object : ServiceConnection {
            override fun onServiceConnected(className: ComponentName, service: IBinder) {
                Timber.d("Service connected")

                processorService = (service as BaseAudioProcessorService.LocalBinder).service
                processorServiceBound = true

                if (isRootless())
                    binding.powerToggle.isToggled = true
                updateTopCapsuleTelemetry()
            }

            override fun onServiceDisconnected(arg0: ComponentName) {
                Timber.d("Service disconnected")

                processorService = null
                processorServiceBound = false
                updateTopCapsuleTelemetry()
            }
        }
    }

    private var broadcastReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Constants.ACTION_SERVICE_STOPPED -> {
                    if(isRootless())
                        binding.powerToggle.isToggled = false
                    updateTopCapsuleTelemetry()
                }
                Constants.ACTION_SERVICE_STARTED -> {
                    if(isRootless())
                        binding.powerToggle.isToggled = true
                    updateTopCapsuleTelemetry()
                }
                Constants.ACTION_REPORT_SAMPLE_RATE -> {
                    topCapsuleSampleRate = intent.getFloatExtra(Constants.EXTRA_SAMPLE_RATE, 0f).toInt()
                    updateTopCapsuleTelemetry()
                }
            }
        }
    }

    @SuppressLint("BatteryLife")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        savedInstanceState?.let {
            hasLoadFailed = it.getBoolean(STATE_LOAD_FAILED)
        }

        val firstBoot = prefsVar.get<Boolean>(R.string.key_first_boot)
        val installedVer = prefsVar.get<Int>(R.string.key_assets_installed_version)
        val needsAssetInstall = firstBoot || installedVer != BuildConfig.VERSION_CODE
        val appContext = applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            if (needsAssetInstall || !File(appContext.getExternalFilesDir(null), "Convolver").exists()) {
                appContext.assets.installPrivateAssets(appContext, force = firstBoot)
                prefsVar.set(R.string.key_assets_installed_version, BuildConfig.VERSION_CODE)
            }
        }

        mediaProjectionManager = getSystemService<MediaProjectionManager>()!!
        binding = ActivityDspMainBinding.inflate(layoutInflater)

        val check = applicationContext.check()
        if(check != 0) {
            toast("($check) Cannot launch application. Please re-download the latest version from GitHub Releases (Sphelos/TarnDSP).")
            Timber.e(UnsupportedOperationException("Launch error $check; package=${packageName}; app_name=${getAppName()}"))
            quitGracefully()
            return
        }

        // Setup views
        setContentView(binding.root)
        binding.topBrandTitle.text = getAppName()
        applyTabletRailSide(prefsApp.get(R.string.key_tablet_controls_right), animate = false)
        applyTopStatusScrim()
        updateTopCapsuleTelemetry()

        // Load main fragment
        dspFragment = DspFragment.newInstance()
        if(!hasLoadFailed)
            supportFragmentManager.beginTransaction()
                .replace(R.id.dsp_fragment_container, dspFragment)
                .commit()
        else
            showLibraryLoadError()

        // Rootless: Check permissions and launch onboarding if required
        if(SdkCheck.isQ && isRootless() && (!hasDumpPermission() || !hasRecordPermission())) {
            Timber.i("Launching onboarding (first boot: $firstBoot)")

            startActivity(Intent(this, OnboardingActivity::class.java).apply {
                putExtra(OnboardingActivity.EXTRA_FIX_PERMS, !firstBoot)
            })
            this.finish()
            return
        }

        // One-time opt-in crash reporting prompt for users who already finished onboarding
        if (!firstBoot) {
            binding.root.post {
                if (!isFinishing && !isDestroyed) {
                    CrashReportManager.showFirstRunPromptIfNeeded(this)
                }
            }
        }

        // Attach live GPU frosted glass backdrop (rectangular 6 dp outer radius, uniform 1 dp hairline)
        val bgProvider = { window.decorView.background }
        val glassOutlineColor = resolveColorAttribute(com.google.android.material.R.attr.colorOutlineVariant)
        val glassOutlineWidth = 1.dpToPx.toFloat()
        val glassRadius = 6.dpToPx.toFloat()

        binding.topGlassCapsule.attachBackdrop(binding.contentMain.root, bgProvider)
        binding.topGlassCapsule.apply {
            customCornerRadiusPx = glassRadius
            outlineColorOverride = glassOutlineColor
            outlineWidthPxOverride = glassOutlineWidth
        }

        binding.topGlassCapsule.setOnClickListener {
            if (::dspFragment.isInitialized && !hasLoadFailed) {
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                if (topCapsuleHidden) setTopCapsuleHidden(false)
                dspFragment.resortAndScrollToTop()
            }
        }
        UiMotion.attachPressScale(binding.topGlassCapsule, pressedScale = 0.99f)

        binding.bottomGlassDock.attachBackdrop(binding.contentMain.root, bgProvider)
        binding.bottomGlassDock.apply {
            customCornerRadiusPx = glassRadius
            outlineColorOverride = glassOutlineColor
            outlineWidthPxOverride = glassOutlineWidth
        }
        binding.bottomGlassDock.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            val newH = bottom - top
            if (newH != (oldBottom - oldTop) && newH > 0) {
                updateBottomDeckInset()
            }
        }
        binding.root.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if ((right - left) != (oldRight - oldLeft)) {
                updateGlassBarWidths()
            }
        }
        binding.root.post {
            updateGlassBarWidths()
            updateBottomDeckInset()
        }
        setupCategoryDock()

        // Bottom frosted glass dock: preset rail above category keys and Settings · Power · More.
        binding.dockPresetAddBtn.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            openPresetsDialog()
        }
        UiMotion.attachPressScale(binding.dockPresetAddBtn, pressedScale = 0.94f)

        binding.actionSettingsBtn.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        UiMotion.attachPressScale(binding.actionSettingsBtn, pressedScale = 0.94f)

        binding.actionMoreBtn.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            showGlassMoreMenu()
        }
        UiMotion.attachPressScale(binding.actionMoreBtn, pressedScale = 0.94f)

        binding.tabletFlipSideBtn.tooltipText = getString(R.string.tablet_switch_rail_side)
        binding.tabletFlipSideBtn.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val next = !prefsApp.get<Boolean>(R.string.key_tablet_controls_right)
            prefsApp.set(R.string.key_tablet_controls_right, next)
            applyTabletRailSide(next, animate = true)
        }
        UiMotion.attachPressScale(binding.tabletFlipSideBtn, pressedScale = 0.92f)

        IntentFilter(Constants.ACTION_SERVICE_STOPPED).apply {
            addAction(Constants.ACTION_SERVICE_STARTED)
            addAction(Constants.ACTION_REPORT_SAMPLE_RATE)
            registerLocalReceiver(broadcastReceiver, this)
        }
        registerLocalReceiver(processorMessageReceiver, IntentFilter(Constants.ACTION_PROCESSOR_MESSAGE))

        // Rootless: don't toggle on click, we handle that in the onClickListener
        binding.powerToggle.toggleOnClick = false
        binding.powerToggle.setOnToggleClickListener(object : FloatingToggleButton.OnToggleClickListener{
            override fun onClick() {
                sdkAbove(Build.VERSION_CODES.R) {
                    binding.powerToggle.performHapticFeedback(
                        if(binding.powerToggle.isToggled)
                            HapticFeedbackConstants.CONFIRM
                        else
                            HapticFeedbackConstants.REJECT
                    )
                }

                if(SdkCheck.isQ && isRootless()) {
                    if (binding.powerToggle.isToggled) {
                        // Currently on, let's turn it off
                        RootlessAudioProcessorService.stop(this@MainActivity)
                        binding.powerToggle.isToggled = false
                    } else {
                        // Currently off, let's turn it on
                        requestCapturePermission()
                    }
                }
            }
        })

        if (SdkCheck.isQ && isRootless()) {
            capturePermissionLauncher = registerForActivityResult(
                ActivityResultContracts.StartActivityForResult()
            ) { result ->
                if (result.resultCode == RESULT_OK && isRootless()) {
                    app.mediaProjectionStartIntent = result.data
                    binding.powerToggle.isToggled = true
                    RootlessAudioProcessorService.start(this, result.data)
                } else {
                    binding.powerToggle.isToggled = false
                }
            }
        }

        // Rootless: request capture permission instantly, if redirected from onboarding
        if (SdkCheck.isQ && isRootless()) {
            if (intent.getBooleanExtra(EXTRA_FORCE_SHOW_CAPTURE_PROMPT, false)) {
                requestCapturePermission()
            }
        }

        // Load initial preference states
        val initialPrefList = arrayOf(R.string.key_appearance_nav_hide, R.string.key_powered_on)
        for (pref in initialPrefList)
            this.onSharedPreferenceChanged(prefsApp.preferences, getString(pref))

        sendLocalBroadcast(Intent(Constants.ACTION_PREFERENCES_UPDATED))

        showAndroid15Alert()

        dspFragment.setUpdateCardOnClick { updateManager.installUpdate(this) }
        dspFragment.setUpdateCardOnCloseClick(::dismissUpdate)
        checkForUpdates()

        // Handle potential incoming file intent
        if(intent?.action == Intent.ACTION_VIEW) {
            intent.data?.let { handleFileIntent(it) }
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if(key == getString(R.string.key_appearance_nav_hide)) {
            navHideOnScroll = prefsApp.get(R.string.key_appearance_nav_hide)
            if (!navHideOnScroll) {
                setBottomDockHidden(false)
            }
        }
        else if(key == getString(R.string.key_powered_on) && !hasLoadFailed && !isRootless()) {
            binding.powerToggle.isToggled = prefsApp.get(R.string.key_powered_on)
        }
        else if(key == getString(R.string.key_tablet_controls_right) && isTabletSplitMode) {
            applyTabletRailSide(prefsApp.get(R.string.key_tablet_controls_right), animate = true)
        }

        super.onSharedPreferenceChanged(sharedPreferences, key)

        if (key == getString(R.string.key_appearance_bg_texture) ||
            key == getString(R.string.key_appearance_bg_texture_intensity) ||
            key == getString(R.string.key_appearance_bg_texture_seed)
        ) {
            refreshGlassBackdrops()
        }
    }

    override fun onWindowBackdropReady() {
        super.onWindowBackdropReady()
        refreshGlassBackdrops()
    }

    private fun refreshGlassBackdrops() {
        if (!::binding.isInitialized) return
        if (!topCapsuleHidden) {
            binding.topGlassCapsule.refreshBackdrop()
        }
        binding.bottomGlassDock.refreshBackdrop()
    }

    internal fun refreshQuickPresets() {
        if (::dspFragment.isInitialized && dspFragment.isAdded) {
            dspFragment.refreshQuickPresets()
        }
    }

    internal fun attachNoticesToTabletRail(noticesView: View) {
        val slot = binding.tabletRailNoticesSlot ?: return
        (noticesView.parent as? ViewGroup)?.removeView(noticesView)
        slot.removeAllViews()
        slot.addView(
            noticesView,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    internal fun detachNoticesFromTabletRail(noticesView: View) {
        val slot = binding.tabletRailNoticesSlot ?: return
        if (noticesView.parent === slot) {
            slot.removeView(noticesView)
        }
    }

    private fun applyTabletRailSide(controlsRight: Boolean, animate: Boolean) {
        val splitRoot = binding.tabletSplitRoot ?: return
        val rail = binding.tabletControlRail ?: return
        val deck = binding.contentMain.root

        val desiredFirst = if (controlsRight) deck else rail
        val desiredSecond = if (controlsRight) rail else deck
        if (splitRoot.getChildAt(0) === desiredFirst && splitRoot.getChildAt(1) === desiredSecond) {
            return
        }

        if (animate) {
            val transition = ChangeBounds().apply {
                duration = 220L
                interpolator = UiMotion.EASE_OUT
                addListener(object : TransitionListenerAdapter() {
                    override fun onTransitionEnd(transition: Transition) {
                        refreshGlassBackdrops()
                    }
                })
            }
            TransitionManager.beginDelayedTransition(splitRoot, transition)
        }

        splitRoot.removeView(desiredFirst)
        splitRoot.removeView(desiredSecond)
        splitRoot.addView(desiredFirst, 0)
        splitRoot.addView(desiredSecond, 1)

        splitRoot.post { refreshGlassBackdrops() }
    }

    private fun updateTabletRailWidth() {
        val rail = binding.tabletControlRail ?: return
        val totalWidth = binding.root.width
        if (totalWidth <= 0) return
        val targetWidth = (totalWidth * 0.30f).toInt().coerceIn(288.dpToPx, 324.dpToPx)
        val lp = rail.layoutParams
        if (lp.width != targetWidth) {
            lp.width = targetWidth
            rail.layoutParams = lp
            rail.post { refreshGlassBackdrops() }
        }
    }

    internal fun getHomeChromeViews(): HomeChromeViews = HomeChromeViews(
        metersContainer = binding.topHudMetersContainer,
        meterLFill = binding.topHudMeterLFill,
        meterRFill = binding.topHudMeterRFill,
        peakLText = binding.topHudPeakL,
        peakRText = binding.topHudPeakR,
        metaRow = binding.topHudMetaRow,
        metricsText = binding.topHudMetrics,
        clipBadge = binding.topHudClipBadge,
        earSafetyBadge = binding.topHudEarSafetyBadge,
        bypassBtn = binding.topHudBypassBtn,
        dockPresetRailContainer = binding.dockPresetRailContainer,
        dockPresetDivider = binding.dockPresetDivider,
        dockPresetRecycler = binding.dockPresetRecycler,
        dockPresetEmptyHint = binding.dockPresetEmptyHint,
        setMonitorExpanded = { expanded -> setMonitorExpanded(expanded) },
        refreshTopCapsuleState = { updateTopCapsuleTelemetry() },
    )

    private fun openPresetsDialog() {
        if (isFinishing || isDestroyed || supportFragmentManager.isStateSaved) return
        if (presetDialogHost == null) {
            Timber.d("Initialize preset dialog host")
            presetDialogHost = FakePresetFragment.newInstance()
            supportFragmentManager.beginTransaction()
                .add(R.id.dsp_fragment_container, presetDialogHost!!)
                .commitNow()
        }
        presetDialogHost?.pref?.refresh()
        val dialogFragment = FileLibraryDialogFragment.newInstance("presets")
        @Suppress("DEPRECATION")
        dialogFragment.setTargetFragment(presetDialogHost, 0)
        val lifecycleCallback = object : androidx.fragment.app.FragmentManager.FragmentLifecycleCallbacks() {
            override fun onFragmentDestroyed(
                fm: androidx.fragment.app.FragmentManager,
                f: androidx.fragment.app.Fragment,
            ) {
                if (f === dialogFragment) {
                    fm.unregisterFragmentLifecycleCallbacks(this)
                    dspFragment?.refreshQuickPresets()
                }
            }
        }
        supportFragmentManager.registerFragmentLifecycleCallbacks(lifecycleCallback, false)
        try {
            dialogFragment.show(supportFragmentManager, null)
        } catch (ex: Exception) {
            supportFragmentManager.unregisterFragmentLifecycleCallbacks(lifecycleCallback)
            Timber.w(ex, "Failed to open presets dialog")
        }
    }

    private fun showGlassMoreMenu() {
        val menuView = layoutInflater.inflate(R.layout.menu_glass_popover, null) as LiquidGlassView
        menuView.apply {
            customCornerRadiusPx = 6.dpToPx.toFloat()
            outlineColorOverride = resolveColorAttribute(com.google.android.material.R.attr.colorOutlineVariant)
            outlineWidthPxOverride = 1.dpToPx.toFloat()
            attachBackdrop(binding.contentMain.root) { window.decorView.background }
        }

        val blocklistRow = menuView.findViewById<View>(R.id.menu_item_blocklist)
        val hiddenCount = prefsApp.get<String>(R.string.key_appearance_hidden_cards)
            .split(',').map(String::trim).count(String::isNotEmpty)
        val onSurfaceColor = resolveColorAttribute(com.google.android.material.R.attr.colorOnSurface)
        val hideEffectsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = 44.dpToPx
            setPadding(14.dpToPx, 8.dpToPx, 14.dpToPx, 8.dpToPx)
            isClickable = true
            isFocusable = true
            isVisible = !hasLoadFailed
            setBackgroundResource(dockRippleRes)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )

            addView(
                ImageView(this@MainActivity).apply {
                    setImageResource(R.drawable.ic_twotone_visibility_24dp)
                    imageTintList = android.content.res.ColorStateList.valueOf(onSurfaceColor)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    layoutParams = LinearLayout.LayoutParams(20.dpToPx, 20.dpToPx).apply {
                        marginEnd = 14.dpToPx
                    }
                }
            )
            addView(
                TextView(this@MainActivity).apply {
                    text = if (hiddenCount > 0) {
                        getString(R.string.hide_effects_menu_count, hiddenCount)
                    } else {
                        getString(R.string.hide_effects_menu)
                    }
                    val bodyLargeTv = android.util.TypedValue()
                    if (theme.resolveAttribute(com.google.android.material.R.attr.textAppearanceBodyLarge, bodyLargeTv, true)) {
                        setTextAppearance(bodyLargeTv.resourceId)
                    } else {
                        textSize = 16f
                    }
                    setTextColor(onSurfaceColor)
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
            )
        }
        (blocklistRow.parent as? ViewGroup)?.let { parent ->
            parent.addView(hideEffectsRow, parent.indexOfChild(blocklistRow) + 1)
        }

        // Apply active custom font & metric guard to inflated popover and dynamically added row
        CustomFontManager.applyToViewTree(menuView, CustomFontManager.getTypeface(this, prefsApp))

        val popupWidth = 252.dpToPx
        menuView.measure(
            View.MeasureSpec.makeMeasureSpec(popupWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val popupHeight = menuView.measuredHeight

        val popup = PopupWindow(menuView, popupWidth, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = 12.dpToPx.toFloat()
        }

        menuView.findViewById<View>(R.id.menu_item_presets).setOnClickListener {
            popup.dismiss()
            openPresetsDialog()
        }

        blocklistRow.setOnClickListener {
            popup.dismiss()
            startActivity(Intent(this, BlocklistActivity::class.java))
        }
        hideEffectsRow.setOnClickListener {
            popup.dismiss()
            openHideEffectsDialog()
        }

        menuView.findViewById<View>(R.id.menu_item_revert).setOnClickListener {
            popup.dismiss()
            showYesNoAlert(
                R.string.revert_confirmation_title,
                R.string.revert_confirmation
            ) {
                if (it) restoreDspSettings()
            }
        }

        val dockLoc = IntArray(2)
        binding.bottomGlassDock.getLocationOnScreen(dockLoc)
        val maxX = (binding.root.width - popupWidth - 16.dpToPx).coerceAtLeast(16.dpToPx)
        val x = (dockLoc[0] + binding.bottomGlassDock.width - popupWidth).coerceIn(16.dpToPx, maxX)
        val y = (dockLoc[1] - popupHeight - 8.dpToPx)
            .coerceAtLeast(16.dpToPx)

        menuView.pivotX = popupWidth.toFloat()
        menuView.pivotY = popupHeight.toFloat()
        menuView.alpha = 0f
        menuView.scaleX = 0.96f
        menuView.scaleY = 0.96f
        menuView.translationY = 6.dpToPx.toFloat()
        popup.showAtLocation(binding.root, Gravity.TOP or Gravity.START, x, y)
        menuView.post {
            menuView.refreshBackdrop()
            menuView.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .translationY(0f)
                .setDuration(UiMotion.DURATION_FAST)
                .setInterpolator(UiMotion.EASE_OUT)
                .start()
        }
    }

    fun openHideEffectsDialog() {
        if (hasLoadFailed || !::dspFragment.isInitialized || !dspFragment.isAdded) return
        val options = dspFragment.hideableEffectOptions()
        if (options.isEmpty()) return
        val hidden = prefsApp.get<String>(R.string.key_appearance_hidden_cards)
            .split(',').map(String::trim).filter(String::isNotEmpty).toSet()
        val labels = options.map { getString(it.second) }.toTypedArray()
        val checked = BooleanArray(options.size) { options[it].first !in hidden }
        val titleHeader = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24.dpToPx, 20.dpToPx, 24.dpToPx, 8.dpToPx)
            addView(
                TextView(this@MainActivity).apply {
                    setText(R.string.hide_effects_title)
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_HeadlineSmall)
                    setTextColor(resolveColorAttribute(com.google.android.material.R.attr.colorOnSurface))
                },
            )
            addView(
                TextView(this@MainActivity).apply {
                    setText(R.string.hide_effects_subtitle)
                    textSize = 12.5f
                    setTextColor(resolveColorAttribute(com.google.android.material.R.attr.colorOnSurfaceVariant))
                    setPadding(0, 4.dpToPx, 0, 0)
                },
            )
        }
        me.timschneeberger.rootlessjamesdsp.utils.CustomFontManager.getTypeface(this, prefsApp)?.let {
            me.timschneeberger.rootlessjamesdsp.utils.CustomFontManager.applyToViewTree(titleHeader, it)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setCustomTitle(titleHeader)
            .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setNeutralButton(R.string.hide_effects_show_all) { _, _ ->
                prefsApp.set(R.string.key_appearance_hidden_cards, "")
                dspFragment.refreshHiddenCards()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.hide_effects_save) { _, _ ->
                val hiddenIds = options.indices.filterNot { checked[it] }.map { options[it].first }
                prefsApp.set(R.string.key_appearance_hidden_cards, hiddenIds.joinToString(","))
                dspFragment.refreshHiddenCards()
            }
            .show()
        CustomFontManager.applyToDialog(dialog, prefsApp)
    }

    fun onMainContentScrolled(dy: Int, scrollY: Int = -1) {
        if (!::binding.isInitialized || isTabletSplitMode) return
        if (scrollY in 0..24) {
            if (topCapsuleHidden) setTopCapsuleHidden(false)
        } else if (scrollY > 40 && !topCapsuleHidden) {
            setTopCapsuleHidden(true)
        }
        if (!navHideOnScroll) return
        if (dy > 10 && !bottomDockHidden) {
            setBottomDockHidden(true)
        } else if (dy < -10 && bottomDockHidden) {
            setBottomDockHidden(false)
        }
    }

    override fun onTopInsetChanged(topInsetPx: Int) {
        if (!::binding.isInitialized) return
        lastTopInsetPx = topInsetPx
        binding.tabletSplitRoot?.let { splitRoot ->
            splitRoot.setPadding(
                splitRoot.paddingLeft,
                topInsetPx,
                splitRoot.paddingRight,
                splitRoot.paddingBottom,
            )
            binding.topStatusScrim.isVisible = false
            updateTopDeckInset(0)
            updateBottomDeckInset()
            binding.topGlassCapsule.post { refreshGlassBackdrops() }
            return
        }
        val scrimHeight = topInsetPx + 56.dpToPx
        binding.topStatusScrim.layoutParams = binding.topStatusScrim.layoutParams.apply {
            height = scrimHeight
        }
        applyTopStatusScrim(topInsetPx, scrimHeight)
        (binding.topGlassCapsule.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val desiredTop = topInsetPx + 6.dpToPx
            if (lp.topMargin != desiredTop) {
                lp.topMargin = desiredTop
                binding.topGlassCapsule.layoutParams = lp
            }
        }
        updateTopDeckInset(currentCapsuleExtraHeightPx())
        binding.topGlassCapsule.post { binding.topGlassCapsule.refreshBackdrop() }
    }

    private fun currentCapsuleExtraHeightPx(): Int {
        if (!::binding.isInitialized) return 0
        val panel = binding.topMonitorPanel
        if (!panel.isVisible) return 0
        return if (panel.layoutParams.height > 0) panel.layoutParams.height else panel.height
    }

    private fun updateTopDeckInset(monitorExtraPx: Int) {
        if (!::dspFragment.isInitialized) return
        if (isTabletSplitMode) {
            dspFragment.setTopOverlayInsetPx(0)
            return
        }
        // Status bar + 6dp top margin + 44dp header + expanded monitor + 10dp breathing room
        val baseHeight = lastTopInsetPx + 60.dpToPx
        dspFragment.setTopOverlayInsetPx(baseHeight + monitorExtraPx.coerceAtLeast(0))
    }

    private fun updateBottomDeckInset() {
        if (!::binding.isInitialized || !::dspFragment.isInitialized) return
        if (isTabletSplitMode) {
            dspFragment.setBottomOverlayInsetPx(0)
            return
        }
        val dockHeight = binding.bottomGlassDock.height
        val marginBottom = (binding.bottomGlassDock.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin ?: 10.dpToPx
        if (dockHeight > 0) {
            dspFragment.setBottomOverlayInsetPx(dockHeight + marginBottom + 14.dpToPx)
        }
    }

    private fun setMonitorExpanded(expanded: Boolean) {
        if (!::binding.isInitialized) return
        val panel = binding.topMonitorPanel
        if (expanded == isMonitorExpanded) {
            // Keep height synced if user toggled an internal row while already expanded (e.g., meters on/off)
            if (expanded && monitorPanelAnimator?.isRunning != true && panel.isVisible) {
                val measured = measureMonitorPanelHeight()
                if (measured > 0 && measured != monitorPanelTargetHeight) {
                    monitorPanelTargetHeight = measured
                    panel.layoutParams = panel.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
                    updateTopDeckInset(measured)
                    binding.topGlassCapsule.refreshBackdrop()
                }
            }
            return
        }
        isMonitorExpanded = expanded
        monitorPanelAnimator?.cancel()

        if (expanded) {
            val targetHeight = measureMonitorPanelHeight()
            monitorPanelTargetHeight = targetHeight
            val startHeight = if (panel.isVisible) panel.height.coerceAtLeast(0) else 0
            panel.layoutParams = panel.layoutParams.apply { height = startHeight }
            panel.alpha = if (startHeight > 0) panel.alpha else 0f
            panel.translationY = -4.dpToPx.toFloat()
            panel.isVisible = true
            updateTopDeckInset(targetHeight)

            monitorPanelAnimator = ValueAnimator.ofInt(startHeight, targetHeight).apply {
                duration = 220L
                interpolator = UiMotion.EASE_OUT
                addUpdateListener { anim ->
                    val h = anim.animatedValue as Int
                    val frac = anim.animatedFraction
                    panel.layoutParams = panel.layoutParams.apply { height = h }
                    panel.alpha = frac
                    panel.translationY = -4.dpToPx.toFloat() * (1f - frac)
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (isMonitorExpanded) {
                            panel.layoutParams = panel.layoutParams.apply {
                                height = ViewGroup.LayoutParams.WRAP_CONTENT
                            }
                            panel.alpha = 1f
                            panel.translationY = 0f
                            val finalHeight = measureMonitorPanelHeight()
                            if (finalHeight != targetHeight) {
                                monitorPanelTargetHeight = finalHeight
                                updateTopDeckInset(finalHeight)
                            }
                        }
                    }
                })
                start()
            }
        } else {
            val startHeight = if (panel.isVisible) panel.height.coerceAtLeast(0) else 0
            if (startHeight <= 0) {
                panel.isVisible = false
                panel.alpha = 0f
                panel.translationY = 0f
                monitorPanelTargetHeight = 0
                updateTopDeckInset(0)
                return
            }
            monitorPanelAnimator = ValueAnimator.ofInt(startHeight, 0).apply {
                duration = 180L
                interpolator = UiMotion.EASE_OUT
                addUpdateListener { anim ->
                    val h = anim.animatedValue as Int
                    val frac = anim.animatedFraction
                    panel.layoutParams = panel.layoutParams.apply { height = h }
                    panel.alpha = 1f - frac
                    panel.translationY = -4.dpToPx.toFloat() * frac
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (!isMonitorExpanded) {
                            panel.isVisible = false
                            panel.alpha = 0f
                            panel.translationY = 0f
                            panel.layoutParams = panel.layoutParams.apply {
                                height = ViewGroup.LayoutParams.WRAP_CONTENT
                            }
                            monitorPanelTargetHeight = 0
                            updateTopDeckInset(0)
                        }
                    }
                })
                start()
            }
        }
    }

    private fun measureMonitorPanelHeight(): Int {
        val panel = binding.topMonitorPanel
        val capsuleWidth = binding.topGlassCapsule.width.takeIf { it > 0 }
            ?: minOf(420.dpToPx, (binding.root.width - 28.dpToPx).coerceAtLeast(1))
        val widthSpec = View.MeasureSpec.makeMeasureSpec(capsuleWidth, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        panel.measure(widthSpec, heightSpec)
        return panel.measuredHeight
    }

    private fun applyTopStatusScrim(topInsetPx: Int = 0, totalHeightPx: Int = 0) {
        val bg = if (prefsApp.get<Boolean>(R.string.key_appearance_pure_black)) {
            Color.BLACK
        } else {
            resolveColorAttribute(android.R.attr.colorBackground)
        }
        val statusStop = if (totalHeightPx > 0 && topInsetPx > 0) {
            (topInsetPx.toFloat() / totalHeightPx.toFloat()).coerceIn(0.20f, 0.55f)
        } else {
            0.35f
        }
        val midStop = (statusStop + (1f - statusStop) * 0.45f).coerceAtMost(0.85f)
        val drawable = GradientDrawable().apply {
            orientation = GradientDrawable.Orientation.TOP_BOTTOM
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setColors(
                    intArrayOf(
                        ColorUtils.setAlphaComponent(bg, 0x9E),
                        ColorUtils.setAlphaComponent(bg, 0x58),
                        ColorUtils.setAlphaComponent(bg, 0x1E),
                        ColorUtils.setAlphaComponent(bg, 0x00),
                    ),
                    floatArrayOf(0f, statusStop, midStop, 1f),
                )
            } else {
                colors = intArrayOf(
                    ColorUtils.setAlphaComponent(bg, 0x9E),
                    ColorUtils.setAlphaComponent(bg, 0x48),
                    ColorUtils.setAlphaComponent(bg, 0x00),
                )
            }
        }
        binding.topStatusScrim.background = drawable
    }

    fun updateTopCapsuleActiveCount(activeCount: Int) {
        topCapsuleActiveCount = activeCount
        if (::binding.isInitialized) {
            updateTopCapsuleTelemetry()
        }
    }

    private fun updateTopCapsuleTelemetry() {
        if (!::binding.isInitialized) return
        val running = if (isRootless()) processorService != null else prefsApp.get<Boolean>(R.string.key_powered_on)
        val idleGated = isRootless() && running && RootlessAudioProcessorService.liveIdleGated
        val bypassed = isRootless() && running && RootlessAudioProcessorService.liveBypassed
        val showHud = prefsApp.get<Boolean>(R.string.key_hud_enable)

        val dotColor = when {
            bypassed -> topDotSecondaryColor
            running && !idleGated -> topDotPrimaryColor
            else -> topDotOutlineColor
        }
        topSignalDotDrawable.setColor(dotColor)
        if (binding.topSignalDot.background !== topSignalDotDrawable) {
            binding.topSignalDot.background = topSignalDotDrawable
        }
        val liveSr = if (topCapsuleSampleRate > 0) topCapsuleSampleRate else RootlessAudioProcessorService.liveSampleRate
        val prefix = when {
            !running -> getString(R.string.hud_state_stby)
            bypassed -> getString(R.string.hud_state_byp)
            idleGated -> getString(R.string.hud_state_idle)
            !showHud && liveSr > 0 -> {
                if (liveSr % 1000 == 0) "${liveSr / 1000} kHz"
                else String.format(java.util.Locale.US, "%.1f kHz", liveSr / 1000f)
            }
            else -> getString(R.string.hud_state_live)
        }
        val label = "$prefix · $topCapsuleActiveCount ON"
        if (binding.topTelemetry.text != label) {
            binding.topTelemetry.text = label
        }
    }

    private fun updateGlassBarWidths() {
        if (!::binding.isInitialized) return
        if (isTabletSplitMode) {
            updateTabletRailWidth()
            return
        }
        val availableWidth = binding.root.width - 28.dpToPx
        var topChanged = false
        var bottomChanged = false
        if (availableWidth > 0) {
            val targetWidth = minOf(420.dpToPx, availableWidth)
            val topLp = binding.topGlassCapsule.layoutParams
            if (topLp.width != targetWidth) {
                topLp.width = targetWidth
                binding.topGlassCapsule.layoutParams = topLp
                topChanged = true
            }
            val bottomLp = binding.bottomGlassDock.layoutParams
            if (bottomLp.width != targetWidth) {
                bottomLp.width = targetWidth
                binding.bottomGlassDock.layoutParams = bottomLp
                bottomChanged = true
            }
        }
        if (topChanged && !topCapsuleHidden) {
            binding.topGlassCapsule.refreshBackdrop()
        }
        if (bottomChanged) {
            binding.bottomGlassDock.refreshBackdrop()
        }
    }

    private fun setTopCapsuleHidden(hidden: Boolean) {
        if (isTabletSplitMode && hidden) return
        topCapsuleHidden = hidden
        val capsule = binding.topGlassCapsule
        capsule.animate().cancel()
        val topMargin = (capsule.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
        val hideOffset = -(capsule.height + topMargin + 8.dpToPx).toFloat()
        if (!hidden) {
            capsule.refreshBackdrop()
        }
        capsule.animate()
            .translationY(if (hidden) hideOffset else 0f)
            .alpha(if (hidden) 0f else 1f)
            .setDuration(180L)
            .setInterpolator(UiMotion.EASE_OUT)
            .start()
    }

    private fun setBottomDockHidden(hidden: Boolean) {
        if (isTabletSplitMode && hidden) return
        bottomDockHidden = hidden
        val targetY = if (hidden) (binding.bottomGlassDock.height + 28.dpToPx).toFloat() else 0f
        if (!hidden) {
            binding.bottomGlassDock.refreshBackdrop()
        }
        binding.bottomGlassDock.animate().cancel()
        binding.bottomGlassDock.animate()
            .translationY(targetY)
            .alpha(if (hidden) 0f else 1f)
            .setDuration(180L)
            .setInterpolator(UiMotion.EASE_OUT)
            .start()
    }

    private fun setupCategoryDock() {
        val categories = listOf(
            binding.dockCatAll to DspCategory.ALL,
            binding.dockCatDynamics to DspCategory.DYNAMICS,
            binding.dockCatTone to DspCategory.TONE,
            binding.dockCatSpace to DspCategory.SPACE,
            binding.dockCatStudio to DspCategory.STUDIO,
        )
        categories.forEach { (button, category) ->
            UiMotion.attachPressScale(button)
            button.setOnClickListener {
                if (dspFragment.selectedCategoryName() == category.name) return@setOnClickListener
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                if (topCapsuleHidden) setTopCapsuleHidden(false)
                dspFragment.selectCategory(category.name)
                renderCategoryDock(categories)
            }
        }
        renderCategoryDock(categories)
    }

    private fun renderCategoryDock(categories: List<Pair<TextView, DspCategory>>) {
        val primaryContainer = resolveColorAttribute(com.google.android.material.R.attr.colorPrimaryContainer)
        val onPrimaryContainer = resolveColorAttribute(com.google.android.material.R.attr.colorOnPrimaryContainer)
        val onSurfaceVariant = resolveColorAttribute(com.google.android.material.R.attr.colorOnSurfaceVariant)
        val selected = dspFragment.selectedCategoryName()

        var activeButton: TextView? = null
        categories.forEach { (button, category) ->
            val active = category.name == selected
            if (active) {
                activeButton = button
            } else {
                button.setBackgroundResource(dockRippleRes)
            }
            button.setTextColor(if (active) onPrimaryContainer else onSurfaceVariant)
        }
        activeDockCategoryDrawable.setColor(primaryContainer)
        activeButton?.let { btn ->
            if (btn.background !== activeDockCategoryDrawable) {
                btn.background = activeDockCategoryDrawable
            }
        }
    }

    private enum class DspCategory { ALL, DYNAMICS, TONE, SPACE, STUDIO }

    override fun onSaveInstanceState(outState: Bundle, outPersistentState: PersistableBundle) {
        super.onSaveInstanceState(outState, outPersistentState.apply {
            putBoolean(STATE_LOAD_FAILED, hasLoadFailed)
        })
    }

    override fun onStart() {
        super.onStart()
        bindProcessorService()
    }

    override fun onStop() {
        super.onStop()
        unbindProcessorService()
    }

    override fun onPause() {
        super.onPause()
        prefsVar.set(R.string.key_is_activity_active, false)
    }

    override fun onDestroy() {
        monitorPanelAnimator?.cancel()
        monitorPanelAnimator = null
        unregisterLocalReceiver(broadcastReceiver)
        unregisterLocalReceiver(processorMessageReceiver)

        try {
            if (processorService != null && processorServiceBound)
                unbindService(processorServiceConnection)
        }
        catch (_: Exception) {}

        processorService = null
        processorServiceBound = false

        prefsVar.set(R.string.key_is_activity_active, false)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        prefsVar.set(R.string.key_is_activity_active, true)

        if(isRootless())
            binding.powerToggle.isToggled = processorService != null
        updateTopCapsuleTelemetry()

        if (!prefsVar.get<Boolean>(R.string.key_first_boot)) {
            AnonymousCounterManager.maybePingToday(this, prefsApp, prefsVar)
        }
    }

    private fun showAndroid15Alert() {
        if(!isRootless() || !SdkCheck.isVanillaIceCream)
            return

        if(!hasProjectMediaAppOp()) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.android_15_screenshare_warning_title)
                .setMessage(R.string.android_15_screenshare_keyguard_warning)
                .setCancelable(false)
                .setPositiveButton(R.string.continue_action) { _, _ ->
                    startActivity(Intent(this, OnboardingActivity::class.java).apply {
                        putExtra(OnboardingActivity.EXTRA_FIX_PERMS, false)
                    })
                    this.finish()
                }
                .show()
            return
        }

        if(prefsVar.get<Boolean>(R.string.key_android15_screenrecord_restriction_seen))
            return

        val checkBox = CheckBox(this).apply {
            text = getString(R.string.never_show_warning_again)
            isChecked = false
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.android_15_screenshare_warning_title)
            .setMessage(R.string.android_15_screenshare_warning)
            .setView(
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(48, 32, 48, 16)
                    addView(checkBox)
                }
            )
            .setPositiveButton(R.string.tutorial) { dialog, _ ->
                prefsVar.set(R.string.key_android15_screenrecord_restriction_seen, checkBox.isChecked)
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://youtu.be/rVM13aY2rwU?t=31")))
            }
            .setNegativeButton(R.string.close) { dialog, _ ->
                prefsVar.set(R.string.key_android15_screenrecord_restriction_seen, checkBox.isChecked)
                dialog.dismiss()
            }
            .show()
    }

    private fun checkForUpdates() {
        val supportsUpdate = isRootless() && BuildConfig.GITHUB_UPDATE_REPO.isNotBlank()
        if(!supportsUpdate ||
            prefsVar.get<Long>(R.string.key_update_check_timeout) > (System.currentTimeMillis() / 1000L)) {
            Timber.d("Update check rejected due to flavor or timeout")
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            updateManager.isUpdateAvailable().collect {
                when(it) {
                    is Result.Error -> {
                        Timber.e("Update check failed")
                        Timber.d(it.exception)
                        // Retry after +2h on transient network error
                        prefsVar.set(R.string.key_update_check_timeout, (System.currentTimeMillis() / 1000L) + 7200L)
                        false
                    }
                    is Result.Success -> {
                        Timber.d("Is update available? ${it.data}")
                        // Check at most once per 24h on first startup so updates never pester the user
                        prefsVar.set(R.string.key_update_check_timeout, (System.currentTimeMillis() / 1000L) + 86400L)
                        it.data
                    }
                    else -> false
                }.let {
                    withContext(Dispatchers.Main) {
                        if (isFinishing || isDestroyed || !::dspFragment.isInitialized || !dspFragment.isAdded) {
                            return@withContext
                        }
                        val info = updateManager.getUpdateVersionInfo()
                        val isCritical = updateManager.isCriticalUpdate()
                        val skipUpdate = !isCritical && (info?.second == prefsVar.get<Int>(R.string.key_update_check_skip))
                        Timber.d("Should skip update ${info?.second} (critical=$isCritical)?: $skipUpdate")
                        val titleRes = if (isCritical) R.string.self_update_critical_notice else R.string.self_update_notice
                        dspFragment.setUpdateCardTitle(getString(titleRes, info?.first ?: "..."))
                        dspFragment.setUpdateCardVisible(it && !skipUpdate)
                    }
                }
            }
        }
    }

    private fun dismissUpdate() {
        if(!isRootless())
            return

        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.actions))
            .setItems(R.array.update_dismiss_dialog) { dialogInterface, i ->
                when(i) {
                    0 -> updateManager.installUpdate(this)
                    1 -> {
                        prefsVar.set(R.string.key_update_check_skip, updateManager.getUpdateVersionInfo()?.second ?: 0)
                        dspFragment.setUpdateCardVisible(false)
                    }
                    2 -> {
                        prefsVar.set(
                            R.string.key_update_check_timeout,
                            (System.currentTimeMillis() / 1000L) + 86400L /* +24h snooze */
                        )
                        dspFragment.setUpdateCardVisible(false)
                    }
                }
                dialogInterface.dismiss()
            }
            .setNegativeButton(getString(android.R.string.cancel)){ _, _ -> }
            .create()
            .show()
    }

    private fun showLibraryLoadError() {
        if(DEBUG_IGNORE_MISSING_LIBRARY)
            return

        hasLoadFailed = true

        supportFragmentManager
            .beginTransaction()
            .replace(R.id.dsp_fragment_container, LibraryLoadErrorFragment.newInstance())
            .commit()

        binding.powerToggle.isToggled = false
        topCapsuleHidden = false
        binding.topGlassCapsule.isVisible = false
    }

    private fun bindProcessorService() {
        if (isRootless()) {
            sdkAbove(Build.VERSION_CODES.Q) {
                Intent(this, RootlessAudioProcessorService::class.java).also { intent ->
                    val ret = bindService(intent, processorServiceConnection, 0)
                    // Service not active
                    if (!ret)
                        requestCapturePermission()
                }
            }
        }
    }

    private fun unbindProcessorService() {
        try {
            unbindService(processorServiceConnection)
        }
        catch (ex: IllegalArgumentException) {
            Timber.d("Failed to unbind service connection. Not registered?")
            Timber.i(ex)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun requestCapturePermission() {
        if (isRootless() && prefsApp.get<Boolean>(R.string.key_shizuku_submix_mode)) {
            if (ShizukuSubmixClient.isShizukuReady()) {
                binding.powerToggle.isToggled = true
                RootlessAudioProcessorService.startSubmix(this)
                return
            } else {
                toast(getString(R.string.shizuku_submix_unavailable), false)
            }
        }
        if(app.mediaProjectionStartIntent != null && isRootless() && !SdkCheck.isVanillaIceCream) {
            binding.powerToggle.isToggled = true
            RootlessAudioProcessorService.start(this, app.mediaProjectionStartIntent)
            return
        }
        try {
            capturePermissionLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
        }
        catch (ex: ActivityNotFoundException) {
            toast(getString(R.string.error_projection_api_missing))
            Timber.e(ex)
        }
    }

    private var processorMessageReceiver: BroadcastReceiver = object : BroadcastReceiver() {

        override fun onReceive(context: Context, intent: Intent) {
            when (ProcessorMessage.Type.fromInt(intent.getIntExtra(ProcessorMessage.TYPE, 0))) {
                ProcessorMessage.Type.VdcParseError -> {
                    makeSnackbar(getString(R.string.message_vdc_corrupt)).show()
                }
                ProcessorMessage.Type.ConvolverParseError -> {
                    when(ProcessorMessage.ConvolverErrorCode.fromInt(
                        intent.getIntExtra(ProcessorMessage.Param.ConvolverErrorCode.name, 0)
                    )) {
                        ProcessorMessage.ConvolverErrorCode.Corrupted -> R.string.message_irs_corrupt
                        ProcessorMessage.ConvolverErrorCode.AdvParamsInvalid -> R.string.message_convolver_advimp_invalid
                        else -> null
                    }?.let {
                        makeSnackbar(getString(it)).show()
                    }
                }
                ProcessorMessage.Type.LiveprogOutput -> {}
                ProcessorMessage.Type.LiveprogExec -> {}
                ProcessorMessage.Type.LiveprogResult -> {
                    val ret = intent.getIntExtra(ProcessorMessage.Param.LiveprogResultCode.name, 1)
                    if(ret <= 0)
                    {
                        val msg = JamesDspWrapper.eelErrorCodeToString(ret)
                        makeSnackbar(getString(R.string.message_liveprog_compile_fail) + " ($msg)").show()
                    }
                }
                else -> {}
            }
        }
    }

    private fun handleFileIntent(uri: Uri) {
        val name = StorageUtils.queryName(this, uri)
        if (name == null) {
            toast(getString(R.string.intent_import_error_file_uri))
            return
        }

        val choices = arrayOf<CharSequence>(
            getString(R.string.intent_import_mode_add),
            getString(R.string.intent_import_mode_select)
        )

        val isPreset = name.endsWith(".tar", ignoreCase = true)
        val titleRes: Int?
        val subDir: String?
        var namespace: String? = null
        var key: Int? = null
        var keyEnable: Int? = null
        when {
            isPreset -> {
                // Validate presets before saving to Presets/ (fail closed if stream cannot be opened)
                val validationStream = StorageUtils.openInputStreamSafe(this, uri)
                if (validationStream == null) {
                    Timber.e("Failed to open preset stream for validation: '$uri'")
                    showAlert(R.string.filelibrary_corrupted_title,
                        R.string.filelibrary_corrupted)
                    return
                }
                var isBackupArchive = false
                val isValid = validationStream.use {
                    Tar.Reader(it, Preset::isKnownEntry).validate { meta ->
                        if (meta[BackupManager.META_IS_BACKUP]?.toBoolean() == true) {
                            isBackupArchive = true
                            false
                        } else {
                            true
                        }
                    }
                }
                if (!isValid) {
                    Timber.e("File rejected due to invalid content (isBackup=$isBackupArchive)")
                    showAlert(
                        if (isBackupArchive) R.string.filelibrary_unsupported_format_title else R.string.filelibrary_corrupted_title,
                        if (isBackupArchive) R.string.filelibrary_is_backup_not_preset else R.string.filelibrary_corrupted
                    )
                    return
                }

                titleRes = R.string.intent_import_preset
                subDir = "Presets"
            }
            name.endsWith(".eel") -> {
                titleRes = R.string.intent_import_liveprog
                subDir = "Liveprog"
                namespace = Constants.PREF_LIVEPROG
                key = R.string.key_liveprog_file
                keyEnable = R.string.key_liveprog_enable
            }
            name.endsWith(".vdc") -> {
                titleRes = R.string.intent_import_vdc
                subDir = "DDC"
                namespace = Constants.PREF_DDC
                key = R.string.key_ddc_file
                keyEnable = R.string.key_ddc_enable
            }
            name.endsWith(".irs") || name.endsWith(".wav") || name.endsWith(".flac") -> {
                titleRes = R.string.intent_import_irs
                subDir = "Convolver"
                namespace = Constants.PREF_CONVOLVER
                key = R.string.key_convolver_file
                keyEnable = R.string.key_convolver_enable
            }
            else -> return
        }

        showSingleChoiceAlert(titleRes, choices, -1) { idx ->
            idx ?: return@showSingleChoiceAlert
            if (idx < 0 || idx > 1)
                return@showSingleChoiceAlert

            val file = StorageUtils.importFile(
                this,
                File(getExternalFilesDir(null), subDir).absolutePath,
                uri
            )

            if (file == null) {
                Timber.w("Failed to import file '$uri'")
                makeSnackbar(getString(R.string.intent_import_fail, name)).show()
                return@showSingleChoiceAlert
            }

            when (idx) {
                0 -> makeSnackbar(getString(R.string.intent_import_success, name)).show()
                1 -> {
                    lifecycleScope.launch(Dispatchers.IO) {
                        delay(250L)

                        if (isPreset) {
                            try {
                                FileInputStream(file).use {
                                    Preset.load(this@MainActivity, it)
                                }
                            }
                            catch (ex: Exception) {
                                withContext(Dispatchers.Main) {
                                    if (!isFinishing && !isDestroyed) {
                                        showAlert(getString(R.string.filelibrary_corrupted_title), ex.localizedMessage ?: "")
                                    }
                                }
                                return@launch
                            }
                        }
                        else if (namespace != null && key != null && keyEnable != null) {
                            val storedPath = getExternalFilesDir(null)?.let { root ->
                                runCatching { file.relativeTo(root).path }.getOrNull()
                            } ?: file.absolutePath
                            getSharedPreferences(namespace, MODE_PRIVATE)
                                .edit()
                                .putBoolean(getString(keyEnable), true)
                                .putString(getString(key), storedPath)
                                .apply()
                            delay(250L)
                            broadcastPresetLoadEvent()
                        }

                        withContext(Dispatchers.Main) {
                            if (!isFinishing && !isDestroyed) {
                                makeSnackbar(getString(R.string.intent_import_select_success, name)).show()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun makeSnackbar(text: String, duration: Int = Snackbar.LENGTH_SHORT): Snackbar {
        return Snackbar.make(findViewById(android.R.id.content), text, duration).also { snackbar ->
            CustomFontManager.getTypeface(this, prefsApp)?.let { tf ->
                CustomFontManager.applyToViewTree(snackbar.view, tf)
            }
        }
    }

    private fun quitGracefully() {
        Timer().schedule(2000){
            this@MainActivity.finishAndRemoveTask()
        }
    }

    class FakePresetFragment : Fragment(), TargetFragment {
        val pref by lazy {
            FileLibraryPreference(requireContext(), null).apply {
                this.type = "Presets"
                this.key = "presets"
            }
        }

        @Suppress("UNCHECKED_CAST")
        override fun <T : Preference?> findPreference(key: CharSequence): T? {
            return pref as? T
        }

        companion object {
            fun newInstance() = FakePresetFragment()
        }
    }

    private var presetDialogHost: FakePresetFragment? = null

    companion object {
        const val EXTRA_FORCE_SHOW_CAPTURE_PROMPT = "ForceShowCapturePrompt"

        private val DEBUG_IGNORE_MISSING_LIBRARY = BuildConfig.DEBUG
        private const val STATE_LOAD_FAILED = "LoadFailed"
    }
}
