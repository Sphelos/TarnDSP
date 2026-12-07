package me.timschneeberger.rootlessjamesdsp.fragment

import android.content.res.ColorStateList
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.lifecycle.LifecycleCoroutineScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.model.preset.Preset
import me.timschneeberger.rootlessjamesdsp.service.BaseAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.service.RootlessAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.broadcastPresetLoadEvent
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.dpToPx
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.resolveColorAttribute
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import timber.log.Timber
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Owns the 180 ms Live Telemetry HUD and 1-tap Quick Preset Strip so [DspFragment]
 * stays focused on DSP card grouping, navigation, and responsive layout.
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
    private val quickPresetStrip: HorizontalScrollView,
    private val quickPresetChips: ChipGroup,
    private val isAttached: () -> Boolean,
) {
    private val hudHandler = Handler(Looper.getMainLooper())
    private var lastHudStatus: String? = null
    private var lastHudMetrics: String? = null
    private var lastHudBypass: String? = null
    private var lastHudDrops: String? = null
    private var lastHudClipText: String? = null
    private var lastHudEarText: String? = null
    private var lastHudEarLevel: Int = -1
    private var lastHudDotState: Int = -1

    private var activeQuickPresetName: String? = null
    private var lastPresetNames: List<String> = emptyList()

    private val hudTick = object : Runnable {
        override fun run() {
            updateHud()
            hudHandler.postDelayed(this, 180L)
        }
    }

    fun start() {
        if (isRootless() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            RootlessAudioProcessorService.liveHudActive = true
            hudHandler.removeCallbacks(hudTick)
            hudHandler.post(hudTick)
        }
    }

    fun stop() {
        hudHandler.removeCallbacks(hudTick)
        if (isRootless() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            RootlessAudioProcessorService.liveHudActive = false
        }
    }

    fun scheduleImmediateUpdate(delayMs: Long = 50L) {
        hudHandler.postDelayed({ updateHud() }, delayMs)
    }

    fun updateHud() {
        if (!isAttached()) return
        if (!isRootless() || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || BaseAudioProcessorService.activeServices <= 0) {
            liveTelemetryCard.isVisible = false
            return
        }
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

    fun refreshQuickPresetStrip(scope: LifecycleCoroutineScope, force: Boolean) {
        if (!isAttached()) return
        if (!prefsApp.get<Boolean>(R.string.key_hud_show_preset_strip)) {
            quickPresetStrip.isVisible = false
            return
        }
        val appCtx = quickPresetStrip.context.applicationContext
        scope.launch {
            val presetFiles = withContext(Dispatchers.IO) {
                val dir = File(appCtx.getExternalFilesDir(null), "Presets")
                dir.listFiles { f -> f.isFile && f.extension.equals("tar", ignoreCase = true) }
                    ?.sortedBy { it.nameWithoutExtension.lowercase(Locale.ROOT) }
                    ?: emptyList()
            }
            if (!isAttached()) return@launch
            val names = presetFiles.map { it.nameWithoutExtension }
            if (!force && names == lastPresetNames) return@launch
            lastPresetNames = names

            if (presetFiles.isEmpty()) {
                quickPresetStrip.isVisible = false
                return@launch
            }

            val ctx = quickPresetStrip.context
            val surfaceColor = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorSurface)
            val primaryColor = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorPrimary)
            val outlineColor = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorOutlineVariant)
            val onSurface = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorOnSurface)
            val primaryContainer = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorPrimaryContainer)

            quickPresetChips.removeAllViews()
            presetFiles.forEach { file ->
                val label = file.nameWithoutExtension
                val isActive = label == activeQuickPresetName
                val chip = Chip(ctx).apply {
                    text = label
                    isCheckable = true
                    isChecked = isActive
                    chipMinHeight = 32.dpToPx.toFloat()
                    shapeAppearanceModel = shapeAppearanceModel.toBuilder()
                        .setAllCornerSizes(10.dpToPx.toFloat())
                        .build()
                    chipStrokeWidth = 1.dpToPx.toFloat()
                    chipStrokeColor = ColorStateList.valueOf(if (isActive) primaryColor else outlineColor)
                    chipBackgroundColor = ColorStateList.valueOf(if (isActive) primaryContainer else surfaceColor)
                    setTextColor(if (isActive) primaryColor else onSurface)
                    textSize = 12f
                    setEnsureMinTouchTargetSize(false)
                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        loadQuickPreset(scope, file.name, label)
                    }
                }
                quickPresetChips.addView(chip)
            }
            quickPresetStrip.isVisible = true
        }
    }

    private fun loadQuickPreset(scope: LifecycleCoroutineScope, fileName: String, displayName: String) {
        val ctx = quickPresetStrip.context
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
}
