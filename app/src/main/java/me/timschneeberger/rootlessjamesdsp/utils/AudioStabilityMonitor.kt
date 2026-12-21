package me.timschneeberger.rootlessjamesdsp.utils

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.MainActivity
import me.timschneeberger.rootlessjamesdsp.service.RootlessAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityAdvisor.OutputRouteType
import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityAdvisor.StabilitySampleReport
import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityAdvisor.StabilityVerdict
import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityAdvisor.UsageScenario
import me.timschneeberger.rootlessjamesdsp.utils.notifications.Notifications

/**
 * Real-time-safe live stability sampler for TarnDSP.
 *
 * Audio-thread contract:
 *  - Guarded by `@Volatile var isRunning` so idle overhead is a single volatile read.
 *  - Zero heap allocations and zero locks inside `recordActiveBlock`, `recordSilentBlock`,
 *    and `recordUnderruns`.
 *  - Output route detection, percentile sorting, advisor evaluation, and notification
 *    delivery all run on the main thread.
 */
object AudioStabilityMonitor {

    const val TEST_DURATION_SEC = 30
    private const val TICK_INTERVAL_MS = 1000L

    enum class State {
        IDLE,
        RUNNING,
        FINISHED,
    }

    interface Listener {
        fun onStabilityUpdate(
            state: State,
            remainingSec: Int,
            activeBlocks: Int,
            report: StabilitySampleReport?,
            verdict: StabilityVerdict?,
        )
    }

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var lastReport: StabilitySampleReport? = null
        private set

    @Volatile
    var lastVerdict: StabilityVerdict? = null
        private set

    @Volatile
    var hasUnseenVerdict: Boolean = false
        private set

    @Volatile
    var remainingSec: Int = TEST_DURATION_SEC
        private set

    @Volatile
    var currentScenario: UsageScenario = UsageScenario.EVERYDAY_SCROLLING
        private set

    // Pre-allocated fixed-bin histogram (audio thread writes primitives only; zero allocations).
    private val loadHistogram = AudioStabilityAdvisor.LoadHistogram()

    @Volatile private var activeBlocks: Int = 0
    @Volatile private var silentBlocks: Int = 0

    @Volatile private var awaitingUnderrunBaseline: Boolean = true
    @Volatile private var lastTrackUnderruns: Int = 0
    @Volatile private var accumulatedUnderruns: Int = 0

    // Main-thread session metadata
    private val mainHandler = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var listener: Listener? = null
    private var startElapsedMs: Long = 0L
    private var sessionBufferSamples: Int = 2048
    private var sessionSampleRate: Int = 48000
    private var sessionConvolverActive: Boolean = false
    private var sessionRoute: OutputRouteType = OutputRouteType.OTHER

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return

            val ctx = appContext
            if (ctx != null) {
                refreshMainThreadMetadata(ctx)
            }

            val elapsedMs = (SystemClock.elapsedRealtime() - startElapsedMs).coerceAtLeast(0L)
            val leftSec = (((TEST_DURATION_SEC * 1000L) - elapsedMs + 999L) / 1000L).toInt().coerceAtLeast(0)
            remainingSec = leftSec

            if (elapsedMs >= TEST_DURATION_SEC * 1000L) {
                finish(ctx, actualDurationSec = ((elapsedMs + 500L) / 1000L).toInt().coerceAtLeast(1))
                return
            }

            notifyListener(State.RUNNING)
            mainHandler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    /** Called when an AudioTrack is created or recreated so underrun deltas never jump backward. */
    fun onTrackReset() {
        awaitingUnderrunBaseline = true
    }

    /** Zero-allocation audio-thread hook for an active processed DSP block. */
    fun recordActiveBlock(dspNanos: Long, blockBudgetNanos: Long) {
        if (!isRunning || blockBudgetNanos <= 0L) return
        val safeNanos = if (dspNanos > 0L) dspNanos else 0L
        val loadPct = ((safeNanos.toDouble() / blockBudgetNanos.toDouble()) * 100.0).toFloat()
        loadHistogram.record(loadPct)
        activeBlocks += 1
    }

    /** Zero-allocation audio-thread hook for silent or bypassed blocks. */
    fun recordSilentBlock() {
        if (!isRunning) return
        silentBlocks += 1
    }

    /** Zero-allocation audio-thread hook for cumulative `AudioTrack.underrunCount`. */
    fun recordUnderruns(trackUnderrunCount: Int) {
        if (!isRunning || trackUnderrunCount < 0) return
        if (awaitingUnderrunBaseline) {
            lastTrackUnderruns = trackUnderrunCount
            awaitingUnderrunBaseline = false
            return
        }
        val prev = lastTrackUnderruns
        if (trackUnderrunCount >= prev) {
            accumulatedUnderruns += (trackUnderrunCount - prev)
        } else {
            // AudioTrack was replaced mid-run; count any new underruns on the replacement track.
            accumulatedUnderruns += trackUnderrunCount
        }
        lastTrackUnderruns = trackUnderrunCount
    }

