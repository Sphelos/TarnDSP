package me.timschneeberger.rootlessjamesdsp.service

import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import androidx.annotation.RequiresApi
import androidx.core.content.getSystemService
import androidx.core.math.MathUtils.clamp
import androidx.lifecycle.Observer
import androidx.lifecycle.asLiveData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.flavor.CrashlyticsImpl
import me.timschneeberger.rootlessjamesdsp.interop.JamesDspLocalEngine
import me.timschneeberger.rootlessjamesdsp.interop.ProcessorMessageHandler
import me.timschneeberger.rootlessjamesdsp.model.IEffectSession
import me.timschneeberger.rootlessjamesdsp.model.preference.AudioEncoding
import me.timschneeberger.rootlessjamesdsp.model.room.AppBlocklistDatabase
import me.timschneeberger.rootlessjamesdsp.model.room.AppBlocklistRepository
import me.timschneeberger.rootlessjamesdsp.model.room.BlockedApp
import me.timschneeberger.rootlessjamesdsp.model.rootless.SessionRecordingPolicyEntry
import me.timschneeberger.rootlessjamesdsp.session.rootless.OnRootlessSessionChangeListener
import me.timschneeberger.rootlessjamesdsp.session.rootless.RootlessSessionDatabase
import me.timschneeberger.rootlessjamesdsp.session.rootless.RootlessSessionManager
import me.timschneeberger.rootlessjamesdsp.session.rootless.SessionRecordingPolicyManager
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_PREFERENCES_UPDATED
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_SAMPLE_RATE_UPDATED
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_SERVICE_HARD_REBOOT_CORE
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_SERVICE_RELOAD_LIVEPROG
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_SERVICE_SOFT_REBOOT_CORE
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_SERVICE_TOGGLE_BYPASS
import me.timschneeberger.rootlessjamesdsp.utils.RoutingObserver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.CompatExtensions.getParcelableAs
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.PermissionExtensions.hasRecordPermission
import me.timschneeberger.rootlessjamesdsp.utils.notifications.Notifications
import me.timschneeberger.rootlessjamesdsp.utils.notifications.ServiceNotificationHelper
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import me.timschneeberger.rootlessjamesdsp.utils.sdkAbove
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max


@RequiresApi(Build.VERSION_CODES.Q)
class RootlessAudioProcessorService : BaseAudioProcessorService() {
    // System services
    private lateinit var mediaProjectionManager: MediaProjectionManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var audioManager: AudioManager
    private var powerManager: PowerManager? = null

