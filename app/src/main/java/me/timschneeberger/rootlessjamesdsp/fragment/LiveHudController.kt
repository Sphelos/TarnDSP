package me.timschneeberger.rootlessjamesdsp.fragment

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.SettingsActivity
import me.timschneeberger.rootlessjamesdsp.model.preset.Preset
import me.timschneeberger.rootlessjamesdsp.service.BaseAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.service.RootlessAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.UiMotion
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.resolveColorAttribute
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import timber.log.Timber
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * View references owned by MainActivity's frosted glass chrome (top expandable monitor + bottom preset rail).
 */
internal data class HomeChromeViews(
    val metersContainer: View,
    val meterLFill: View,
    val meterRFill: View,
    val peakLText: TextView,
    val peakRText: TextView,
    val metaRow: View,
    val metricsText: TextView,
    val clipBadge: TextView,
    val earSafetyBadge: TextView,
    val bypassBtn: MaterialButton,
    val dockPresetRailContainer: View,
    val dockPresetDivider: View,
    val dockPresetRecycler: RecyclerView,
    val dockPresetEmptyHint: TextView,
    val setMonitorExpanded: (expanded: Boolean) -> Unit,
    val refreshTopCapsuleState: () -> Unit,
)

/**
 * Owns the expandable Active Monitor inside the top glass capsule (180 ms loop strictly while
 * playing, completely stopped when idle/off), the horizontal 1-tap preset rail inside the bottom
 * glass dock, and the dismissible Audio Conflict Alert card.
 */