    fun getActiveBlocksSnapshot(): Int = activeBlocks

    fun setListener(newListener: Listener?) {
        listener = newListener
        if (newListener != null) {
            if (isRunning) {
                newListener.onStabilityUpdate(State.RUNNING, remainingSec, activeBlocks, lastReport, lastVerdict)
            } else if (lastVerdict != null) {
                newListener.onStabilityUpdate(State.FINISHED, 0, activeBlocks, lastReport, lastVerdict)
            }
        }
    }

    fun markVerdictSeen(context: Context?) {
        hasUnseenVerdict = false
        context?.applicationContext?.let {
            try {
                NotificationManagerCompat.from(it).cancel(Notifications.ID_STABILITY_TUNER)
            } catch (_: Exception) {
            }
        }
    }

    fun start(context: Context, scenario: UsageScenario): Boolean {
        if (isRunning) return false
        val appCtx = context.applicationContext
        appContext = appCtx
        currentScenario = scenario
        hasUnseenVerdict = false
        cancelCompletionNotification(appCtx)

        sessionBufferSamples = readCurrentBufferSamples(appCtx)
        sessionSampleRate = readCurrentSampleRate()
        sessionConvolverActive = readConvolverActive(appCtx)
        sessionRoute = resolveCurrentRoute(appCtx)

        loadHistogram.reset()
        activeBlocks = 0
        silentBlocks = 0
        awaitingUnderrunBaseline = true
        lastTrackUnderruns = 0
        accumulatedUnderruns = 0

        startElapsedMs = SystemClock.elapsedRealtime()
        remainingSec = TEST_DURATION_SEC
        // Publish reset state to the audio thread before flipping isRunning = true.
        isRunning = true

        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.postDelayed(tickRunnable, TICK_INTERVAL_MS)
        notifyListener(State.RUNNING)
        return true
    }

    fun cancel() {
        val wasRunning = isRunning
        isRunning = false
        mainHandler.removeCallbacks(tickRunnable)
        remainingSec = TEST_DURATION_SEC
        if (wasRunning) {
            notifyListener(State.IDLE)
        }
    }

    fun mapDeviceTypeToRoute(type: Int): OutputRouteType = when {
        type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                type == AudioDeviceInfo.TYPE_BLE_BROADCAST) -> OutputRouteType.BLUETOOTH_LE

        type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_HEARING_AID -> OutputRouteType.BLUETOOTH

        type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_LINE_ANALOG ||
            type == AudioDeviceInfo.TYPE_LINE_DIGITAL -> OutputRouteType.WIRED_OR_USB

        type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
            type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> OutputRouteType.SPEAKER

