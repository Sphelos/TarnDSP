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
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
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
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.broadcastPresetLoadEvent
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.resolveColorAttribute
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import timber.log.Timber
import java.io.File
import java.util.Collections
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Owns the 180 ms Live Telemetry HUD, the draggable 2-column Hardware Pad Matrix for
 * quick presets, and the dismissible Audio Conflict Alert card.
 */
internal class LiveHudController(
    private val prefsApp: Preferences.App,
    private val liveTelemetryCard: MaterialCardView,
    private val hudStatusDot: View,
    private val hudStatusText: TextView,
    private val hudUnderrunBadge: TextView,
    private val hudClipBadge: TextView,
    private val hudEarSafetyBadge: TextView,
    private val hudMetricsText: TextView,
    private val hudBypassBtn: MaterialButton,
    private val quickPresetCard: MaterialCardView,
    private val quickPresetGrid: RecyclerView,
    private val audioConflictCard: MaterialCardView,
    private val audioConflictTitle: TextView,
    private val audioConflictBody: TextView,
    private val audioConflictActionBtn: MaterialButton,
    private val audioConflictDismissBtn: ImageButton,
    private val isAttached: () -> Boolean,
) {
    private data class PresetPadItem(
        val fileName: String,
        val displayName: String,
        val isPinnedNone: Boolean = displayName.equals("none", ignoreCase = true),
    )

    private val hudHandler = Handler(Looper.getMainLooper())
    private var started = false
    private var listenersRegistered = false
    private val hudEnableKey by lazy { liveTelemetryCard.context.getString(R.string.key_hud_enable) }
    private val hudDisplayKeys by lazy {
        val ctx = liveTelemetryCard.context
        setOf(
            ctx.getString(R.string.key_hud_show_meters),
            ctx.getString(R.string.key_hud_show_format),
            ctx.getString(R.string.key_hud_show_drops),
            ctx.getString(R.string.key_hud_show_bypass_btn),
        )
    }

    private var lastHudStatus: String? = null
    private var lastHudMetrics: String? = null
    private var lastHudBypass: String? = null
    private var lastHudDrops: String? = null
    private var lastHudClipText: String? = null
    private var lastHudEarText: String? = null
    private var lastHudEarLevel: Int = -1
    private var lastHudDotState: Int = -1

    private var lastConflictKey: String? = null
    private var dismissedConflictKey: String? = null

    private var activeQuickPresetName: String? = null
    private var lastPresetFileOrder: List<String> = emptyList()
    private var padScope: LifecycleCoroutineScope? = null
    private val padItems = mutableListOf<PresetPadItem>()
    private var padAdapter: ProfilePadAdapter? = null
    private var gridInitialized = false

    private val hudTick = object : Runnable {
        override fun run() {
            if (!started || !isAttached()) {
                hudHandler.removeCallbacks(this)
                return
            }
            updateHud()
            when {
                shouldRunFastHudLoop() -> hudHandler.postDelayed(this, HUD_POLL_INTERVAL_MS)
                shouldWatchIdleGate() -> hudHandler.postDelayed(idleWatchTick, IDLE_WATCH_INTERVAL_MS)
            }
        }
    }

    // RootlessAudioProcessorService does not broadcast liveIdleGated transitions;
    // when idle-gated, stop the 180 ms loop and check the volatile flag once per second.
    private val idleWatchTick = object : Runnable {
        override fun run() {
            if (!started || !isAttached()) {
                hudHandler.removeCallbacks(this)
                return
            }
            if (!shouldWatchIdleGate()) {
                syncPollingState()
                return
            }
            hudHandler.postDelayed(this, IDLE_WATCH_INTERVAL_MS)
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
                Constants.ACTION_SERVICE_STARTED -> {
                    if (started) syncPollingState()
                }
                Constants.ACTION_SERVICE_STOPPED -> {
                    hudHandler.removeCallbacks(hudTick)
                    hudHandler.removeCallbacks(idleWatchTick)
                    if (isRootless() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        RootlessAudioProcessorService.liveHudActive = false
                    }
                    if (isAttached()) {
                        liveTelemetryCard.isVisible = false
                        audioConflictCard.isVisible = false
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
        hudMetricsText.fontFeatureSettings = "tnum"
        audioConflictDismissBtn.setOnClickListener {
            dismissedConflictKey = lastConflictKey
            audioConflictCard.isVisible = false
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

    private fun shouldRunFastHudLoop(): Boolean =
        isServiceAndHudEligible() && !RootlessAudioProcessorService.liveIdleGated

    private fun shouldWatchIdleGate(): Boolean =
        isServiceAndHudEligible() && RootlessAudioProcessorService.liveIdleGated

    private fun syncPollingState() {
        hudHandler.removeCallbacks(hudTick)
        hudHandler.removeCallbacks(idleWatchTick)
        if (!started || !isAttached() || !isRootless() || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            if (isRootless() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                RootlessAudioProcessorService.liveHudActive = false
            }
            return
        }
        updateHud()
        val eligible = isServiceAndHudEligible()
        RootlessAudioProcessorService.liveHudActive = eligible
        when {
            eligible && !RootlessAudioProcessorService.liveIdleGated -> {
                hudHandler.postDelayed(hudTick, HUD_POLL_INTERVAL_MS)
            }
            eligible -> {
                hudHandler.postDelayed(idleWatchTick, IDLE_WATCH_INTERVAL_MS)
            }
        }
    }

    fun start() {
        if (!isRootless() || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        started = true
        if (!listenersRegistered) {
            val filter = IntentFilter().apply {
                addAction(Constants.ACTION_SERVICE_STARTED)
                addAction(Constants.ACTION_SERVICE_STOPPED)
                addAction(Constants.ACTION_SESSION_CHANGED)
            }
            liveTelemetryCard.context.registerLocalReceiver(serviceReceiver, filter)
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
                liveTelemetryCard.context.unregisterLocalReceiver(serviceReceiver)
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

    companion object {
        private const val HUD_POLL_INTERVAL_MS = 180L
        private const val IDLE_WATCH_INTERVAL_MS = 1000L
    }

    fun updateHud() {
        if (!isAttached()) return
        if (!isRootless() || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || BaseAudioProcessorService.activeServices <= 0) {
            liveTelemetryCard.isVisible = false
            audioConflictCard.isVisible = false
            return
        }

        updateConflictBanner()

        val showHud = prefsApp.get<Boolean>(R.string.key_hud_enable)
        if (!showHud) {
            liveTelemetryCard.isVisible = false
            return
        }
        val ctx = liveTelemetryCard.context
        liveTelemetryCard.isVisible = true

        val showMeters = prefsApp.get<Boolean>(R.string.key_hud_show_meters)
        val showFormat = prefsApp.get<Boolean>(R.string.key_hud_show_format)
        val showDrops = prefsApp.get<Boolean>(R.string.key_hud_show_drops)
        val showBypassBtn = prefsApp.get<Boolean>(R.string.key_hud_show_bypass_btn)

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
            val dotColor = when (dotState) {
                2 -> ctx.resolveColorAttribute(com.google.android.material.R.attr.colorSecondary)
                1 -> ctx.resolveColorAttribute(com.google.android.material.R.attr.colorOutline)
                else -> ctx.resolveColorAttribute(com.google.android.material.R.attr.colorPrimary)
            }
            hudStatusDot.backgroundTintList = ColorStateList.valueOf(dotColor)
            hudStatusText.setTextColor(dotColor)
        }

        val statusStr = when {
            bypassed -> ctx.getString(R.string.hud_status_bypassed)
            idle -> ctx.getString(R.string.hud_status_idle)
            else -> ctx.getString(R.string.hud_status_active)
        }
        if (statusStr != lastHudStatus) {
            lastHudStatus = statusStr
            hudStatusText.text = statusStr
        }

        if (hudUnderrunBadge.isVisible != showDrops) {
            hudUnderrunBadge.isVisible = showDrops
        }
        if (showDrops) {
            val submixTag = if (RootlessAudioProcessorService.liveSubmixActive) " · Submix" else ""
            val dropsStr = "· $underruns drops$submixTag"
            if (dropsStr != lastHudDrops) {
                lastHudDrops = dropsStr
                hudUnderrunBadge.text = dropsStr
            }
        }

        val showClip = clip && !idle
        if (hudClipBadge.isVisible != showClip) {
            hudClipBadge.isVisible = showClip
        }
        if (showClip) {
            val clipText = if (limGr <= -2.5f) {
                "LIM ${limGr.roundToInt()}dB"
            } else {
                ctx.getString(R.string.hud_clip_badge)
            }
            if (clipText != lastHudClipText) {
                lastHudClipText = clipText
                hudClipBadge.text = clipText
            }
        }

        val earEnabled = RootlessAudioProcessorService.liveEarSafetyEnabled &&
            RootlessAudioProcessorService.liveEarSafetyShowHud
        val earDba = RootlessAudioProcessorService.liveEarSafetyDba
        val earRed = RootlessAudioProcessorService.liveEarSafetyReductionDb
        val earWeek = RootlessAudioProcessorService.liveEarSafetyWeeklyDosePct
        val earCeiling = RootlessAudioProcessorService.liveEarSafetyCeilingDba
        val showEar = earEnabled && !idle && !RootlessAudioProcessorService.liveEarSafetySpeakerPaused && earDba >= 30f
        if (hudEarSafetyBadge.isVisible != showEar) {
            hudEarSafetyBadge.isVisible = showEar
        }
        if (showEar) {
            val earText = if (earRed <= -0.5f) {
                String.format(Locale.ENGLISH, "~%ddBA · %+.0fdB", earDba.roundToInt(), earRed)
            } else {
                String.format(Locale.ENGLISH, "~%ddBA · %d%%", earDba.roundToInt(), earWeek.roundToInt())
            }
            if (earText != lastHudEarText) {
                lastHudEarText = earText
                hudEarSafetyBadge.text = earText
            }
            val earLevel = when {
                earRed <= -0.5f || earWeek >= 100f || earDba >= earCeiling + 2f -> 2
                earWeek >= 80f || earDba >= earCeiling - 3f -> 1
                else -> 0
            }
            if (earLevel != lastHudEarLevel) {
                lastHudEarLevel = earLevel
                val (bgAttr, fgAttr) = when (earLevel) {
                    2 -> com.google.android.material.R.attr.colorErrorContainer to com.google.android.material.R.attr.colorOnErrorContainer
                    1 -> com.google.android.material.R.attr.colorTertiaryContainer to com.google.android.material.R.attr.colorOnTertiaryContainer
                    else -> com.google.android.material.R.attr.colorSecondaryContainer to com.google.android.material.R.attr.colorOnSecondaryContainer
                }
                hudEarSafetyBadge.setBackgroundColor(ctx.resolveColorAttribute(bgAttr))
                hudEarSafetyBadge.setTextColor(ctx.resolveColorAttribute(fgAttr))
            }
        }

        if (hudBypassBtn.isVisible != showBypassBtn) {
            hudBypassBtn.isVisible = showBypassBtn
        }
        if (showBypassBtn) {
            val bypassStr = ctx.getString(if (bypassed) R.string.action_resume_dsp else R.string.action_bypass)
            if (bypassStr != lastHudBypass) {
                lastHudBypass = bypassStr
                hudBypassBtn.text = bypassStr
            }
        }

        val metricsParts = ArrayList<String>(3)
        if (showFormat) {
            val srStr = if (sr > 0) {
                if (sr % 1000 == 0) "${sr / 1000}k" else String.format(Locale.ENGLISH, "%.1fk", sr / 1000f)
            } else "--k"
            val latStr = if (lat > 0f) String.format(Locale.ENGLISH, "%.0fms", lat) else "--ms"
            metricsParts.add(srStr)
            metricsParts.add(latStr)
        }
        if (showMeters) {
            val peakStr = if (idle) "standby" else String.format(Locale.ENGLISH, "L %+.0f / R %+.0f dB", peakL, peakR)
            metricsParts.add(peakStr)
        }
        val showMetricsLine = metricsParts.isNotEmpty()
        if (hudMetricsText.isVisible != showMetricsLine) {
            hudMetricsText.isVisible = showMetricsLine
        }
        if (showMetricsLine) {
            val metricsStr = metricsParts.joinToString(" · ")
            if (metricsStr != lastHudMetrics) {
                lastHudMetrics = metricsStr
                hudMetricsText.text = metricsStr
            }
        }
    }

    private fun updateConflictBanner() {
        val conflict = RootlessAudioProcessorService.liveAudioConflict
        if (conflict == null) {
            if (audioConflictCard.isVisible) {
                audioConflictCard.isVisible = false
            }
            lastConflictKey = null
            return
        }
        if (conflict.key == dismissedConflictKey) {
            if (audioConflictCard.isVisible) audioConflictCard.isVisible = false
            return
        }
        if (conflict.key != lastConflictKey || !audioConflictCard.isVisible) {
            lastConflictKey = conflict.key
            audioConflictTitle.text = conflict.title
            audioConflictBody.text = conflict.message
            audioConflictCard.isVisible = true
        }
    }

    private fun ensurePadGridInitialized() {
        if (gridInitialized) return
        gridInitialized = true
        val ctx = quickPresetGrid.context
        val adapter = ProfilePadAdapter(
            items = padItems,
            isActive = { it.displayName == activeQuickPresetName },
            onPadClick = { item ->
                padScope?.let { scope ->
                    loadQuickPreset(scope, item.fileName, item.displayName)
                }
            },
        )
        padAdapter = adapter
        val glm = GridLayoutManager(ctx, 2)
        glm.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                return if (padItems.getOrNull(position)?.isPinnedNone == true) 2 else 1
            }
        }
        quickPresetGrid.layoutManager = glm
        quickPresetGrid.adapter = adapter

        val dragCallback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
            0,
        ) {
            override fun getMovementFlags(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
            ): Int {
                val pos = viewHolder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION || padItems.getOrNull(pos)?.isPinnedNone == true) {
                    return makeMovementFlags(0, 0)
                }
                return super.getMovementFlags(recyclerView, viewHolder)
            }

            override fun isLongPressDragEnabled(): Boolean = true

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder != null) {
                    viewHolder.itemView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    viewHolder.itemView.animate().scaleX(1.04f).scaleY(1.04f).alpha(0.92f).setDuration(120L).start()
                }
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder,
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                if (padItems.getOrNull(from)?.isPinnedNone == true || padItems.getOrNull(to)?.isPinnedNone == true) {
                    return false
                }
                if (from < to) {
                    for (i in from until to) Collections.swap(padItems, i, i + 1)
                } else {
                    for (i in from downTo to + 1) Collections.swap(padItems, i, i - 1)
                }
                adapter.notifyItemMoved(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                // Swipe-to-dismiss disabled
            }

            @SuppressLint("NotifyDataSetChanged")
            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                viewHolder.itemView.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(120L).start()
                val newOrder = padItems.filterNot { it.isPinnedNone }.map { it.fileName }
                lastPresetFileOrder = padItems.map { it.fileName }
                prefsApp.set(R.string.key_hud_preset_order, newOrder.joinToString("\n"))
                // Refresh pad indices (P01, P02...) cleanly after reorder
                adapter.notifyDataSetChanged()
            }
        }
        ItemTouchHelper(dragCallback).attachToRecyclerView(quickPresetGrid)
    }

    @SuppressLint("NotifyDataSetChanged")
    fun refreshQuickPresetStrip(scope: LifecycleCoroutineScope, force: Boolean) {
        if (!isAttached()) return
        padScope = scope
        if (!prefsApp.get<Boolean>(R.string.key_hud_show_preset_strip)) {
            quickPresetCard.isVisible = false
            return
        }
        ensurePadGridInitialized()
        val appCtx = quickPresetCard.context.applicationContext
        val savedOrderRaw = prefsApp.get<String>(R.string.key_hud_preset_order)
        val savedOrderMap = savedOrderRaw
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .withIndex()
            .associate { (idx, name) -> name to idx }

        scope.launch {
            val presetFiles = withContext(Dispatchers.IO) {
                val dir = File(appCtx.getExternalFilesDir(null), "Presets")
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
            if (!force && orderedNames == lastPresetFileOrder) return@launch
            lastPresetFileOrder = orderedNames

            if (presetFiles.isEmpty()) {
                quickPresetCard.isVisible = false
                return@launch
            }

            padItems.clear()
            presetFiles.forEach { file ->
                padItems.add(PresetPadItem(file.name, file.nameWithoutExtension))
            }
            padAdapter?.notifyDataSetChanged()
            quickPresetCard.isVisible = true
        }
    }

    private fun loadQuickPreset(scope: LifecycleCoroutineScope, fileName: String, displayName: String) {
        val ctx = quickPresetCard.context
        activeQuickPresetName = displayName
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                try {
                    Preset(fileName).load()
                    true
                } catch (ex: Exception) {
                    Timber.e(ex, "Quick preset load failed: $fileName")
                    false
                }
            }
            if (!isAttached()) return@launch
            if (loaded) {
                ctx.broadcastPresetLoadEvent()
                ctx.toast(ctx.getString(R.string.filelibrary_preset_loaded, displayName), false)
                refreshQuickPresetStrip(scope, force = true)
            } else {
                ctx.toast(ctx.getString(R.string.filelibrary_preset_load_failed, displayName), false)
            }
        }
    }

    private class ProfilePadAdapter(
        private val items: List<PresetPadItem>,
        private val isActive: (PresetPadItem) -> Boolean,
        private val onPadClick: (PresetPadItem) -> Unit,
    ) : RecyclerView.Adapter<ProfilePadAdapter.PadViewHolder>() {

        override fun getItemViewType(position: Int): Int {
            return if (items[position].isPinnedNone) VIEW_TYPE_FLAT_NONE else VIEW_TYPE_PAD
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PadViewHolder {
            val layoutId = if (viewType == VIEW_TYPE_FLAT_NONE) {
                R.layout.item_profile_pad_flat
            } else {
                R.layout.item_profile_pad
            }
            val view = LayoutInflater.from(parent.context).inflate(layoutId, parent, false)
            return PadViewHolder(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: PadViewHolder, position: Int) {
            val hasPinnedNone = items.firstOrNull()?.isPinnedNone == true
            val slotIndex = when {
                items[position].isPinnedNone -> 0
                hasPinnedNone -> position
                else -> position + 1
            }
            holder.bind(items[position], slotIndex)
        }

        inner class PadViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val card: MaterialCardView = itemView.findViewById(R.id.pad_card)
            private val indexView: TextView = itemView.findViewById(R.id.pad_index)
            private val ledView: View = itemView.findViewById(R.id.pad_led)
            private val nameView: TextView = itemView.findViewById(R.id.pad_name)

            fun bind(item: PresetPadItem, slotIndex: Int) {
                val ctx = itemView.context
                val active = isActive(item)
                val primary = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorPrimary)
                val surface = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorSurface)
                val outline = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorOutlineVariant)
                val onSurface = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorOnSurface)
                val onSurfaceVar = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorOnSurfaceVariant)

                indexView.text = String.format(Locale.ENGLISH, "P%02d", slotIndex)
                indexView.setTextColor(if (active) primary else onSurfaceVar)
                nameView.text = item.displayName
                nameView.setTextColor(if (active && item.isPinnedNone) primary else onSurface)

                card.strokeColor = if (active) primary else outline
                card.setCardBackgroundColor(
                    if (active) ColorUtils.blendARGB(surface, primary, 0.14f)
                    else ColorUtils.blendARGB(surface, onSurface, 0.025f)
                )
                ledView.setBackgroundColor(if (active) primary else ColorUtils.setAlphaComponent(onSurfaceVar, 0x45))

                card.setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onPadClick(item)
                }
            }
        }

        companion object {
            private const val VIEW_TYPE_FLAT_NONE = 0
            private const val VIEW_TYPE_PAD = 1
        }
    }
}