internal class LiveHudController(
    private val prefsApp: Preferences.App,
    private val chrome: HomeChromeViews?,
    private val audioConflictCard: MaterialCardView,
    private val audioConflictTitle: TextView,
    private val audioConflictBody: TextView,
    private val audioConflictActionBtn: MaterialButton,
    private val audioConflictDismissBtn: ImageButton,
    private val isAttached: () -> Boolean,
    private val onConflictVisibilityChanged: (() -> Unit)? = null,
) {
    private data class DockPresetItem(
        val fileName: String,
        val displayName: String,
        val isPinnedNone: Boolean = displayName.equals("none", ignoreCase = true),
    )

    private val hudHandler = Handler(Looper.getMainLooper())
    private var started = false
    private var listenersRegistered = false
    private val appCtx get() = audioConflictCard.context
    private val hudEnableKey by lazy { appCtx.getString(R.string.key_hud_enable) }
    private val hudDisplayKeys by lazy {
        setOf(
            appCtx.getString(R.string.key_hud_show_meters),
            appCtx.getString(R.string.key_hud_show_format),
            appCtx.getString(R.string.key_hud_show_drops),
            appCtx.getString(R.string.key_hud_show_bypass_btn),
        )
    }

    private var lastHudMetrics: String? = null
    private var lastHudPeakL: String? = null
    private var lastHudPeakR: String? = null
    private var lastMeterLClip: Boolean? = null
    private var lastMeterRClip: Boolean? = null
    private var lastHudBypass: String? = null
    private var lastHudBypassState: Boolean? = null
    private var lastHudClipText: String? = null
    private var lastHudEarText: String? = null
    private var lastHudEarLevel: Int = -1

    private var lastConflictKey: String? = null
    private var dismissedConflictKey: String? = null
    private var primaryColor: Int = 0
    private var errorColor: Int = 0
    private var outlineColor: Int = 0
    private var onSurfaceColor: Int = 0
    private val earBgColors = IntArray(3)
    private val earFgColors = IntArray(3)
    private var themeColorsCached = false

    private var activeQuickPresetName: String? = null
    private val quickPresetSeq = AtomicLong(0L)
    private var lastPresetFileOrder: List<String> = emptyList()
    private var railScope: LifecycleCoroutineScope? = null
    private val railItems = mutableListOf<DockPresetItem>()
    private var railAdapter: DockPresetAdapter? = null
    private var railInitialized = false

    private val hudTick = object : Runnable {
        override fun run() {
            if (!started || !isAttached()) {
                hudHandler.removeCallbacks(this)
                return
            }
            updateHud()
            if (shouldRunFastHudLoop()) {
                hudHandler.postDelayed(this, HUD_POLL_INTERVAL_MS)
            }
        }
    }

    private val immediateUpdate = Runnable {
        if (started) {
            syncPollingState()
        } else {
            updateHud()
        }
    }

    private val serviceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Constants.ACTION_SERVICE_STARTED,
                Constants.ACTION_IDLE_STATE_CHANGED -> {
                    if (started) syncPollingState()
                }
                Constants.ACTION_SERVICE_STOPPED -> {
                    hudHandler.removeCallbacks(hudTick)
                    if (isRootless() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        RootlessAudioProcessorService.liveHudActive = false
                    }
                    if (isAttached()) {
                        chrome?.setMonitorExpanded?.invoke(false)
                        chrome?.refreshTopCapsuleState?.invoke()
                        setConflictCardVisible(false)
                    }
                }
                Constants.ACTION_SESSION_CHANGED -> {
                    if (started && !RootlessAudioProcessorService.liveIdleGated) {
                        syncPollingState()
                    }
                }
            }
        }
    }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!started) return@OnSharedPreferenceChangeListener
        if (key == hudEnableKey) {
            syncPollingState()
        } else if (key in hudDisplayKeys) {
            updateHud()
        }
    }

    init {
        chrome?.let { c ->
            c.peakLText.fontFeatureSettings = "tnum"
            c.peakRText.fontFeatureSettings = "tnum"
            c.metricsText.fontFeatureSettings = "tnum"
            c.clipBadge.fontFeatureSettings = "tnum"
            c.earSafetyBadge.fontFeatureSettings = "tnum"
            c.meterLFill.pivotX = 0f
            c.meterRFill.pivotX = 0f
            c.bypassBtn.setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                appCtx.sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_TOGGLE_BYPASS))
                scheduleImmediateUpdate(50L)
            }
            UiMotion.attachPressScale(c.bypassBtn, pressedScale = 0.96f)
        }
        audioConflictDismissBtn.setOnClickListener {
            dismissedConflictKey = lastConflictKey
            setConflictCardVisible(false)
        }
        audioConflictActionBtn.setOnClickListener {
            val ctx = audioConflictCard.context
            ctx.startActivity(Intent(ctx, SettingsActivity::class.java))
        }
    }

    private fun isServiceAndHudEligible(): Boolean =
        isRootless() &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            BaseAudioProcessorService.activeServices > 0 &&
            prefsApp.get<Boolean>(R.string.key_hud_enable)

    private fun setConflictCardVisible(visible: Boolean) {
        if (audioConflictCard.isVisible != visible) {
            audioConflictCard.isVisible = visible
            onConflictVisibilityChanged?.invoke()
        }
    }

    private fun ensureThemeColors(ctx: Context) {
        if (themeColorsCached) return
        themeColorsCached = true
        primaryColor = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorPrimary)
        errorColor = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorError)
        outlineColor = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorOutlineVariant)
        onSurfaceColor = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorOnSurface)
        earBgColors[0] = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorSecondaryContainer)
        earFgColors[0] = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorOnSecondaryContainer)
        earBgColors[1] = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorTertiaryContainer)
        earFgColors[1] = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorOnTertiaryContainer)
        earBgColors[2] = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorErrorContainer)
        earFgColors[2] = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorOnErrorContainer)
    }

    private fun shouldRunFastHudLoop(): Boolean =
        isServiceAndHudEligible() && !RootlessAudioProcessorService.liveIdleGated

    fun onIdleStateChanged() {
        if (started) {
            syncPollingState()
        }
    }

    private fun syncPollingState() {
        hudHandler.removeCallbacks(hudTick)
        if (!started || !isAttached() || !isRootless() || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            if (isRootless() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                RootlessAudioProcessorService.liveHudActive = false
            }
            chrome?.setMonitorExpanded?.invoke(false)
            return
        }
        updateHud()
        val eligible = isServiceAndHudEligible()
        RootlessAudioProcessorService.liveHudActive = eligible
        if (eligible && !RootlessAudioProcessorService.liveIdleGated) {
            hudHandler.postDelayed(hudTick, HUD_POLL_INTERVAL_MS)
        }
    }

    fun start() {
        if (!isRootless() || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            chrome?.setMonitorExpanded?.invoke(false)
            return
        }
        started = true
        if (!listenersRegistered) {
            val filter = IntentFilter().apply {
                addAction(Constants.ACTION_SERVICE_STARTED)
                addAction(Constants.ACTION_SERVICE_STOPPED)
                addAction(Constants.ACTION_SESSION_CHANGED)
                addAction(Constants.ACTION_IDLE_STATE_CHANGED)
            }
            appCtx.registerLocalReceiver(serviceReceiver, filter)
            prefsApp.registerOnSharedPreferenceChangeListener(prefListener)
            listenersRegistered = true
        }
        syncPollingState()
    }

    fun stop() {
        started = false
        hudHandler.removeCallbacksAndMessages(null)
        if (listenersRegistered) {
            try {
                appCtx.unregisterLocalReceiver(serviceReceiver)
            } catch (_: Exception) {
            }
            prefsApp.unregisterOnSharedPreferenceChangeListener(prefListener)
            listenersRegistered = false
        }
        if (isRootless() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            RootlessAudioProcessorService.liveHudActive = false
        }
    }

    fun scheduleImmediateUpdate(delayMs: Long = 50L) {
        hudHandler.removeCallbacks(immediateUpdate)
        hudHandler.postDelayed(immediateUpdate, delayMs)
    }

    fun updateHud() {
        if (!isAttached()) return
        if (!isRootless() || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || BaseAudioProcessorService.activeServices <= 0) {
            chrome?.setMonitorExpanded?.invoke(false)
            chrome?.refreshTopCapsuleState?.invoke()
            setConflictCardVisible(false)
            return
        }

        updateConflictBanner()
        chrome?.refreshTopCapsuleState?.invoke()

        val c = chrome ?: return
        val showHud = prefsApp.get<Boolean>(R.string.key_hud_enable)
        val idle = RootlessAudioProcessorService.liveIdleGated
        if (!showHud || idle) {
            c.setMonitorExpanded(false)
            return
        }

        val ctx = c.metersContainer.context
        val showMeters = prefsApp.get<Boolean>(R.string.key_hud_show_meters)
        val showFormat = prefsApp.get<Boolean>(R.string.key_hud_show_format)
        val showDrops = prefsApp.get<Boolean>(R.string.key_hud_show_drops)
        val showBypassBtn = prefsApp.get<Boolean>(R.string.key_hud_show_bypass_btn)

        val bypassed = RootlessAudioProcessorService.liveBypassed
        val sr = RootlessAudioProcessorService.liveSampleRate
        val lat = RootlessAudioProcessorService.liveLatencyMs
        val peakL = RootlessAudioProcessorService.livePeakLeftDb
        val peakR = RootlessAudioProcessorService.livePeakRightDb
        val limGr = RootlessAudioProcessorService.liveLimiterGrDb
        val clip = RootlessAudioProcessorService.liveClipping
        val underruns = RootlessAudioProcessorService.liveUnderruns

        ensureThemeColors(ctx)

        if (c.metersContainer.isVisible != showMeters) {
            c.metersContainer.isVisible = showMeters
        }
        if (showMeters) {
            val lFrac = dbToMeterFraction(peakL)
            val rFrac = dbToMeterFraction(peakR)
            c.meterLFill.scaleX = lFrac
            c.meterRFill.scaleX = rFrac

            val lClip = peakL >= -0.5f || clip
            val rClip = peakR >= -0.5f || clip
            if (lClip != lastMeterLClip) {
                lastMeterLClip = lClip
                c.meterLFill.setBackgroundColor(if (lClip) errorColor else primaryColor)
            }
            if (rClip != lastMeterRClip) {
                lastMeterRClip = rClip
                c.meterRFill.setBackgroundColor(if (rClip) errorColor else primaryColor)
            }

            val peakLStr = formatPeakDb(peakL)
            if (peakLStr != lastHudPeakL) {
                lastHudPeakL = peakLStr
                c.peakLText.text = peakLStr
            }
            val peakRStr = formatPeakDb(peakR)
            if (peakRStr != lastHudPeakR) {
                lastHudPeakR = peakRStr
                c.peakRText.text = peakRStr
            }
        }

        val metricsParts = ArrayList<String>(3)
        if (showFormat) {
            val srStr = if (sr > 0) {
                if (sr % 1000 == 0) "${sr / 1000} kHz" else String.format(Locale.ENGLISH, "%.1f kHz", sr / 1000f)
            } else "-- kHz"
            val latStr = if (lat > 0f) String.format(Locale.ENGLISH, "%.0f ms", lat) else "-- ms"
            metricsParts.add(srStr)
            metricsParts.add(latStr)
        }
        if (showDrops) {
            val submixTag = if (RootlessAudioProcessorService.liveSubmixActive) " · Submix" else ""
            metricsParts.add("$underruns drops$submixTag")
        }
        val showMetricsText = metricsParts.isNotEmpty()
        if (c.metricsText.isVisible != showMetricsText) {
            c.metricsText.isVisible = showMetricsText
        }
        if (showMetricsText) {
            val metricsStr = metricsParts.joinToString(" · ")
            if (metricsStr != lastHudMetrics) {
                lastHudMetrics = metricsStr
                c.metricsText.text = metricsStr
            }
        }

        if (c.clipBadge.isVisible != clip) {
            c.clipBadge.isVisible = clip
        }
        if (clip) {
            val clipText = if (limGr <= -2.5f) {
                "LIM ${limGr.roundToInt()}dB"
            } else {
                ctx.getString(R.string.hud_clip_badge)
            }
            if (clipText != lastHudClipText) {
                lastHudClipText = clipText
                c.clipBadge.text = clipText
            }
        }

        val earEnabled = RootlessAudioProcessorService.liveEarSafetyEnabled &&
            RootlessAudioProcessorService.liveEarSafetyShowHud
        val earDba = RootlessAudioProcessorService.liveEarSafetyDba
        val earRed = RootlessAudioProcessorService.liveEarSafetyReductionDb
        val earWeek = RootlessAudioProcessorService.liveEarSafetyWeeklyDosePct
        val earCeiling = RootlessAudioProcessorService.liveEarSafetyCeilingDba
        val showEar = earEnabled && !RootlessAudioProcessorService.liveEarSafetySpeakerPaused && earDba >= 30f
        if (c.earSafetyBadge.isVisible != showEar) {
            c.earSafetyBadge.isVisible = showEar
        }
        if (showEar) {
            val earText = if (earRed <= -0.5f) {
                String.format(Locale.ENGLISH, "~%ddBA %+.0fdB", earDba.roundToInt(), earRed)
            } else {
                String.format(Locale.ENGLISH, "~%ddBA %d%%", earDba.roundToInt(), earWeek.roundToInt())
            }
            if (earText != lastHudEarText) {
                lastHudEarText = earText
                c.earSafetyBadge.text = earText
            }
            val earLevel = when {
                earRed <= -0.5f || earWeek >= 100f || earDba >= earCeiling + 2f -> 2
                earWeek >= 80f || earDba >= earCeiling - 3f -> 1
                else -> 0
            }
            if (earLevel != lastHudEarLevel) {
                lastHudEarLevel = earLevel
                c.earSafetyBadge.backgroundTintList = ColorStateList.valueOf(earBgColors[earLevel])
                c.earSafetyBadge.setTextColor(earFgColors[earLevel])
            }
        }

        val showMetaRow = showMetricsText || clip || showEar
        if (c.metaRow.isVisible != showMetaRow) {
            c.metaRow.isVisible = showMetaRow
        }

        if (c.bypassBtn.isVisible != showBypassBtn) {
            c.bypassBtn.isVisible = showBypassBtn
        }
        if (showBypassBtn) {
            val bypassStr = ctx.getString(if (bypassed) R.string.action_resume_dsp else R.string.action_bypass)
            if (bypassStr != lastHudBypass) {
                lastHudBypass = bypassStr
                c.bypassBtn.text = bypassStr
            }
            if (bypassed != lastHudBypassState) {
                lastHudBypassState = bypassed
                c.bypassBtn.strokeColor = ColorStateList.valueOf(if (bypassed) primaryColor else outlineColor)
                c.bypassBtn.setTextColor(if (bypassed) primaryColor else onSurfaceColor)
            }
        }

        val hasAnyMonitorRow = showMeters || showMetaRow || showBypassBtn
        c.setMonitorExpanded(hasAnyMonitorRow)
    }

    private fun dbToMeterFraction(db: Float): Float {
        if (!db.isFinite() || db <= METER_MIN_DB) return 0f
        if (db >= 0f) return 1f
        return ((db - METER_MIN_DB) / -METER_MIN_DB).coerceIn(0f, 1f)
    }

    private fun formatPeakDb(db: Float): String {
        if (!db.isFinite() || db <= METER_MIN_DB) return "-∞"
        val rounded = db.roundToInt().coerceAtMost(0)
        return String.format(Locale.ENGLISH, "%d dB", rounded)
    }

    private fun updateConflictBanner() {
        val conflict = RootlessAudioProcessorService.liveAudioConflict
        if (conflict == null) {
            setConflictCardVisible(false)
            lastConflictKey = null
            return
        }
        if (conflict.key == dismissedConflictKey) {
            setConflictCardVisible(false)
            return
        }
        if (conflict.key != lastConflictKey || !audioConflictCard.isVisible) {
            lastConflictKey = conflict.key
            audioConflictTitle.text = conflict.title
            audioConflictBody.text = conflict.message
            setConflictCardVisible(true)
        }
    }

    private fun ensurePresetRailInitialized(c: HomeChromeViews) {
        if (railInitialized) return
        railInitialized = true
        val ctx = c.dockPresetRecycler.context
        val isTabletGrid = c.dockPresetRecycler.tag == "tablet_grid"
        val adapter = DockPresetAdapter(
            items = railItems,
            isTabletGrid = isTabletGrid,
            isActive = { it.displayName == activeQuickPresetName },
            onPresetClick = { item ->
                railScope?.let { scope ->
                    loadQuickPreset(scope, item.fileName, item.displayName)
                }
            },
        )
        railAdapter = adapter
        c.dockPresetRecycler.layoutManager = if (isTabletGrid) {
            androidx.recyclerview.widget.GridLayoutManager(ctx, 2)
        } else {
            LinearLayoutManager(ctx, RecyclerView.HORIZONTAL, false)
        }
        c.dockPresetRecycler.adapter = adapter
    }

    @SuppressLint("NotifyDataSetChanged")
    fun refreshQuickPresetStrip(scope: LifecycleCoroutineScope, force: Boolean) {
        if (!isAttached()) return
        val c = chrome ?: return
        railScope = scope
        if (!prefsApp.get<Boolean>(R.string.key_hud_show_preset_strip)) {
            c.dockPresetRailContainer.isVisible = false
            c.dockPresetDivider.isVisible = false
            return
        }
        ensurePresetRailInitialized(c)
        val appContext = appCtx.applicationContext
        val savedOrderRaw = prefsApp.get<String>(R.string.key_hud_preset_order)
        val savedOrderMap = savedOrderRaw
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .withIndex()
            .associate { (idx, name) -> name to idx }

        scope.launch {
            val presetFiles = withContext(Dispatchers.IO) {
                val dir = File(appContext.getExternalFilesDir(null), "Presets")
                val raw = dir.listFiles { f -> f.isFile && f.extension.equals("tar", ignoreCase = true) }
                    ?.toList()
                    ?: emptyList()
                raw.sortedWith(
                    compareBy<File>(
                        { if (it.nameWithoutExtension.equals("none", ignoreCase = true)) 0 else 1 },
                        { savedOrderMap[it.name] ?: Int.MAX_VALUE },
                        { it.nameWithoutExtension.lowercase(Locale.ROOT) },
                    )
                )
            }
            if (!isAttached()) return@launch

            val orderedNames = presetFiles.map { it.name }
            if (!force && orderedNames == lastPresetFileOrder && c.dockPresetRailContainer.isVisible) {
                return@launch
            }
            lastPresetFileOrder = orderedNames

            railItems.clear()
            presetFiles.forEach { file ->
                railItems.add(DockPresetItem(file.name, file.nameWithoutExtension))
            }
            railAdapter?.notifyDataSetChanged()

            val hasPresets = railItems.isNotEmpty()
            c.dockPresetRecycler.isVisible = hasPresets
            c.dockPresetEmptyHint.isVisible = !hasPresets
            c.dockPresetRailContainer.isVisible = true
            c.dockPresetDivider.isVisible = true
        }
    }

    private fun loadQuickPreset(scope: LifecycleCoroutineScope, fileName: String, displayName: String) {
        val ctx = appCtx
        val requestId = quickPresetSeq.incrementAndGet()
        scope.launch {
            val loaded: Boolean? = withContext(Dispatchers.IO) {
                if (requestId != quickPresetSeq.get()) return@withContext null
                try {
                    Preset(fileName).load()
                    true
                } catch (ex: Exception) {
                    Timber.e(ex, "Quick preset load failed: $fileName")
                    false
                }
            }
            if (loaded == null || !isAttached() || requestId != quickPresetSeq.get()) return@launch
            if (loaded) {
                activeQuickPresetName = displayName
                ctx.toast(ctx.getString(R.string.filelibrary_preset_loaded, displayName), false)
                refreshQuickPresetStrip(scope, force = true)
            } else {
                ctx.toast(ctx.getString(R.string.filelibrary_preset_load_failed, displayName), false)
            }
        }
    }

    private class DockPresetAdapter(
        private val items: List<DockPresetItem>,
        private val isTabletGrid: Boolean,
        private val isActive: (DockPresetItem) -> Boolean,
        private val onPresetClick: (DockPresetItem) -> Unit,
    ) : RecyclerView.Adapter<DockPresetAdapter.PresetViewHolder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PresetViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_dock_preset, parent, false)
            if (isTabletGrid) {
                val lp = (view.layoutParams as? ViewGroup.MarginLayoutParams)
                    ?: ViewGroup.MarginLayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                val pad = (3 * parent.resources.displayMetrics.density).toInt()
                lp.setMargins(pad, pad, pad, pad)
                view.layoutParams = lp
            }
            return PresetViewHolder(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: PresetViewHolder, position: Int) {
            holder.bind(items[position])
        }

        inner class PresetViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val card: MaterialCardView = itemView.findViewById(R.id.dock_preset_card)
            private val ledView: View = itemView.findViewById(R.id.dock_preset_led)
            private val nameView: TextView = itemView.findViewById(R.id.dock_preset_name)

            init {
                UiMotion.attachPressScale(card, pressedScale = 0.96f)
            }

            fun bind(item: DockPresetItem) {
                val ctx = itemView.context
                val active = isActive(item)
                val primary = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorPrimary)
                val surface = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorSurface)
                val outline = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorOutlineVariant)
                val onSurface = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorOnSurface)
                val onSurfaceVar = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorOnSurfaceVariant)

                nameView.text = item.displayName
                nameView.setTextColor(if (active) primary else onSurface)

                card.strokeColor = if (active) primary else outline
                card.setCardBackgroundColor(
                    if (active) ColorUtils.blendARGB(surface, primary, 0.16f)
                    else ColorUtils.setAlphaComponent(surface, 0x33)
                )
                ledView.setBackgroundColor(if (active) primary else ColorUtils.setAlphaComponent(onSurfaceVar, 0x55))

                card.setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onPresetClick(item)
                }
            }
        }
    }

    companion object {
        private const val HUD_POLL_INTERVAL_MS = 180L
        private const val METER_MIN_DB = -60f
    }
}