        else -> OutputRouteType.OTHER
    }

    fun mapDeviceGroupToRoute(group: RoutingObserver.DeviceGroup): OutputRouteType = when (group) {
        RoutingObserver.DeviceGroup.BLUETOOTH -> OutputRouteType.BLUETOOTH
        RoutingObserver.DeviceGroup.USB,
        RoutingObserver.DeviceGroup.ANALOG -> OutputRouteType.WIRED_OR_USB
        RoutingObserver.DeviceGroup.SPEAKER -> OutputRouteType.SPEAKER
        RoutingObserver.DeviceGroup.HDMI,
        RoutingObserver.DeviceGroup.OTHER -> OutputRouteType.OTHER
    }

    /** Main-thread output route check (allocates device array; never call from audio thread). */
    fun detectOutputRoute(audioManager: AudioManager): OutputRouteType {
        val devices = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        } catch (_: Exception) {
            return OutputRouteType.OTHER
        }

        fun hasAny(vararg types: Int): Boolean =
            devices.any { d -> d.isSink && types.any { it == d.type } }

        val hasBleBroadcast = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            hasAny(AudioDeviceInfo.TYPE_BLE_BROADCAST)

        return when {
            hasBleBroadcast || hasAny(
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
            ) -> OutputRouteType.BLUETOOTH_LE

            hasAny(
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_HEARING_AID,
            ) -> OutputRouteType.BLUETOOTH

            hasAny(
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_ACCESSORY,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_LINE_ANALOG,
                AudioDeviceInfo.TYPE_LINE_DIGITAL,
            ) -> OutputRouteType.WIRED_OR_USB

            hasAny(
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
            ) -> OutputRouteType.SPEAKER

            else -> OutputRouteType.OTHER
        }
    }

    private fun refreshMainThreadMetadata(context: Context) {
        val sr = readCurrentSampleRate()
        if (sr > 0) sessionSampleRate = sr
        val buf = readCurrentBufferSamples(context)
        if (buf > 0) sessionBufferSamples = buf
        sessionConvolverActive = readConvolverActive(context)
        val route = resolveCurrentRoute(context)
        if (route != OutputRouteType.OTHER || sessionRoute == OutputRouteType.OTHER) {
            sessionRoute = route
        }
    }

    private fun resolveCurrentRoute(context: Context): OutputRouteType {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val serviceRoute = RootlessAudioProcessorService.liveOutputRouteType
            if (serviceRoute != OutputRouteType.OTHER) return serviceRoute
        }
        val am = context.getSystemService<AudioManager>() ?: return OutputRouteType.OTHER
        return detectOutputRoute(am)
    }

    private fun readCurrentSampleRate(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val sr = RootlessAudioProcessorService.liveSampleRate
            if (sr > 0) return sr
        }
        return 48000
    }

    private fun readCurrentBufferSamples(context: Context): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val buf = RootlessAudioProcessorService.liveBufferSamples
            if (buf > 0) return buf
        }
        val sp = context.getSharedPreferences(Constants.PREF_APP, Context.MODE_PRIVATE)
        val key = context.getString(R.string.key_audioformat_buffersize)
        return sp.getFloat(key, 2048f).toInt().coerceIn(
            AudioStabilityAdvisor.MIN_BUFFER_SAMPLES,
            AudioStabilityAdvisor.MAX_BUFFER_SAMPLES,
        )
    }

    private fun readConvolverActive(context: Context): Boolean {
        val sp = context.getSharedPreferences(Constants.PREF_CONVOLVER, Context.MODE_PRIVATE)
        return sp.getBoolean(context.getString(R.string.key_convolver_enable), false)
    }

    private fun finish(context: Context?, actualDurationSec: Int) {
        isRunning = false
        mainHandler.removeCallbacks(tickRunnable)
        remainingSec = 0

        val p50 = loadHistogram.percentile(0.50f)
        val p99 = loadHistogram.percentile(0.99f)
        val max = loadHistogram.maxLoadPct

        val report = StabilitySampleReport(
            scenario = currentScenario,
            route = sessionRoute,
            currentBufferSamples = sessionBufferSamples,
            sampleRate = sessionSampleRate,
            durationSec = actualDurationSec.coerceAtLeast(1),
            activeBlocks = activeBlocks,
            silentBlocks = silentBlocks,
            underrunDelta = accumulatedUnderruns.coerceAtLeast(0),
            p50LoadPct = p50,
            p99LoadPct = p99,
            maxLoadPct = max,
            convolverActive = sessionConvolverActive,
        )
        val verdict = AudioStabilityAdvisor.evaluate(report)
        lastReport = report
        lastVerdict = verdict

        val uiListening = listener != null
        hasUnseenVerdict = !uiListening

        if (uiListening) {
            notifyListener(State.FINISHED)
        } else if (context != null) {
            postCompletionNotification(context, report, verdict)
        }
    }

    private fun notifyListener(state: State) {
        val cb = listener ?: return
        val r = lastReport
        val v = lastVerdict
        val blocks = activeBlocks
        val left = remainingSec
        if (Looper.myLooper() == Looper.getMainLooper()) {
            cb.onStabilityUpdate(state, left, blocks, r, v)
        } else {
            mainHandler.post {
                listener?.onStabilityUpdate(state, left, blocks, r, v)
            }
        }
    }

    private fun cancelCompletionNotification(context: Context) {
        try {
            NotificationManagerCompat.from(context).cancel(Notifications.ID_STABILITY_TUNER)
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun postCompletionNotification(
        context: Context,
        report: StabilitySampleReport,
        verdict: StabilityVerdict,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            context,
            Notifications.ID_STABILITY_TUNER,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val summary = AudioStabilityAdvisor.formatSummaryLine(report)
        val body = if (verdict.recommendedBufferSamples != null) {
            "$summary\nSuggested: ${AudioStabilityAdvisor.formatSamples(verdict.recommendedBufferSamples)} samples. Open Audio processing to review."
        } else {
            "$summary\nOpen Audio processing to view your full result."
        }
        val notification = NotificationCompat.Builder(context, Notifications.CHANNEL_STABILITY_TUNER)
            .setSmallIcon(R.drawable.ic_tune_vertical_variant_24dp)
            .setContentTitle(verdict.headline)
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(Notifications.ID_STABILITY_TUNER, notification)
        } catch (_: Exception) {
        }
    }
}
