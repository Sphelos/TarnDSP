package me.timschneeberger.rootlessjamesdsp.service

import android.content.Context
import android.media.AudioTrack
import android.os.Build
import androidx.annotation.RequiresApi
import me.timschneeberger.rootlessjamesdsp.interop.JamesDspLocalEngine
import me.timschneeberger.rootlessjamesdsp.model.preference.AudioEncoding
import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityMonitor
import me.timschneeberger.rootlessjamesdsp.utils.EarSafetyManager
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max

/**
 * Shared zero-copy per-buffer DSP processor for both MediaProjection and Shizuku Submix loops.
 * Handles direct ByteBuffers, fast decimated silence scanning, 12 ms click-free dry/wet
 * crossfades, smooth wake/preset fade-ins, and decimated peak/limiter telemetry.
 */
@RequiresApi(Build.VERSION_CODES.Q)
internal class AudioFrameProcessor(
    private val encoding: AudioEncoding,
    sampleRate: Int,
    bufferSizeBytes: Int,
    initialBypassState: Boolean,
) {
    val inBuf: ByteBuffer = ByteBuffer.allocateDirect(bufferSizeBytes).order(ByteOrder.nativeOrder())
    val outBuf: ByteBuffer = ByteBuffer.allocateDirect(bufferSizeBytes).order(ByteOrder.nativeOrder())

    private val inFloatView = inBuf.asFloatBuffer()
    private val outFloatView = outBuf.asFloatBuffer()
    private val inShortView = inBuf.asShortBuffer()
    private val outShortView = outBuf.asShortBuffer()

    val crossfadeFrames: Int = ((sampleRate * 12) / 1000).coerceAtLeast(128)
    private var lastBypassState: Boolean = initialBypassState
    private var bypassFadeRemaining: Int = 0
    private var bypassFadeTarget: Boolean = initialBypassState
    private var fadeInRemaining: Int = crossfadeFrames
    private var telemetryCounter: Int = 0
    private var earSafetyAccumFrames: Int = 0
    private val earSafetySliceFrames: Int = (sampleRate / 3).coerceAtLeast(4096)
    private val sampleRateHz: Double = sampleRate.toDouble().coerceAtLeast(8000.0)

    var lastProcessedWet: Boolean = false
        private set

    fun requestFadeIn() {
        fadeInRemaining = crossfadeFrames
    }

    /** Fast decimated silence scan (checks every 8th stereo frame). */
    fun scanInputPeakAbs(framesRead: Int): Float {
        var maxInAbs = 0f
        val samples = framesRead * 2
        if (encoding == AudioEncoding.PcmShort) {
            var i = 0
            while (i < samples) {
                val sL = abs(inShortView.get(i).toInt()) / 32768f
                val sR = abs(inShortView.get(i + 1).toInt()) / 32768f
                val m = max(sL, sR)
                if (m > maxInAbs) maxInAbs = m
                i += 16
            }
        } else {
            var i = 0
            while (i < samples) {
                val sL = abs(inFloatView.get(i))
                val sR = abs(inFloatView.get(i + 1))
                val m = max(sL, sR)
                if (m > maxInAbs) maxInAbs = m
                i += 16
            }
        }
        return maxInAbs
    }

    /**
     * Runs native DSP on [inBuf] -> [outBuf] and applies click-free 12 ms linear crossfades
     * on bypass toggles or smooth fade-ins on wake/preset reload. Returns the buffer to write.
     */
    fun processChunk(
        framesRead: Int,
        curBypass: Boolean,
        triggerFadeIn: Boolean,
        engine: JamesDspLocalEngine,
    ): ByteBuffer {
        if (curBypass != lastBypassState) {
            bypassFadeTarget = curBypass
            bypassFadeRemaining = crossfadeFrames
            lastBypassState = curBypass
        }
        if (triggerFadeIn && !curBypass) {
            fadeInRemaining = crossfadeFrames
        }

        val needWet = !curBypass || bypassFadeRemaining > 0
        val measureLoad = AudioStabilityMonitor.isRunning
        val dspStartNanos = if (measureLoad) System.nanoTime() else 0L
        val processed = if (needWet) {
            if (encoding == AudioEncoding.PcmShort) {
                engine.processInt16Direct(inBuf, outBuf, framesRead, forceProcess = true)
            } else {
                engine.processFloatDirect(inBuf, outBuf, framesRead, forceProcess = true)
            }
        } else {
            false
        }
        if (measureLoad) {
            if (processed) {
                val dspNanos = System.nanoTime() - dspStartNanos
                val blockBudgetNanos = ((framesRead.toDouble() / sampleRateHz) * 1_000_000_000.0).toLong()
                AudioStabilityMonitor.recordActiveBlock(dspNanos, blockBudgetNanos)
            } else {
                AudioStabilityMonitor.recordSilentBlock()
            }
        }
        lastProcessedWet = processed

        if (processed && bypassFadeRemaining > 0) {
            applyBypassCrossfade(framesRead)
        } else if (processed && fadeInRemaining > 0) {
            applyFadeIn(framesRead)
        }

        return if (processed) outBuf else inBuf
    }

    private fun applyBypassCrossfade(framesRead: Int) {
        val nFade = minOf(framesRead, bypassFadeRemaining)
        val startDone = crossfadeFrames - bypassFadeRemaining
        val invLen = 1f / crossfadeFrames.toFloat()
        val samples = framesRead * 2
        if (encoding == AudioEncoding.PcmShort) {
            for (f in 0 until nFade) {
                val t = ((startDone + f + 1) * invLen).coerceIn(0f, 1f)
                val wetGain = if (bypassFadeTarget) 1f - t else t
                val dryGain = 1f - wetGain
                val idx = f * 2
                val l = (inShortView.get(idx) * dryGain + outShortView.get(idx) * wetGain).toInt().coerceIn(-32768, 32767)
                val r = (inShortView.get(idx + 1) * dryGain + outShortView.get(idx + 1) * wetGain).toInt().coerceIn(-32768, 32767)
                outShortView.put(idx, l.toShort())
                outShortView.put(idx + 1, r.toShort())
            }
            if (bypassFadeTarget && nFade < framesRead) {
                for (idx in (nFade * 2) until samples) {
                    outShortView.put(idx, inShortView.get(idx))
                }
            }
        } else {
            for (f in 0 until nFade) {
                val t = ((startDone + f + 1) * invLen).coerceIn(0f, 1f)
                val wetGain = if (bypassFadeTarget) 1f - t else t
                val dryGain = 1f - wetGain
                val idx = f * 2
                outFloatView.put(idx, inFloatView.get(idx) * dryGain + outFloatView.get(idx) * wetGain)
                outFloatView.put(idx + 1, inFloatView.get(idx + 1) * dryGain + outFloatView.get(idx + 1) * wetGain)
            }
            if (bypassFadeTarget && nFade < framesRead) {
                for (idx in (nFade * 2) until samples) {
                    outFloatView.put(idx, inFloatView.get(idx))
                }
            }
        }
        bypassFadeRemaining -= nFade
    }

    private fun applyFadeIn(framesRead: Int) {
        val nFade = minOf(framesRead, fadeInRemaining)
        val startDone = crossfadeFrames - fadeInRemaining
        val invLen = 1f / crossfadeFrames.toFloat()
        if (encoding == AudioEncoding.PcmShort) {
            for (f in 0 until nFade) {
                val g = ((startDone + f + 1) * invLen).coerceIn(0f, 1f)
                val idx = f * 2
                outShortView.put(idx, (outShortView.get(idx) * g).toInt().toShort())
                outShortView.put(idx + 1, (outShortView.get(idx + 1) * g).toInt().toShort())
            }
        } else {
            for (f in 0 until nFade) {
                val g = ((startDone + f + 1) * invLen).coerceIn(0f, 1f)
                val idx = f * 2
                outFloatView.put(idx, outFloatView.get(idx) * g)
                outFloatView.put(idx + 1, outFloatView.get(idx + 1) * g)
            }
        }
        fadeInRemaining -= nFade
    }

    /** Updates live L/R peak, clip, limiter GR, and underrun counters at half buffer rate when watched. */
    fun updateTelemetryIfWatched(
        framesRead: Int,
        needTelemetry: Boolean,
        track: AudioTrack,
        initialUnderruns: Int,
        engine: JamesDspLocalEngine,
    ) {
        if (!needTelemetry || (++telemetryCounter and 1) != 0) return

        var peakL = 0f
        var peakR = 0f
        val samples = framesRead * 2
        if (encoding == AudioEncoding.PcmShort) {
            val view = if (lastProcessedWet) outShortView else inShortView
            var i = 0
            while (i < samples) {
                val l = abs(view.get(i).toInt()) / 32768f
                val r = abs(view.get(i + 1).toInt()) / 32768f
                if (l > peakL) peakL = l
                if (r > peakR) peakR = r
                i += 16
            }
        } else {
            val view = if (lastProcessedWet) outFloatView else inFloatView
            var i = 0
            while (i < samples) {
                val l = abs(view.get(i))
                val r = abs(view.get(i + 1))
                if (l > peakL) peakL = l
                if (r > peakR) peakR = r
                i += 16
            }
        }
        val limGr = if (lastProcessedWet) engine.getLimiterGainReductionDb() else 0f
        RootlessAudioProcessorService.livePeakLeftDb = if (peakL > 1e-5f) (20f * log10(peakL)) else -96f
        RootlessAudioProcessorService.livePeakRightDb = if (peakR > 1e-5f) (20f * log10(peakR)) else -96f
        RootlessAudioProcessorService.liveLimiterGrDb = limGr
        RootlessAudioProcessorService.liveClipping = peakL >= 0.995f || peakR >= 0.995f || limGr <= -2.5f
        val curUnderruns = try { track.underrunCount - initialUnderruns } catch (_: Exception) { 0 }
        RootlessAudioProcessorService.liveUnderruns = if (curUnderruns > 0) curUnderruns else 0
    }

    /** Integrates WHO/ITU-T H.870 sound dose & updates live Ear Safety HUD metrics (~3 Hz). */
    fun updateEarSafetyIfActive(
        context: Context,
        framesRead: Int,
        engine: JamesDspLocalEngine,
        config: EarSafetyManager.Config,
        speakerActive: Boolean,
    ) {
        if (!config.enabled) {
            if (RootlessAudioProcessorService.liveEarSafetyActive) {
                RootlessAudioProcessorService.liveEarSafetyActive = false
                RootlessAudioProcessorService.liveEarSafetyDba = 0f
                RootlessAudioProcessorService.liveEarSafetyReductionDb = 0f
            }
            earSafetyAccumFrames = 0
            return
        }
        val pausedForSpeaker = config.skipSpeaker && speakerActive
        if (!lastProcessedWet || pausedForSpeaker) {
            RootlessAudioProcessorService.liveEarSafetyActive = true
            RootlessAudioProcessorService.liveEarSafetyDba = 0f
            RootlessAudioProcessorService.liveEarSafetyReductionDb = 0f
            RootlessAudioProcessorService.liveEarSafetySpeakerPaused = pausedForSpeaker
            earSafetyAccumFrames = 0
            return
        }

        earSafetyAccumFrames += framesRead
        if (earSafetyAccumFrames < earSafetySliceFrames) return

        val dtSec = earSafetyAccumFrames.toDouble() / sampleRateHz
        earSafetyAccumFrames = 0

        val estDba = engine.getEarSafetyEstimatedDba()
        val redDb = engine.getEarSafetyReductionDb()
        val snap = EarSafetyManager.recordActiveSlice(context, dtSec, estDba, config)

        RootlessAudioProcessorService.liveEarSafetyActive = true
        RootlessAudioProcessorService.liveEarSafetySpeakerPaused = false
        RootlessAudioProcessorService.liveEarSafetyDba = estDba
        RootlessAudioProcessorService.liveEarSafetyReductionDb = redDb
        RootlessAudioProcessorService.liveEarSafetyTodayDosePct = snap.todayDosePercent
        RootlessAudioProcessorService.liveEarSafetyWeeklyDosePct = snap.weeklyDosePercent
    }
}