    // Cheap, screen-aware live notification monitor (0 Hz event-driven by default; 0.5 Hz when live bars enabled + screen ON)
    @Volatile
    private var notifLiveMonitor = true
    @Volatile
    private var notifShowMeters = false
    @Volatile
    private var isScreenInteractive = true
    @Volatile
    private var fadeInRequested = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val liveNotifTick: Runnable = object : Runnable {
        override fun run() {
            if (isServiceDisposing || !isRunning || !notifLiveMonitor || !notifShowMeters || !isScreenInteractive) {
                return
            }
            ServiceNotificationHelper.pushServiceNotification(applicationContext, notificationSessions)
            if (!liveIdleGated) {
                mainHandler.postDelayed(this, LIVE_NOTIF_INTERVAL_MS)
            }
        }
    }
    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            if (isServiceDisposing) return
            // Event-driven wake hint: when system playback starts/stops, nudge session polling immediately
            val hasMedia = configs?.any { cfg ->
                val usage = cfg.audioAttributes.usage
                usage == AudioAttributes.USAGE_MEDIA ||
                    usage == AudioAttributes.USAGE_GAME ||
                    usage == AudioAttributes.USAGE_UNKNOWN
            } == true
            if (hasMedia && isProcessorIdle) {
                sessionManager.pollOnce(false)
            }
        }
    }
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenInteractive = false
                    mainHandler.removeCallbacks(liveNotifTick)
                }
                Intent.ACTION_SCREEN_ON -> {
                    isScreenInteractive = true
                    scheduleLiveNotifIfNeeded(immediate = true)
                }
            }
        }
    }

    // Media projection token
    private var mediaProjection: MediaProjection? = null
    private var mediaProjectionStartIntent: Intent? = null

    // Processing
    @Volatile
    private var recreateRecorderRequested = false
    private var recorderThread: Thread? = null
    @Volatile
    private var activeRecorder: AudioRecord? = null
    @Volatile
    private var activeTrack: AudioTrack? = null
    private lateinit var engine: JamesDspLocalEngine
    private val isRunning: Boolean
        get() = recorderThread != null

    // Session management
    private lateinit var sessionManager: RootlessSessionManager
    private var sessionLossRetryCount = 0
    @Volatile
    private var notificationSessions: Array<IEffectSession> = emptyArray()

    // Idle detection & lock-based wakeup
    @Volatile
    private var isProcessorIdle = false
    @Volatile
    private var suspendOnIdle = false
    private val idleLock = ReentrantLock()
    private val idleCondition = idleLock.newCondition()

    // Exclude restricted apps & auto-bypass flags
    @Volatile
    private var excludeRestrictedSessions = false
    @Volatile
    private var bypassGames = false
    @Volatile
    private var bypassSpeaker = false
    @Volatile
    private var manualBypass = false
    @Volatile
    private var speakerActive = false

    private val routingObserver: RoutingObserver by inject()
    private val routingCallback = object : RoutingObserver.RoutingChangedCallback {
        override fun onRoutingDeviceChanged(device: RoutingObserver.Device?) {
            speakerActive = device?.group == RoutingObserver.DeviceGroup.SPEAKER
            applyEffectiveBypassState()
        }
    }

    // Termination flags
    @Volatile
    private var isProcessorDisposing = false
    @Volatile
    private var isServiceDisposing = false

    // Shared preferences
    private val preferences: Preferences.App by inject()
    private val preferencesVar: Preferences.Var by inject()

    // Room databases
    private val applicationScope = CoroutineScope(SupervisorJob())
    private val blockedAppDatabase by lazy { AppBlocklistDatabase.getDatabase(this, applicationScope) }
    private val blockedAppRepository by lazy { AppBlocklistRepository(blockedAppDatabase.appBlocklistDao()) }
    private val blockedApps by lazy { blockedAppRepository.blocklist.asLiveData() }
    private val blockedAppObserver = Observer<List<BlockedApp>?> {
        Timber.d("blockedAppObserver: Database changed; ignored=${!isRunning}")
        if(isRunning)
            recreateRecorderRequested = true
    }

    override fun onCreate() {
        super.onCreate()

        // Get reference to system services
        audioManager = getSystemService<AudioManager>()!!
        mediaProjectionManager = getSystemService<MediaProjectionManager>()!!
        notificationManager = getSystemService<NotificationManager>()!!
        powerManager = getSystemService<PowerManager>()
        isScreenInteractive = powerManager?.isInteractive ?: true
        registerReceiver(
            screenStateReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
        )

        // Setup session manager
        sessionManager = RootlessSessionManager(this)
        sessionManager.sessionDatabase.setOnSessionLossListener(onSessionLossListener)
        sessionManager.sessionDatabase.setOnAppProblemListener(onAppProblemListener)
        sessionManager.sessionDatabase.registerOnSessionChangeListener(onSessionChangeListener)
        sessionManager.sessionPolicyDatabase.registerOnRestrictedSessionChangeListener(onSessionPolicyChangeListener)

        // Setup core engine
        engine = JamesDspLocalEngine(this, ProcessorMessageHandler())
        engine.syncWithPreferences()

        // Setup general-purpose broadcast receiver
        val filter = IntentFilter()
        filter.addAction(ACTION_PREFERENCES_UPDATED)
        filter.addAction(ACTION_SAMPLE_RATE_UPDATED)
        filter.addAction(ACTION_SERVICE_RELOAD_LIVEPROG)
        filter.addAction(ACTION_SERVICE_HARD_REBOOT_CORE)
        filter.addAction(ACTION_SERVICE_SOFT_REBOOT_CORE)
        filter.addAction(ACTION_SERVICE_TOGGLE_BYPASS)
        registerLocalReceiver(broadcastReceiver, filter)

        // Setup shared preferences
        preferences.registerOnSharedPreferenceChangeListener(preferencesListener)
        loadFromPreferences(getString(R.string.key_powersave_suspend))
        loadFromPreferences(getString(R.string.key_session_exclude_restricted))
        loadFromPreferences(getString(R.string.key_audioformat_bypass_games))
        loadFromPreferences(getString(R.string.key_audioformat_bypass_speaker))
        loadFromPreferences(getString(R.string.key_notif_live_monitor))
        loadFromPreferences(getString(R.string.key_notif_show_meters))
        loadFromPreferences(getString(R.string.key_notif_keep_pinned))

        routingObserver.registerOnRoutingChangeListener(routingCallback)
        audioManager.registerAudioPlaybackCallback(playbackCallback, mainHandler)

        // Setup database observer
        blockedApps.observeForever(blockedAppObserver)

        notificationManager.cancel(Notifications.ID_SERVICE_STARTUP)

        // No need to recreate in this stage
        recreateRecorderRequested = false

        // Launch foreground service
        startForeground(
            Notifications.ID_SERVICE_STATUS,
            ServiceNotificationHelper.createServiceNotification(this, arrayOf()),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )
    }

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {

        Timber.d("onStartCommand")

        // Handle intent action
        when (intent.action) {
            null -> {
                Timber.wtf("onStartCommand: intent.action is null")
            }
            ACTION_START -> {
                Timber.d("Starting service")
            }
            ACTION_STOP -> {
                Timber.d("Stopping service")
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_BYPASS -> {
                toggleManualBypass()
                return START_NOT_STICKY
            }
        }

        if (isRunning) {
            return START_NOT_STICKY
        }

        // Cancel outdated notifications
        notificationManager.cancel(Notifications.ID_SERVICE_SESSION_LOSS)
        notificationManager.cancel(Notifications.ID_SERVICE_APPCOMPAT)

        // Setup media projection
        mediaProjectionStartIntent = intent.extras?.getParcelableAs(EXTRA_MEDIA_PROJECTION_DATA)

        mediaProjection = try {
            mediaProjectionManager.getMediaProjection(
                Activity.RESULT_OK,
                mediaProjectionStartIntent!!
            )
        }
        catch (ex: Exception) {
            Timber.e("Failed to acquire media projection")
            sendLocalBroadcast(Intent(Constants.ACTION_DISCARD_AUTHORIZATION))
            Timber.e(ex)
            null
        }

        mediaProjection?.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

        if (mediaProjection != null) {
            startRecording()
            sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STARTED))
        } else {
            Timber.w("Failed to capture audio")
            stopSelf()
        }

        // Single-use MediaProjection tokens cannot be redelivered after process kill on Android 14+
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isServiceDisposing = true
        liveBypassed = false
        mainHandler.removeCallbacks(liveNotifTick)
        try { unregisterReceiver(screenStateReceiver) } catch (_: Exception) {}
        ServiceNotificationHelper.resetCache()

        // Stop recording and release engine
        stopRecording()
        engine.close()

        // Stop foreground service
        stopForeground(STOP_FOREGROUND_REMOVE)

        // Notify app about service termination
        sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STOPPED))

        // Unregister database observer & routing observer
        try { audioManager.unregisterAudioPlaybackCallback(playbackCallback) } catch (_: Exception) {}
        routingObserver.unregisterOnRoutingChangeListener(routingCallback)
        blockedApps.removeObserver(blockedAppObserver)

        // Unregister receivers and release resources
        unregisterLocalReceiver(broadcastReceiver)
        mediaProjection?.unregisterCallback(projectionCallback)
        mediaProjection = null

        sessionManager.sessionPolicyDatabase.unregisterOnRestrictedSessionChangeListener(onSessionPolicyChangeListener)
        sessionManager.sessionDatabase.unregisterOnSessionChangeListener(onSessionChangeListener)
        sessionManager.destroy()

        preferences.unregisterOnSharedPreferenceChangeListener(preferencesListener)
        notificationManager.cancel(Notifications.ID_SERVICE_STATUS)

        stopSelf()
        super.onDestroy()
    }

    // Preferences listener
    private val preferencesListener = SharedPreferences.OnSharedPreferenceChangeListener {
            _, key ->
        loadFromPreferences(key)
    }

    // Projection termination callback
    private val projectionCallback = object: MediaProjection.Callback() {
        override fun onStop() {
            if(isServiceDisposing) {
                // Planned shutdown
                return
            }

            Timber.w("Capture permission revoked. Stopping service.")

            sendLocalBroadcast(Intent(Constants.ACTION_DISCARD_AUTHORIZATION))

            if(!preferencesVar.get<Boolean>(R.string.key_is_activity_active)) {
                this@RootlessAudioProcessorService.toast(getString(R.string.capture_permission_revoked_toast))
            }

            notificationManager.cancel(Notifications.ID_SERVICE_STATUS)
            stopSelf()
        }
    }

    // General purpose broadcast receiver
    private val broadcastReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_SAMPLE_RATE_UPDATED -> {
                    fadeInRequested = true
                    engine.syncWithPreferences(arrayOf(Constants.PREF_CONVOLVER))
                }
                ACTION_PREFERENCES_UPDATED -> {
                    fadeInRequested = true
                    engine.syncWithPreferences()
                }
                ACTION_SERVICE_RELOAD_LIVEPROG -> {
                    fadeInRequested = true
                    engine.syncWithPreferences(arrayOf(Constants.PREF_LIVEPROG))
                }
                ACTION_SERVICE_HARD_REBOOT_CORE -> restartRecording()
                ACTION_SERVICE_SOFT_REBOOT_CORE -> requestAudioRecordRecreation()
                ACTION_SERVICE_TOGGLE_BYPASS -> toggleManualBypass()
            }
        }
    }

    private fun toggleManualBypass() {
        manualBypass = !manualBypass
        applyEffectiveBypassState()
    }

    private fun applyEffectiveBypassState() {
        val effectiveBypass = manualBypass || (bypassSpeaker && speakerActive)
        liveBypassed = effectiveBypass
        if (::engine.isInitialized) {
            engine.enabled = !effectiveBypass
        }
        ServiceNotificationHelper.pushServiceNotification(
            applicationContext,
            notificationSessions
        )
    }

    // Session loss listener
    private val onSessionLossListener = object: RootlessSessionDatabase.OnSessionLossListener {
        override fun onSessionLost(sid: Int) {
            // Push notification if enabled
            if(!preferences.get<Boolean>(R.string.key_session_loss_ignore)) {
                // Check if retry count exceeded
                if(sessionLossRetryCount < SESSION_LOSS_MAX_RETRIES) {
                    // Retry
                    sessionLossRetryCount++
                    Timber.d("Session lost. Retry count: $sessionLossRetryCount/$SESSION_LOSS_MAX_RETRIES")
                    sessionManager.pollOnce(false)
                    restartRecording()
                    return
                }
                else {
                    sessionLossRetryCount = 0
                    Timber.d("Giving up on saving session. User interaction required.")
                }

                // Request users attention
                notificationManager.cancel(Notifications.ID_SERVICE_STATUS)
                ServiceNotificationHelper.pushSessionLossNotification(this@RootlessAudioProcessorService, mediaProjectionStartIntent)
                this@RootlessAudioProcessorService.toast(getString(R.string.session_control_loss_toast), false)
                Timber.w("Terminating service due to session loss")
                stopSelf()
            }
        }
    }

    // Session change listener
    private val onSessionChangeListener = object : OnRootlessSessionChangeListener {
        override fun onSessionChanged(sessionList: HashMap<Int, IEffectSession>) {
            isProcessorIdle = sessionList.size == 0
            signalAudioThread()
            Timber.d("onSessionChanged: isProcessorIdle=$isProcessorIdle")

            notificationSessions = sessionList.values.toTypedArray()

            ServiceNotificationHelper.pushServiceNotification(
                this@RootlessAudioProcessorService,
                notificationSessions
            )
        }
    }

    // App problem listener
    private val onAppProblemListener = object : RootlessSessionDatabase.OnAppProblemListener {
        override fun onAppProblemDetected(uid: Int) {
            // Push notification if enabled
            if(!preferences.get<Boolean>(R.string.key_session_app_problem_ignore)) {
                // Request users attention
                notificationManager.cancel(Notifications.ID_SERVICE_STATUS)

                // Determine if we should redirect instantly, or push a non-intrusive notification
                if(preferencesVar.get<Boolean>(R.string.key_is_activity_active) ||
                    preferencesVar.get<Boolean>(R.string.key_is_app_compat_activity_active)) {
                    startActivity(
                        ServiceNotificationHelper.createAppTroubleshootIntent(
                            this@RootlessAudioProcessorService,
                            mediaProjectionStartIntent,
                            uid,
                            directLaunch = true
                        )
                    )
                    notificationManager.cancel(Notifications.ID_SERVICE_APPCOMPAT)
                }
                else
                    ServiceNotificationHelper.pushAppIssueNotification(this@RootlessAudioProcessorService, mediaProjectionStartIntent, uid)

                this@RootlessAudioProcessorService.toast(getString(R.string.session_app_compat_toast), false)
                Timber.w("Terminating service due to app incompatibility; redirect user to troubleshooting options")
                stopSelf()
            }
        }
    }

    // Session policy change listener
    private val onSessionPolicyChangeListener = object : SessionRecordingPolicyManager.OnSessionRecordingPolicyChangeListener {
        override fun onSessionRecordingPolicyChanged(sessionList: HashMap<String, SessionRecordingPolicyEntry>, isMinorUpdate: Boolean) {
            if(!this@RootlessAudioProcessorService.excludeRestrictedSessions) {
                Timber.d("onRestrictedSessionChanged: blocked; excludeRestrictedSessions disabled")
                return
            }

            if(!isMinorUpdate) {
                Timber.d("onRestrictedSessionChanged: major update detected; requesting soft-reboot")
                requestAudioRecordRecreation()
            }
            else {
                Timber.d("onRestrictedSessionChanged: minor update detected")
            }
        }
    }

    private fun loadFromPreferences(key: String?){
        when (key) {
            getString(R.string.key_powersave_suspend) -> {
                suspendOnIdle = preferences.get<Boolean>(R.string.key_powersave_suspend)
                signalAudioThread()
                Timber.d("Suspend on idle set to $suspendOnIdle")
            }
            getString(R.string.key_session_exclude_restricted) -> {
                excludeRestrictedSessions = preferences.get<Boolean>(R.string.key_session_exclude_restricted)
                Timber.d("Exclude restricted set to $excludeRestrictedSessions")

                requestAudioRecordRecreation()
            }
            getString(R.string.key_audioformat_bypass_games) -> {
                bypassGames = preferences.get<Boolean>(R.string.key_audioformat_bypass_games)
                Timber.d("Bypass games set to $bypassGames")
                if (isRunning) requestAudioRecordRecreation()
            }
            getString(R.string.key_audioformat_bypass_speaker) -> {
                bypassSpeaker = preferences.get<Boolean>(R.string.key_audioformat_bypass_speaker)
                Timber.d("Bypass speaker set to $bypassSpeaker")
                applyEffectiveBypassState()
            }
            getString(R.string.key_notif_live_monitor) -> {
                notifLiveMonitor = preferences.get<Boolean>(R.string.key_notif_live_monitor)
                scheduleLiveNotifIfNeeded(immediate = true, force = true)
            }
            getString(R.string.key_notif_show_meters) -> {
                notifShowMeters = preferences.get<Boolean>(R.string.key_notif_show_meters)
                scheduleLiveNotifIfNeeded(immediate = true, force = true)
            }
            getString(R.string.key_notif_keep_pinned) -> {
                if (!isServiceDisposing) {
                    ServiceNotificationHelper.pushServiceNotification(applicationContext, notificationSessions, force = true)
                }
            }
        }
    }

    private fun scheduleLiveNotifIfNeeded(immediate: Boolean = false, force: Boolean = false) {
        mainHandler.removeCallbacks(liveNotifTick)
        if (isServiceDisposing) return
        if (force) {
            ServiceNotificationHelper.pushServiceNotification(applicationContext, notificationSessions, force = true)
        }
        if (notifLiveMonitor && notifShowMeters && isScreenInteractive && isRunning && !liveIdleGated) {
            if (immediate) {
                mainHandler.post(liveNotifTick)
            } else {
                mainHandler.postDelayed(liveNotifTick, LIVE_NOTIF_INTERVAL_MS)
            }
        } else if (notifLiveMonitor && isScreenInteractive && isRunning) {
            // Event-driven 0 Hz update when meters are disabled (zero SystemUI polling overhead)
            ServiceNotificationHelper.pushServiceNotification(applicationContext, notificationSessions)
        }
    }

    private fun signalAudioThread() {
        idleLock.withLock {
            idleCondition.signalAll()
        }
    }

    // Request recreation of the AudioRecord object to update AudioPlaybackRecordingConfiguration
    fun requestAudioRecordRecreation() {
        if(isProcessorDisposing || isServiceDisposing) {
            Timber.e("recreateAudioRecorder: service or processor already disposing")
            return
        }

        recreateRecorderRequested = true
        signalAudioThread()
    }

    // Start recording thread
    @SuppressLint("BinaryOperationInTimber")
    private fun startRecording() {
        // Sanity check
        if (!hasRecordPermission()) {
            Timber.e("Record audio permission missing. Can't record")
            stopSelf()
            return
        }

        // Load preferences
        val encoding = AudioEncoding.fromInt(
            preferences.get<String>(R.string.key_audioformat_encoding).toIntOrNull() ?: 1
        )
        val bufferSize = preferences.get<Float>(R.string.key_audioformat_buffersize).toInt()
        val bufferSizeBytes = when (encoding) {
            AudioEncoding.PcmFloat -> bufferSize * Float.SIZE_BYTES
            else -> bufferSize * Short.SIZE_BYTES
        }
        val encodingFormat = when (encoding) {
            AudioEncoding.PcmShort -> AudioFormat.ENCODING_PCM_16BIT
            else -> AudioFormat.ENCODING_PCM_FLOAT
        }
        val sampleRate = clamp(determineSamplingRate(), 44100, 48000)

        Timber.i("Sample rate: $sampleRate; Encoding: ${encoding.name}; " +
                "Buffer size: $bufferSize; Buffer size (bytes): $bufferSizeBytes ; " +
                "HAL buffer size (bytes): ${determineBufferSize()}")

        // Create recorder and track
        var recorder: AudioRecord
        val track: AudioTrack
        try {
            recorder = buildAudioRecord(encodingFormat, sampleRate, bufferSizeBytes)
            track = buildAudioTrack(encodingFormat, sampleRate, bufferSizeBytes)
            activeRecorder = recorder
            activeTrack = track
        }
        catch(ex: Exception) {
            Timber.e("Failed to create initial audio record/track")
            Timber.e(ex)
            stopSelf()
            return
        }

        if(engine.sampleRate.toInt() != sampleRate) {
            Timber.d("Sampling rate changed to ${sampleRate}Hz")
            engine.sampleRate = sampleRate.toFloat()
        }

        val frameSizeBytes = if (encoding == AudioEncoding.PcmShort) 4 else 8
        val chunkFrames = (bufferSizeBytes / frameSizeBytes).coerceAtLeast(64)
        liveSampleRate = sampleRate
        liveLatencyMs = (chunkFrames * 1000f) / sampleRate.toFloat()
        liveUnderruns = 0
        val initialUnderruns = try { track.underrunCount } catch (_: Exception) { 0 }

        recorderThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                // Rebuilding the processing pipeline must not overwrite the current
                // session-aware notification with a false "idle" state.
                ServiceNotificationHelper.pushServiceNotification(
                    applicationContext,
                    notificationSessions,
                )

                val inBuf = ByteBuffer.allocateDirect(bufferSizeBytes).order(ByteOrder.nativeOrder())
                val outBuf = ByteBuffer.allocateDirect(bufferSizeBytes).order(ByteOrder.nativeOrder())
                val inFloatView = inBuf.asFloatBuffer()
                val outFloatView = outBuf.asFloatBuffer()
                val inShortView = inBuf.asShortBuffer()
                val outShortView = outBuf.asShortBuffer()

                val silenceGateFramesThreshold = (sampleRate * 3) / 2 // 1.5s continuous silence
                val crossfadeFrames = ((sampleRate * 12) / 1000).coerceAtLeast(128) // 12 ms click-free ramp
                var silentFramesAccum = 0
                var silenceGated = false
                var consecutiveErrors = 0
                var telemetryCounter = 0
                var lastBypassState = liveBypassed
                var bypassFadeRemaining = 0
                var bypassFadeTarget = liveBypassed
                var fadeInRemaining = crossfadeFrames

                while (!isProcessorDisposing) {
                    if(recreateRecorderRequested) {
                        recreateRecorderRequested = false
                        Timber.d("Recreating recorder without stopping thread...")

                        // Suspend track, release recorder
                        try { recorder.stop() } catch (_: Exception) {}
                        try { track.pause(); track.flush(); track.stop() } catch (_: Exception) {}
                        recorder.release()
                        activeRecorder = null

                        if (mediaProjection == null) {
                            Timber.e("Media projection handle is null, stopping service")
                            stopSelf()
                            return@Thread
                        }

                        // Recreate recorder with new AudioPlaybackRecordingConfiguration
                        recorder = buildAudioRecord(encodingFormat, sampleRate, bufferSizeBytes)
                        activeRecorder = recorder
                        silentFramesAccum = 0
                        silenceGated = false
                        liveIdleGated = false
                        Timber.d("Recorder recreated")
                    }

                    // Suspend core while idle (event-driven Condition wait, zero polling wakeups)
                    if(isProcessorIdle && suspendOnIdle)
                    {
                        if(recorder.state == AudioRecord.STATE_INITIALIZED &&
                            recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                            recorder.stop()
                        if(track.state == AudioTrack.STATE_INITIALIZED &&
                            track.playState != AudioTrack.PLAYSTATE_STOPPED) {
                            track.pause()
                            track.flush()
                            track.stop()
                        }
                        silentFramesAccum = 0
                        silenceGated = false
                        val wasActive = !liveIdleGated
                        liveIdleGated = true
                        livePeakLeftDb = -96f
                        livePeakRightDb = -96f
                        liveClipping = false
                        if (wasActive && notifLiveMonitor && isScreenInteractive) {
                            mainHandler.post {
                                ServiceNotificationHelper.pushServiceNotification(applicationContext, notificationSessions)
                            }
                        }

                        try {
                            idleLock.withLock {
                                while (isProcessorIdle && suspendOnIdle && !isProcessorDisposing && !recreateRecorderRequested) {
                                    idleCondition.await()
                                }
                            }
                        }
                        catch(_: InterruptedException) {
                            break
                        }
                        continue
                    }

                    // Resume recorder if suspended
                    if(recorder.recordingState == AudioRecord.RECORDSTATE_STOPPED) {
                        recorder.startRecording()
                    }

                    // Zero-copy read into direct ByteBuffer
                    inBuf.clear()
                    val bytesRead = recorder.read(inBuf, bufferSizeBytes, AudioRecord.READ_BLOCKING)
                    if (bytesRead <= 0) {
                        consecutiveErrors++
                        Timber.w("AudioRecord.read returned $bytesRead (err #$consecutiveErrors)")
                        if (bytesRead == AudioRecord.ERROR_DEAD_OBJECT || consecutiveErrors >= 20) {
                            if (!isProcessorDisposing) {
                                recreateRecorderRequested = true
                                consecutiveErrors = 0
                            }
                        } else {
                            try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                        }
                        continue
                    }
                    consecutiveErrors = 0

                    val framesRead = bytesRead / frameSizeBytes
                    if (framesRead <= 0) continue

                    // Fast decimated silence scan (every 8th stereo frame)
                    var maxInAbs = 0f
                    if (encoding == AudioEncoding.PcmShort) {
                        val samples = framesRead * 2
                        var i = 0
                        while (i < samples) {
                            val sL = abs(inShortView.get(i).toInt()) / 32768f
                            val sR = abs(inShortView.get(i + 1).toInt()) / 32768f
                            val m = max(sL, sR)
                            if (m > maxInAbs) maxInAbs = m
                            i += 16
                        }
                    } else {
                        val samples = framesRead * 2
                        var i = 0
                        while (i < samples) {
                            val sL = abs(inFloatView.get(i))
                            val sR = abs(inFloatView.get(i + 1))
                            val m = max(sL, sR)
                            if (m > maxInAbs) maxInAbs = m
                            i += 16
                        }
                    }

                    if (maxInAbs < 1e-6f) {
                        silentFramesAccum += framesRead
                        if (silentFramesAccum >= silenceGateFramesThreshold) {
                            if (!silenceGated) {
                                silenceGated = true
                                liveIdleGated = true
                                livePeakLeftDb = -96f
                                livePeakRightDb = -96f
                                liveClipping = false
                                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                                    track.pause()
                                    track.flush()
                                }
                                if (notifLiveMonitor && isScreenInteractive) {
                                    mainHandler.post {
                                        ServiceNotificationHelper.pushServiceNotification(applicationContext, notificationSessions)
                                    }
                                }
                            }
                            continue
                        }
                    } else {
                        val wasIdle = liveIdleGated
                        silentFramesAccum = 0
                        silenceGated = false
                        liveIdleGated = false
                        if (wasIdle) {
                            fadeInRemaining = crossfadeFrames
                            if (notifLiveMonitor && isScreenInteractive) {
                                scheduleLiveNotifIfNeeded(immediate = true)
                            }
                        }
                    }

                    // Resume track if paused/stopped
                    if(track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        track.play()
                    }

                    // Detect bypass toggles & preset/IR reloads for click-free 12 ms crossfades
                    val curBypass = liveBypassed
                    if (curBypass != lastBypassState) {
                        bypassFadeTarget = curBypass
                        bypassFadeRemaining = crossfadeFrames
                        lastBypassState = curBypass
                    }
                    if (fadeInRequested) {
                        fadeInRequested = false
                        if (!curBypass) {
                            fadeInRemaining = crossfadeFrames
                        }
                    }

                    // Zero-copy native DSP processing (force-process during 12 ms bypass crossfade so we can blend wet <-> dry smoothly)
                    val needWet = !curBypass || bypassFadeRemaining > 0
                    val processed = if (needWet) {
                        if (encoding == AudioEncoding.PcmShort) {
                            engine.processInt16Direct(inBuf, outBuf, framesRead, forceProcess = true)
                        } else {
                            engine.processFloatDirect(inBuf, outBuf, framesRead, forceProcess = true)
                        }
                    } else {
                        false
                    }

                    // Apply click-free 12 ms linear crossfade between dry (inBuf) and wet (outBuf)
                    if (processed && bypassFadeRemaining > 0) {
                        val nFade = minOf(framesRead, bypassFadeRemaining)
                        val startDone = crossfadeFrames - bypassFadeRemaining
                        val invLen = 1f / crossfadeFrames.toFloat()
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
                                for (idx in (nFade * 2) until (framesRead * 2)) {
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
                                for (idx in (nFade * 2) until (framesRead * 2)) {
                                    outFloatView.put(idx, inFloatView.get(idx))
                                }
                            }
                        }
                        bypassFadeRemaining -= nFade
                    } else if (processed && fadeInRemaining > 0) {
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

                    val writeBuf = if (processed) outBuf else inBuf
                    val writeBytes = framesRead * frameSizeBytes

                    // Decimated live peak/clip + real limiter gain-reduction meter, ONLY when HUD or live notification is watching!
                    val needTelemetry = liveHudActive || (notifLiveMonitor && notifShowMeters && isScreenInteractive)
                    if (needTelemetry && (++telemetryCounter and 1) == 0) {
                        var peakL = 0f
                        var peakR = 0f
                        val samples = framesRead * 2
                        if (encoding == AudioEncoding.PcmShort) {
                            val view = if (processed) outShortView else inShortView
                            var i = 0
                            while (i < samples) {
                                val l = abs(view.get(i).toInt()) / 32768f
                                val r = abs(view.get(i + 1).toInt()) / 32768f
                                if (l > peakL) peakL = l
                                if (r > peakR) peakR = r
                                i += 16
                            }
                        } else {
                            val view = if (processed) outFloatView else inFloatView
                            var i = 0
                            while (i < samples) {
                                val l = abs(view.get(i))
                                val r = abs(view.get(i + 1))
                                if (l > peakL) peakL = l
                                if (r > peakR) peakR = r
                                i += 16
                            }
                        }
                        val limGr = if (processed) engine.getLimiterGainReductionDb() else 0f
                        livePeakLeftDb = if (peakL > 1e-5f) (20f * log10(peakL)) else -96f
                        livePeakRightDb = if (peakR > 1e-5f) (20f * log10(peakR)) else -96f
                        liveLimiterGrDb = limGr
                        liveClipping = peakL >= 0.995f || peakR >= 0.995f || limGr <= -2.5f
                        val curUnderruns = try { track.underrunCount - initialUnderruns } catch (_: Exception) { 0 }
                        liveUnderruns = if (curUnderruns > 0) curUnderruns else 0
                    }

                    writeBuf.position(0)
                    writeBuf.limit(writeBytes)
                    val written = track.write(writeBuf, writeBytes, AudioTrack.WRITE_BLOCKING)
                    if (written < 0) {
                        Timber.w("AudioTrack.write returned $written")
                        if (written == AudioTrack.ERROR_DEAD_OBJECT) {
                            break
                        }
                        try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                    }
                }
            } catch (e: IOException) {
                Timber.w(e)
                // ignore
            } catch (e: Exception) {
                Timber.e("Exception in recorderThread raised")
                Timber.e(e)
                stopSelf()
            } finally {
                liveIdleGated = true
                livePeakLeftDb = -96f
                livePeakRightDb = -96f
                liveClipping = false
                activeRecorder = null
                activeTrack = null
                // Clean up recorder and track
                try {
                    if(recorder.state != AudioRecord.STATE_UNINITIALIZED) {
                        recorder.stop()
                    }
                } catch (_: Exception) {}
                try {
                    if(track.state != AudioTrack.STATE_UNINITIALIZED) {
                        track.stop()
                    }
                } catch (_: Exception) {}

                recorder.release()
                track.release()
            }
        }, "JamesDSP-Audio")
        recorderThread!!.start()
    }

    // Terminate recording thread cleanly (unblock native read/write before join)
    fun stopRecording() {
        val thread = recorderThread ?: return
        isProcessorDisposing = true
        signalAudioThread()
        try { activeRecorder?.stop() } catch (_: Exception) {}
        try { activeTrack?.pause(); activeTrack?.flush(); activeTrack?.stop() } catch (_: Exception) {}
        thread.interrupt()
        try {
            thread.join(1000)
        } catch (_: InterruptedException) {}
        recorderThread = null
    }

    // Hard restart recording thread
    fun restartRecording() {
        if(isProcessorDisposing || isServiceDisposing) {
            Timber.e("restartRecording: service or processor already disposing")
            return
        }

        stopRecording()
        isProcessorDisposing = false
        recreateRecorderRequested = false
        startRecording()
    }

    private fun buildAudioTrack(encoding: Int, sampleRate: Int, bufferSizeBytes: Int): AudioTrack {
        val attributesBuilder = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .setFlags(AudioAttributes.FLAG_LOW_LATENCY)

        sdkAbove(Build.VERSION_CODES.Q) {
            attributesBuilder.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
        }

        val format = AudioFormat.Builder()
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .setEncoding(encoding)
            .setSampleRate(sampleRate)
            .build()

        val frameSizeInBytes: Int = if (encoding == AudioFormat.ENCODING_PCM_16BIT) {
            2 /* channels */ * 2 /* bytes */
        } else {
            2 /* channels */ * 4 /* bytes */
        }

        val minTrackBytes = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, encoding)
            .coerceAtLeast(frameSizeInBytes * 128)
        val alignedTarget = if (bufferSizeBytes < frameSizeInBytes) {
            minTrackBytes
        } else {
            (bufferSizeBytes / frameSizeInBytes) * frameSizeInBytes
        }
        val bufferSize = max(alignedTarget, minTrackBytes)

        Timber.d("buildAudioTrack: requested=$bufferSizeBytes, min=$minTrackBytes, using=$bufferSize")

        return AudioTrack.Builder()
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setAudioAttributes(attributesBuilder.build())
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(bufferSize)
            .build()
    }

    @SuppressLint("MissingPermission")
    private fun buildAudioRecord(encoding: Int, sampleRate: Int, bufferSizeBytes: Int): AudioRecord {
        if (!hasRecordPermission()) {
            Timber.e("buildAudioRecord: RECORD_AUDIO not granted")
            throw RuntimeException("RECORD_AUDIO not granted")
        }

        val format = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val configBuilder = AudioPlaybackCaptureConfiguration.Builder(mediaProjection!!)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
        if (!bypassGames) {
            configBuilder.addMatchingUsage(AudioAttributes.USAGE_GAME)
        }

        val excluded = (if(excludeRestrictedSessions)
            sessionManager.sessionPolicyDatabase.getRestrictedUids().toList()
        else {
            sessionManager.pollOnce(false)
            emptyList()
        }).toMutableList()

        blockedApps.value?.map { it.uid }?.let {
            excluded += it
        }
        excluded += Process.myUid()

        excluded.forEach { configBuilder.excludeUid(it) }
        sessionManager.sessionDatabase.setExcludedUids(excluded.toTypedArray())
        sessionManager.pollOnce(false)

        Timber.d("buildAudioRecord: Excluded UIDs: ${excluded.joinToString("; ")}")

        val frameSizeInBytes: Int = if (encoding == AudioFormat.ENCODING_PCM_16BIT) 4 else 8
        val minRecBytes = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_STEREO, encoding)
            .coerceAtLeast(1024)
        val targetRecBytes = (((bufferSizeBytes * 3) / 2) / frameSizeInBytes) * frameSizeInBytes
        val recBufferSize = max(targetRecBytes, minRecBytes)
        Timber.i("buildAudioRecord: target=$targetRecBytes, min=$minRecBytes, using=$recBufferSize")

        return AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(recBufferSize)
            .setAudioPlaybackCaptureConfig(configBuilder.build())
            .build()
    }

    // Determine HAL sampling rate
    private fun determineSamplingRate(): Int {
        val sampleRateStr: String? = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
        val srate = sampleRateStr?.let { str -> Integer.parseInt(str).takeUnless { it == 0 } } ?: 48000
        Timber.i("Real HAL sampling rate is $srate")
        return srate
    }

    // Determine HAL buffer size
    private fun determineBufferSize(): Int {
        val framesPerBuffer: String? = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
        return framesPerBuffer?.let { str -> Integer.parseInt(str).takeUnless { it == 0 } } ?: 256
    }

    companion object {
        const val SESSION_LOSS_MAX_RETRIES = 1
        private const val LIVE_NOTIF_INTERVAL_MS = 2000L

        // Live telemetry for HUD / Quick Tile / Live Notification (lock-free volatile reads)
        @Volatile var liveHudActive: Boolean = false
        @Volatile var livePeakLeftDb: Float = -96f
        @Volatile var livePeakRightDb: Float = -96f
        @Volatile var liveLimiterGrDb: Float = 0f
        @Volatile var liveClipping: Boolean = false
        @Volatile var liveLatencyMs: Float = 0f
        @Volatile var liveSampleRate: Int = 0
        @Volatile var liveIdleGated: Boolean = true
        @Volatile var liveBypassed: Boolean = false
        @Volatile var liveUnderruns: Int = 0

        const val ACTION_START = BuildConfig.APPLICATION_ID + ".rootless.service.START"
        const val ACTION_STOP = BuildConfig.APPLICATION_ID + ".rootless.service.STOP"
        const val ACTION_TOGGLE_BYPASS = BuildConfig.APPLICATION_ID + ".rootless.service.TOGGLE_BYPASS"
        const val EXTRA_MEDIA_PROJECTION_DATA = "mediaProjectionData"
        const val EXTRA_APP_UID = "uid"
        const val EXTRA_APP_COMPAT_INTERNAL_CALL = "appCompatInternalCall"

        fun start(context: Context, data: Intent?) {
            try {
                context.startForegroundService(ServiceNotificationHelper.createStartIntent(context, data))
            }
            catch(ex: Exception) {
                CrashlyticsImpl.recordException(ex)
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, RootlessAudioProcessorService::class.java))
            }
            catch(ex: Exception) {
                CrashlyticsImpl.recordException(ex)
            }
        }
    }
}
