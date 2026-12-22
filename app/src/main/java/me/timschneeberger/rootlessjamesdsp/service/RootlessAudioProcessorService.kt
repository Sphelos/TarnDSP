package me.timschneeberger.rootlessjamesdsp.service

import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import java.io.FileInputStream
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.core.math.MathUtils.clamp
import androidx.lifecycle.Observer
import androidx.lifecycle.asLiveData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.interop.JamesDspLocalEngine
import me.timschneeberger.rootlessjamesdsp.interop.ProcessorMessageHandler
import me.timschneeberger.rootlessjamesdsp.model.IEffectSession
import me.timschneeberger.rootlessjamesdsp.model.preference.AudioEncoding
import me.timschneeberger.rootlessjamesdsp.model.room.AppBlocklistDatabase
import me.timschneeberger.rootlessjamesdsp.model.room.AppBlocklistRepository
import me.timschneeberger.rootlessjamesdsp.model.room.BlockedApp
import me.timschneeberger.rootlessjamesdsp.model.rootless.SessionRecordingPolicyEntry
import me.timschneeberger.rootlessjamesdsp.session.rootless.AudioStreamGuard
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
import me.timschneeberger.rootlessjamesdsp.utils.AudioSampleRateDetector
import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityAdvisor
import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityMonitor
import me.timschneeberger.rootlessjamesdsp.utils.EarSafetyManager
import me.timschneeberger.rootlessjamesdsp.utils.RoutingObserver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.CompatExtensions.getInstalledApplicationsCompat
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
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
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
            val hasMedia = configs?.any { cfg ->
                val usage = cfg.audioAttributes.usage
                usage == AudioAttributes.USAGE_MEDIA ||
                    (!bypassGames && usage == AudioAttributes.USAGE_GAME) ||
                    usage == AudioAttributes.USAGE_UNKNOWN
            } == true
            if (submixModeActive) {
                submixHasActivePlayback = hasMedia
                if (hasMedia && submixSuspended) {
                    submixSuspended = false
                    signalAudioThread()
                }
            } else if (hasMedia) {
                if (isProcessorIdle) {
                    sessionManager?.pollOnce(false)
                }
                audioStreamGuard?.onMediaPlaybackActive("playback_config")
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
                "android.media.VOLUME_CHANGED_ACTION" -> {
                    updateDynamicLoudnessVolume()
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
    @Volatile
    private var recorderThread: Thread? = null
    @Volatile
    private var activeRecorder: AudioRecord? = null
    @Volatile
    private var activeTrack: AudioTrack? = null
    private lateinit var engine: JamesDspLocalEngine
    private val isRunning: Boolean
        get() = recorderThread != null

    // Shizuku AudioPolicy LOOP_BACK (or fallback REMOTE_SUBMIX) capture mode
    @Volatile
    private var submixModeActive = false
    @Volatile
    private var submixPolicyMode = false
    @Volatile
    private var submixSuspended = false
    @Volatile
    private var submixHasActivePlayback = false
    @Volatile
    private var activeSubmixReadFd: ParcelFileDescriptor? = null
    private var submixClient: ShizukuSubmixClient? = null
    private val submixDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            updateSubmixPreferredOutput()
        }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            updateSubmixPreferredOutput()
        }
    }
    private val mediaProjectionRoutingListener = AudioRouting.OnRoutingChangedListener { router ->
        if (isServiceDisposing || isProcessorDisposing || submixModeActive) return@OnRoutingChangedListener
        val track = router as? AudioTrack ?: activeTrack ?: return@OnRoutingChangedListener
        if (track.state == AudioTrack.STATE_UNINITIALIZED) return@OnRoutingChangedListener
        val routed = try { track.routedDevice } catch (_: Exception) { null }
        val underruns = try { track.underrunCount } catch (_: Exception) { -1 }
        val routedRates = try { routed?.sampleRates?.joinToString(",") ?: "" } catch (_: Exception) { "" }
        Timber.i(
            "MediaProjection AudioTrack route changed -> type=${routed?.type ?: -1}, " +
                "name=${routed?.productName ?: "none"}, devRates=[$routedRates], " +
                "trackRate=${track.sampleRate}Hz, bufferFrames=${track.bufferSizeInFrames}, " +
                "underruns=$underruns"
        )
        var bypassUpdated = false
        if (routed != null && routed.type != AudioDeviceInfo.TYPE_REMOTE_SUBMIX) {
            liveOutputRouteType = AudioStabilityMonitor.mapDeviceTypeToRoute(routed.type)
            val nowSpeaker = routed.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            val routedName = if (!nowSpeaker) routed.productName?.toString()?.takeIf { it.isNotBlank() } else null
            liveOutputDeviceName = routedName
            if (!nowSpeaker) {
                syncHeadphoneEarSafetySpl(routedName)
            }
            if (nowSpeaker != speakerActive) {
                speakerBypassOverridden = false
                speakerActive = nowSpeaker
                applyEffectiveBypassState()
                bypassUpdated = true
            }
        }
        if (isRunning && !isServiceDisposing) {
            if (!bypassUpdated) updateDynamicLoudnessVolume()
            sessionManager?.pollOnce(false)
            audioStreamGuard?.scheduleAudit("track_routing_change", delayMs = 650L, resetHealEpoch = true)
        }
    }

    // Session management (only active in MediaProjection mode; not needed in Submix mode)
    private var sessionManager: RootlessSessionManager? = null
    private var audioStreamGuard: AudioStreamGuard? = null
    private var lastGuardSessionKeys: Set<Int> = emptySet()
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

    // Exclude restricted apps, app filter mode & auto-bypass flags
    @Volatile
    private var excludeRestrictedSessions = false
    @Volatile
    private var appFilterWhitelist = false
    @Volatile
    private var bypassGames = false
    @Volatile
    private var bypassSpeaker = false
    @Volatile
    private var manualBypass = false
    @Volatile
    private var speakerBypassOverridden = false
    @Volatile
    private var speakerActive = false
    @Volatile
    private var cachedGameUids: Set<Int> = emptySet()
    @Volatile
    private var cachedGameUidsTimestampMs: Long = 0L
    @Volatile
    private var earSafetyConfig: EarSafetyManager.Config = EarSafetyManager.Config(
        enabled = false, mode = EarSafetyManager.MODE_NUDGE, ceilingDba = 82f,
        spikeGuard = true, maxSplDb = 100f, showHud = true, breakMinutes = 0, skipSpeaker = true,
    )

    private val routingObserver: RoutingObserver by inject()
    private val routingCallback = object : RoutingObserver.RoutingChangedCallback {
        override fun onRoutingDeviceChanged(device: RoutingObserver.Device?) {
            val nowSpeaker = device?.group == RoutingObserver.DeviceGroup.SPEAKER
            if (device != null) {
                liveOutputRouteType = AudioStabilityMonitor.mapDeviceGroupToRoute(device.group)
            }
            if (nowSpeaker != speakerActive) {
                speakerBypassOverridden = false
            }
            speakerActive = nowSpeaker
            val isHeadphone = device != null && device.group != RoutingObserver.DeviceGroup.SPEAKER
            liveOutputDeviceName = if (isHeadphone) device?.name else null
            if (isHeadphone) {
                syncHeadphoneEarSafetySpl(device?.name)
            }
            applyEffectiveBypassState()
            if (!submixModeActive && isRunning && !isServiceDisposing) {
                // Re-poll & re-verify mute effects after Speaker <-> Bluetooth/USB routing switch
                sessionManager?.pollOnce(false)
                audioStreamGuard?.scheduleAudit("routing_change", delayMs = 650L, resetHealEpoch = true)
            }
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
            requestAudioRecordRecreation()
    }

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) liveServiceInstance = this

        // Get reference to system services
        audioManager = getSystemService<AudioManager>()!!
        mediaProjectionManager = getSystemService<MediaProjectionManager>()!!
        notificationManager = getSystemService<NotificationManager>()!!
        powerManager = getSystemService<PowerManager>()
        isScreenInteractive = powerManager?.isInteractive ?: true
        ContextCompat.registerReceiver(
            this,
            screenStateReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction("android.media.VOLUME_CHANGED_ACTION")
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        // Determine whether starting in Shizuku Submix mode (no MediaProjection or AudioEffect muting needed)
        val wantSubmix = preferences.get<Boolean>(R.string.key_shizuku_submix_mode) &&
            ShizukuSubmixClient.isShizukuReady()
        submixModeActive = wantSubmix
        liveSubmixActive = wantSubmix

        if (!wantSubmix) {
            // Setup session manager for MediaProjection mode
            sessionManager = RootlessSessionManager(this).apply {
                sessionDatabase.setOnSessionLossListener(onSessionLossListener)
                sessionDatabase.setOnAppProblemListener(onAppProblemListener)
                sessionDatabase.registerOnSessionChangeListener(onSessionChangeListener)
                sessionPolicyDatabase.registerOnRestrictedSessionChangeListener(onSessionPolicyChangeListener)
            }
            audioStreamGuard = AudioStreamGuard(
                context = applicationContext,
                scope = applicationScope,
                isActiveCheck = { isRunning && !isServiceDisposing && !submixModeActive && !isProcessorIdle },
                isUidCapturedCheck = { uid -> sessionManager?.sessionDatabase?.isUidCurrentlyAllowed(uid) ?: true },
                reattachMuteEffect = { sid, uid, pkg ->
                    sessionManager?.sessionDatabase?.reattachMuteEffect(sid, uid, pkg) ?: false
                },
                onConflictChanged = { conflict ->
                    liveAudioConflict = conflict
                },
            )
        } else {
            liveAudioConflict = null
            audioManager.registerAudioDeviceCallback(submixDeviceCallback, mainHandler)
        }

        // Setup core engine
        engine = JamesDspLocalEngine(this, ProcessorMessageHandler())
        engine.syncWithPreferences()
        refreshEarSafetyConfig(syncEngine = false)
        updateDynamicLoudnessVolume()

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
        loadFromPreferences(getString(R.string.key_app_filter_mode))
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

        // Launch foreground service with matching Android 14+ FGS type
        startForeground(
            Notifications.ID_SERVICE_STATUS,
            ServiceNotificationHelper.createServiceNotification(this, arrayOf()),
            if (wantSubmix) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {

        Timber.d("onStartCommand")

        if (intent == null) {
            Timber.w("onStartCommand: null intent received")
            if (!isRunning) stopSelf()
            return START_NOT_STICKY
        }

        // Handle intent action
        when (intent.action) {
            null -> {
                Timber.wtf("onStartCommand: intent.action is null")
            }
            ACTION_START -> {
                Timber.d("Starting service (MediaProjection)")
            }
            ACTION_START_SUBMIX -> {
                Timber.d("Starting service (Shizuku Submix)")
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

        if (intent.action == ACTION_START_SUBMIX || submixModeActive) {
            submixModeActive = true
            liveSubmixActive = true
            startSubmixRecording()
            sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STARTED))
            return START_NOT_STICKY
        }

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
        if (BuildConfig.DEBUG && liveServiceInstance === this) liveServiceInstance = null
        EarSafetyManager.flushNow(applicationContext)
        liveBypassed = false
        liveSubmixActive = false
        liveBufferSamples = 0
        liveOutputRouteType = AudioStabilityAdvisor.OutputRouteType.OTHER
        AudioStabilityMonitor.cancel()
        liveEarSafetyActive = false
        liveEarSafetyDba = 0f
        liveEarSafetyReductionDb = 0f
        mainHandler.removeCallbacks(liveNotifTick)
        try { unregisterReceiver(screenStateReceiver) } catch (_: Exception) {}
        try { audioManager.unregisterAudioDeviceCallback(submixDeviceCallback) } catch (_: Exception) {}
        ServiceNotificationHelper.resetCache()

        // Stop recording and release engine
        stopRecording()
        submixClient?.unbind()
        submixClient = null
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

        audioStreamGuard?.clear()
        audioStreamGuard = null
        liveAudioConflict = null

        sessionManager?.let { sm ->
            sm.sessionPolicyDatabase.unregisterOnRestrictedSessionChangeListener(onSessionPolicyChangeListener)
            sm.sessionDatabase.unregisterOnSessionChangeListener(onSessionChangeListener)
            sm.destroy()
        }
        sessionManager = null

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
                    refreshEarSafetyConfig(syncEngine = false)
                    engine.syncWithPreferences()
                    updateDynamicLoudnessVolume()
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
        val speakerAutoBypassing = bypassSpeaker && speakerActive && !speakerBypassOverridden
        if (speakerAutoBypassing && !manualBypass) {
            // User tapped Resume while speaker auto-bypass was active -> allow temporary override
            speakerBypassOverridden = true
        } else if (!manualBypass) {
            manualBypass = true
            speakerBypassOverridden = false
        } else {
            manualBypass = false
            if (bypassSpeaker && speakerActive) {
                speakerBypassOverridden = true
            }
        }
        applyEffectiveBypassState()
    }

    private fun applyEffectiveBypassState() {
        val effectiveBypass = manualBypass || (bypassSpeaker && speakerActive && !speakerBypassOverridden)
        liveBypassed = effectiveBypass
        if (::engine.isInitialized) {
            engine.enabled = !effectiveBypass
            updateDynamicLoudnessVolume()
        }
        ServiceNotificationHelper.pushServiceNotification(
            applicationContext,
            notificationSessions
        )
    }

    @Suppress("DEPRECATION")
    private fun resolveInstalledGameUids(forceRefresh: Boolean = false): Set<Int> {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!forceRefresh && cachedGameUidsTimestampMs > 0L && now - cachedGameUidsTimestampMs < 60_000L) {
            return cachedGameUids
        }
        val myUid = Process.myUid()
        val games = LinkedHashSet<Int>()
        try {
            val apps = packageManager.getInstalledApplicationsCompat(0)
            for (info in apps) {
                if (info.uid < 10000 || info.uid == myUid) continue
                val isGameCategory = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    info.category == ApplicationInfo.CATEGORY_GAME
                val isLegacyGame = (info.flags and ApplicationInfo.FLAG_IS_GAME) != 0
                if (isGameCategory || isLegacyGame) {
                    games.add(info.uid)
                }
            }
        } catch (t: Throwable) {
            Timber.w(t, "Failed to resolve installed game UIDs")
        }
        cachedGameUids = games
        cachedGameUidsTimestampMs = now
        Timber.d("Resolved ${games.size} installed game UID(s)")
        return games
    }

    private fun updateDynamicLoudnessVolume() {
        if (!::engine.isInitialized || !::audioManager.isInitialized) return
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, maxVol)
        val deviceType = findBestPhysicalOutputDevice()?.type ?: AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        val rawDb = try {
            audioManager.getStreamVolumeDb(AudioManager.STREAM_MUSIC, curVol, deviceType)
        } catch (_: Exception) {
            Float.NaN
        }
        val isMuted = curVol == 0 || (rawDb.isInfinite() && rawDb < 0f)
        val (loudnessAttenDb, earSafetyAttenDb) = when {
            isMuted -> 0.0 to 90.0
            curVol >= maxVol -> 0.0 to 0.0
            rawDb.isFinite() && rawDb <= 0f -> {
                val atten = (-rawDb).toDouble()
                atten.coerceIn(0.0, 45.0) to atten.coerceIn(0.0, 90.0)
            }
            else -> {
                val ratio = curVol.toDouble() / maxVol.toDouble()
                val est = (1.0 - ratio) * 40.0
                est.coerceIn(0.0, 45.0) to est.coerceIn(0.0, 90.0)
            }
        }
        engine.setDynamicLoudnessVolumeAttenuation(loudnessAttenDb)
        engine.setEarSafetyVolume(-earSafetyAttenDb)
        engine.setEarSafetySpeakerPaused(earSafetyConfig.skipSpeaker && speakerActive)
    }

    private fun syncHeadphoneEarSafetySpl(deviceName: String?) {
        val targetSpl = EarSafetyManager.loadDeviceMaxSpl(applicationContext, deviceName)
            ?: DEFAULT_EAR_SAFETY_MAX_SPL_DB
        if (targetSpl != earSafetyConfig.maxSplDb) {
            getSharedPreferences(Constants.PREF_EAR_SAFETY, Context.MODE_PRIVATE)
                .edit()
                .putFloat(getString(R.string.key_earsafety_max_spl), targetSpl)
                .apply()
            refreshEarSafetyConfig(syncEngine = true)
        }
    }

    private fun refreshEarSafetyConfig(syncEngine: Boolean) {
        val cfg = EarSafetyManager.readConfig(applicationContext)
        earSafetyConfig = cfg
        liveEarSafetyEnabled = cfg.enabled
        liveEarSafetyShowHud = cfg.showHud
        liveEarSafetyCeilingDba = cfg.ceilingDba
        val snap = EarSafetyManager.getSnapshot(applicationContext)
        liveEarSafetyTodayDosePct = snap.todayDosePercent
        liveEarSafetyWeeklyDosePct = snap.weeklyDosePercent
        if (::engine.isInitialized) {
            engine.setEarSafetySpeakerPaused(cfg.skipSpeaker && speakerActive)
            if (syncEngine) {
                engine.syncWithPreferences(arrayOf(Constants.PREF_EAR_SAFETY))
            }
        }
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
                    sessionManager?.pollOnce(false)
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

            // Conservative event-driven audit only when the active session set actually changes
            val currentKeys = sessionList.keys.toSet()
            if (currentKeys != lastGuardSessionKeys) {
                lastGuardSessionKeys = currentKeys
                if (currentKeys.isEmpty()) {
                    audioStreamGuard?.clear()
                } else {
                    audioStreamGuard?.scheduleAudit("sessions_changed", delayMs = 550L, resetHealEpoch = false)
                }
            }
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
            getString(R.string.key_app_filter_mode) -> {
                appFilterWhitelist = preferences.get<String>(R.string.key_app_filter_mode) == "whitelist"
                Timber.d("App filter mode set to ${if (appFilterWhitelist) "whitelist" else "blacklist"}")
                if (isRunning) requestAudioRecordRecreation()
            }
            getString(R.string.key_audioformat_bypass_games) -> {
                bypassGames = preferences.get<Boolean>(R.string.key_audioformat_bypass_games)
                if (bypassGames) resolveInstalledGameUids(forceRefresh = true)
                Timber.d("Bypass games set to $bypassGames")
                if (isRunning) requestAudioRecordRecreation()
            }
            getString(R.string.key_audioformat_bypass_speaker) -> {
                bypassSpeaker = preferences.get<Boolean>(R.string.key_audioformat_bypass_speaker)
                speakerBypassOverridden = false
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
            getString(R.string.key_notif_keep_pinned),
            getString(R.string.key_notif_show_format),
            getString(R.string.key_notif_show_active_app),
            getString(R.string.key_notif_show_bypass_action) -> {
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
            postServiceNotification(force = true)
        }
        if (notifLiveMonitor && notifShowMeters && isScreenInteractive && isRunning && !liveIdleGated) {
            if (immediate) {
                mainHandler.post(liveNotifTick)
            } else {
                mainHandler.postDelayed(liveNotifTick, LIVE_NOTIF_INTERVAL_MS)
            }
        } else if (notifLiveMonitor && isScreenInteractive && isRunning) {
            // Event-driven 0 Hz update when meters are disabled (zero SystemUI polling overhead)
            postServiceNotification(force = false)
        }
    }

    private fun postServiceNotification(force: Boolean = false) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!isServiceDisposing) {
                ServiceNotificationHelper.pushServiceNotification(applicationContext, notificationSessions, force = force)
            }
        } else {
            mainHandler.post {
                if (!isServiceDisposing) {
                    ServiceNotificationHelper.pushServiceNotification(applicationContext, notificationSessions, force = force)
                }
            }
        }
    }

    private fun logAudioTrackDiagnostics(label: String, track: AudioTrack) {
        try {
            if (track.state == AudioTrack.STATE_UNINITIALIZED) return
            val routed = track.routedDevice
            val underruns = try { track.underrunCount } catch (_: Exception) { -1 }
            Timber.i(
                "AudioTrack[$label]: bufferFrames=${track.bufferSizeInFrames}, " +
                    "sampleRate=${track.sampleRate}Hz, underruns=$underruns, " +
                    "routedType=${routed?.type ?: -1}, routedName=${routed?.productName ?: "none"}"
            )
        } catch (t: Throwable) {
            Timber.w(t, "Failed to log AudioTrack diagnostics ($label)")
        }
    }

    private fun setLiveIdleGated(gated: Boolean) {
        if (liveIdleGated != gated) {
            liveIdleGated = gated
            sendLocalBroadcast(Intent(Constants.ACTION_IDLE_STATE_CHANGED))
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

        // Create recorder and track (recorder may be null when Exclusive/Whitelist list is empty)
        var recorder: AudioRecord?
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
        liveBufferSamples = bufferSize
        liveOutputRouteType = try {
            val routedType = track.routedDevice?.type
            if (routedType != null && routedType != AudioDeviceInfo.TYPE_REMOTE_SUBMIX) {
                AudioStabilityMonitor.mapDeviceTypeToRoute(routedType)
            } else {
                AudioStabilityMonitor.detectOutputRoute(audioManager)
            }
        } catch (_: Exception) {
            AudioStabilityMonitor.detectOutputRoute(audioManager)
        }
        AudioStabilityMonitor.onTrackReset()
        // Note: processing block duration only (not full HAL/Bluetooth end-to-end latency).
        liveLatencyMs = (chunkFrames * 1000f) / sampleRate.toFloat()
        liveUnderruns = 0
        val initialUnderruns = try { track.underrunCount } catch (_: Exception) { 0 }
        logAudioTrackDiagnostics("mp_init", track)
        try {
            track.addOnRoutingChangedListener(mediaProjectionRoutingListener, mainHandler)
        } catch (t: Throwable) {
            Timber.w(t, "Failed to attach AudioTrack routing listener")
        }

        recorderThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                // Rebuilding the processing pipeline must not overwrite the current
                // session-aware notification with a false "idle" state.
                mainHandler.post {
                    if (!isServiceDisposing) {
                        ServiceNotificationHelper.pushServiceNotification(
                            applicationContext,
                            notificationSessions,
                        )
                    }
                }

                val frameProcessor = AudioFrameProcessor(encoding, sampleRate, bufferSizeBytes, liveBypassed)
                val inBuf = frameProcessor.inBuf

                val silenceGateFramesThreshold = (sampleRate * 3) / 2 // 1.5s continuous silence
                var silentFramesAccum = 0
                var silenceGated = false
                var consecutiveErrors = 0

                while (!isProcessorDisposing) {
                    if(recreateRecorderRequested) {
                        recreateRecorderRequested = false
                        Timber.d("Recreating recorder without stopping thread...")

                        // Suspend track, release recorder
                        try { recorder?.stop() } catch (_: Exception) {}
                        try { track.pause(); track.flush(); track.stop() } catch (_: Exception) {}
                        try { recorder?.release() } catch (_: Exception) {}
                        recorder = null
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
                        setLiveIdleGated(recorder == null)
                        Timber.d("Recorder recreated (active=${recorder != null})")
                    }

                    // Exclusive/Whitelist mode with empty app list -> sit cleanly in zero-CPU standby
                    val curRecorder = recorder
                    if (curRecorder == null) {
                        if (track.state == AudioTrack.STATE_INITIALIZED &&
                            track.playState != AudioTrack.PLAYSTATE_STOPPED) {
                            track.pause()
                            track.flush()
                            track.stop()
                        }
                        setLiveIdleGated(true)
                        livePeakLeftDb = -96f
                        livePeakRightDb = -96f
                        liveClipping = false
                        try {
                            idleLock.withLock {
                                while (recorder == null && !isProcessorDisposing && !recreateRecorderRequested) {
                                    idleCondition.await()
                                }
                            }
                        } catch (_: InterruptedException) {
                            break
                        }
                        continue
                    }

                    // Suspend core while idle (event-driven Condition wait, zero polling wakeups)
                    if(isProcessorIdle && suspendOnIdle)
                    {
                        if(curRecorder.state == AudioRecord.STATE_INITIALIZED &&
                            curRecorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                            curRecorder.stop()
                        if(track.state == AudioTrack.STATE_INITIALIZED &&
                            track.playState != AudioTrack.PLAYSTATE_STOPPED) {
                            track.pause()
                            track.flush()
                            track.stop()
                        }
                        silentFramesAccum = 0
                        silenceGated = false
                        val wasActive = !liveIdleGated
                        setLiveIdleGated(true)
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
                    if(curRecorder.recordingState == AudioRecord.RECORDSTATE_STOPPED) {
                        curRecorder.startRecording()
                    }

                    // Zero-copy read into direct ByteBuffer
                    inBuf.clear()
                    val bytesRead = curRecorder.read(inBuf, bufferSizeBytes, AudioRecord.READ_BLOCKING)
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

                    val maxInAbs = frameProcessor.scanInputPeakAbs(framesRead)

                    if (maxInAbs < 1e-6f) {
                        if (AudioStabilityMonitor.isRunning) {
                            AudioStabilityMonitor.recordSilentBlock()
                        }
                        silentFramesAccum += framesRead
                        if (silentFramesAccum >= silenceGateFramesThreshold) {
                            if (!silenceGated) {
                                silenceGated = true
                                setLiveIdleGated(true)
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
                        setLiveIdleGated(false)
                        if (wasIdle) {
                            frameProcessor.requestFadeIn()
                            if (notifLiveMonitor && isScreenInteractive) {
                                scheduleLiveNotifIfNeeded(immediate = true)
                            }
                        }
                    }

                    // Resume track if paused/stopped
                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        track.play()
                    }

                    val triggerFade = fadeInRequested
                    if (triggerFade) fadeInRequested = false
                    val writeBuf = frameProcessor.processChunk(framesRead, liveBypassed, triggerFade, engine)
                    val writeBytes = framesRead * frameSizeBytes

                    val needTelemetry = liveHudActive || (notifLiveMonitor && notifShowMeters && isScreenInteractive)
                    frameProcessor.updateTelemetryIfWatched(framesRead, needTelemetry, track, initialUnderruns, engine)
                    frameProcessor.updateEarSafetyIfActive(applicationContext, framesRead, engine, earSafetyConfig, speakerActive)

                    writeBuf.position(0)
                    writeBuf.limit(writeBytes)
                    val written = track.write(writeBuf, writeBytes, AudioTrack.WRITE_BLOCKING)
                    if (AudioStabilityMonitor.isRunning) {
                        val curUnderruns = try { track.underrunCount } catch (_: Exception) { -1 }
                        if (curUnderruns >= 0) AudioStabilityMonitor.recordUnderruns(curUnderruns)
                    }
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
                val self = Thread.currentThread()
                val isCurrentThread = recorderThread === self
                if (isCurrentThread) {
                    setLiveIdleGated(true)
                    livePeakLeftDb = -96f
                    livePeakRightDb = -96f
                    liveClipping = false
                    activeRecorder = null
                    activeTrack = null
                }
                // Clean up recorder and track
                try {
                    if(recorder != null && recorder!!.state != AudioRecord.STATE_UNINITIALIZED) {
                        recorder!!.stop()
                    }
                } catch (_: Exception) {}
                try {
                    if(track.state != AudioTrack.STATE_UNINITIALIZED) {
                        track.stop()
                    }
                } catch (_: Exception) {}

                try { track.removeOnRoutingChangedListener(mediaProjectionRoutingListener) } catch (_: Exception) {}
                try { recorder?.release() } catch (_: Exception) {}
                track.release()
                if (!isProcessorDisposing && recorderThread === self) {
                    recorderThread = null
                    mainHandler.post {
                        if (!isServiceDisposing && recorderThread == null) stopSelf()
                    }
                }
            }
        }, "JamesDSP-Audio")
        recorderThread!!.start()
    }

    private fun findBestPhysicalOutputDevice(): AudioDeviceInfo? {
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        fun firstOf(vararg types: Int): AudioDeviceInfo? =
            devices.firstOrNull { d -> d.isSink && types.any { it == d.type } }

        val btTypes = buildList {
            add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(AudioDeviceInfo.TYPE_BLE_HEADSET)
                add(AudioDeviceInfo.TYPE_BLE_SPEAKER)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(AudioDeviceInfo.TYPE_BLE_BROADCAST)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(AudioDeviceInfo.TYPE_HEARING_AID)
            }
        }.toIntArray()

        // Priority: Bluetooth -> USB DAC/Headset -> Wired Headphones -> HDMI -> Built-in Speaker
        // Explicitly never returns TYPE_REMOTE_SUBMIX (prevents feedback loop!)
        return firstOf(*btTypes) ?: firstOf(
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_ACCESSORY,
        ) ?: firstOf(
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_LINE_ANALOG,
        ) ?: firstOf(
            AudioDeviceInfo.TYPE_HDMI,
            AudioDeviceInfo.TYPE_HDMI_ARC,
            AudioDeviceInfo.TYPE_HDMI_EARC,
        ) ?: firstOf(
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        )
    }

    private fun updateSubmixPreferredOutput() {
        if (!submixModeActive) return
        val best = findBestPhysicalOutputDevice()
        if (best != null) {
            if (!submixPolicyMode) {
                val track = activeTrack
                val ok = if (track != null) {
                    try { track.setPreferredDevice(best) } catch (_: Exception) { false }
                } else {
                    true
                }
                Timber.i("Submix fallback preferred output -> type=${best.type} name=${best.productName} ok=$ok")
                if (!ok) {
                    Timber.e("Submix fallback setPreferredDevice returned false during route change — stopping service to prevent feedback loop")
                    if (!isServiceDisposing) {
                        mainHandler.post { stopSelf() }
                    }
                    return
                }
            } else {
                Timber.d("Submix AudioPolicy active output -> type=${best.type} name=${best.productName}")
            }
            val nowSpeaker = best.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            liveOutputRouteType = AudioStabilityMonitor.mapDeviceTypeToRoute(best.type)
            if (nowSpeaker != speakerActive) {
                speakerBypassOverridden = false
            }
            speakerActive = nowSpeaker
            applyEffectiveBypassState()
        }
    }

    private data class SubmixFilterSpec(
        val whitelistMode: Boolean,
        val bypassGames: Boolean,
        val uids: IntArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is SubmixFilterSpec) return false
            return whitelistMode == other.whitelistMode &&
                bypassGames == other.bypassGames &&
                uids.contentEquals(other.uids)
        }

        override fun hashCode(): Int {
            var res = whitelistMode.hashCode()
            res = 31 * res + bypassGames.hashCode()
            res = 31 * res + uids.contentHashCode()
            return res
        }
    }

    private fun buildSubmixFilterSpec(): SubmixFilterSpec {
        val myUid = Process.myUid()
        return if (appFilterWhitelist) {
            val allowed = LinkedHashSet<Int>()
            blockedApps.value?.forEach { app ->
                if (app.uid > 0 && app.uid != myUid) {
                    allowed.add(app.uid)
                }
            }
            // In Exclusive mode, unlisted games are already excluded automatically;
            // allow USAGE_GAME so explicitly whitelisted apps/games are honored.
            SubmixFilterSpec(whitelistMode = true, bypassGames = false, uids = allowed.toIntArray())
        } else {
            val gameUids = if (bypassGames) resolveInstalledGameUids() else emptySet()
            val excluded = LinkedHashSet<Int>()
            excluded.add(myUid)
            blockedApps.value?.forEach { app ->
                if (app.uid > 0) excluded.add(app.uid)
            }
            if (bypassGames) {
                excluded.addAll(gameUids)
            }
            SubmixFilterSpec(whitelistMode = false, bypassGames = bypassGames, uids = excluded.toIntArray())
        }
    }

    private fun startSubmixRecording() {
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

        if (engine.sampleRate.toInt() != sampleRate) {
            engine.sampleRate = sampleRate.toFloat()
        }

        val frameSizeBytes = if (encoding == AudioEncoding.PcmShort) 4 else 8
        val chunkFrames = (bufferSizeBytes / frameSizeBytes).coerceAtLeast(64)
        liveSampleRate = sampleRate
        liveBufferSamples = bufferSize
        // Note: processing block duration only (not full HAL/Bluetooth end-to-end latency).
        liveLatencyMs = (chunkFrames * 1000f) / sampleRate.toFloat()
        liveUnderruns = 0
        AudioStabilityMonitor.onTrackReset()

        recorderThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            var track: AudioTrack? = null
            var readFd: ParcelFileDescriptor? = null
            var inStream: FileInputStream? = null

            fun releasePipe() {
                try { inStream?.close() } catch (_: Exception) {}
                try { readFd?.close() } catch (_: Exception) {}
                if (activeSubmixReadFd === readFd) {
                    activeSubmixReadFd = null
                }
                inStream = null
                readFd = null
            }

            try {
                val client = submixClient ?: ShizukuSubmixClient(applicationContext) {
                    Timber.w("Shizuku Submix remote died — stopping service cleanly")
                    if (!isServiceDisposing) {
                        mainHandler.post { stopSelf() }
                    }
                }.also { submixClient = it }

                if (!client.ensureConnected(5000L)) {
                    Timber.e("Shizuku Submix UserService failed to bind")
                    mainHandler.post {
                        toast(getString(R.string.shizuku_submix_unavailable))
                        stopSelf()
                    }
                    return@Thread
                }

                track = buildAudioTrack(encodingFormat, sampleRate, bufferSizeBytes)
                activeTrack = track
                logAudioTrackDiagnostics("submix_init", track)
                val bestOutInit = findBestPhysicalOutputDevice()
                if (bestOutInit != null) {
                    liveOutputRouteType = AudioStabilityMonitor.mapDeviceTypeToRoute(bestOutInit.type)
                }
                speakerActive = bestOutInit?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                applyEffectiveBypassState()

                val initialUnderruns = try { track.underrunCount } catch (_: Exception) { 0 }
                val frameProcessor = AudioFrameProcessor(encoding, sampleRate, bufferSizeBytes, liveBypassed)
                val inBuf = frameProcessor.inBuf

                val silenceGateFramesThreshold = (sampleRate * 3) / 2 // 1.5s continuous silence -> pause AudioTrack
                val deepSleepFramesThreshold = sampleRate * 3 // 3.0s continuous silence -> release AudioPolicy & sleep at 0% CPU
                var silentFramesAccum = 0
                var silenceGated = false
                var lastAppliedFilterSpec: SubmixFilterSpec? = null
                submixSuspended = false
                submixHasActivePlayback = audioManager.activePlaybackConfigurations.any { cfg ->
                    val u = cfg.audioAttributes.usage
                    u == AudioAttributes.USAGE_MEDIA ||
                        (!bypassGames && u == AudioAttributes.USAGE_GAME) ||
                        u == AudioAttributes.USAGE_UNKNOWN
                }

                while (!isProcessorDisposing) {
                    // Phone call / ringtone / VoIP safety: release capture immediately so calls work natively
                    val curMode = audioManager.mode
                    if (curMode == AudioManager.MODE_IN_CALL ||
                        curMode == AudioManager.MODE_IN_COMMUNICATION ||
                        curMode == AudioManager.MODE_RINGTONE
                    ) {
                        if (readFd != null) {
                            Timber.i("Submix paused for call/ringtone (mode=$curMode)")
                            releasePipe()
                            client.stopCapture()
                            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                                track.pause()
                                track.flush()
                            }
                            setLiveIdleGated(true)
                        }
                        try { Thread.sleep(250) } catch (_: InterruptedException) { break }
                        continue
                    }

                    // True zero-CPU sleep when silent & no media is playing (wakes instantly on AudioPlaybackCallback)
                    if (submixSuspended && suspendOnIdle) {
                        if (readFd != null) {
                            releasePipe()
                            client.stopCapture()
                        }
                        if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                            track.pause()
                            track.flush()
                        }
                        setLiveIdleGated(true)
                        livePeakLeftDb = -96f
                        livePeakRightDb = -96f
                        liveLimiterGrDb = 0f
                        liveClipping = false
                        // Double-check no playback started during teardown before parking
                        val activeNow = audioManager.isMusicActive ||
                            audioManager.activePlaybackConfigurations.any { cfg ->
                                val u = cfg.audioAttributes.usage
                                u == AudioAttributes.USAGE_MEDIA ||
                                    (!bypassGames && u == AudioAttributes.USAGE_GAME) ||
                                    u == AudioAttributes.USAGE_UNKNOWN
                            }
                        if (activeNow) {
                            submixSuspended = false
                            continue
                        }
                        Timber.i("Submix entering zero-CPU idle sleep")
                        try {
                            idleLock.withLock {
                                while (submixSuspended && suspendOnIdle && !isProcessorDisposing && !recreateRecorderRequested) {
                                    idleCondition.await()
                                }
                            }
                        } catch (_: InterruptedException) {
                            break
                        }
                        Timber.i("Submix woke from idle sleep")
                        submixSuspended = false
                        continue
                    }

                    // Recreate AudioPolicy if app filter mode, bypassGames, or app list changed while running
                    if (recreateRecorderRequested && readFd != null) {
                        recreateRecorderRequested = false
                        val newSpec = buildSubmixFilterSpec()
                        if (lastAppliedFilterSpec == null || lastAppliedFilterSpec != newSpec) {
                            Timber.i("Submix restarting capture to apply updated filter (whitelist=${newSpec.whitelistMode} bypassGames=${newSpec.bypassGames} uids=${newSpec.uids.joinToString(",")})")
                            releasePipe()
                            client.stopCapture()
                        }
                    }

                    // Ensure Submix pipe is open
                    if (readFd == null) {
                        // Clear flag BEFORE reading LiveData/preferences so concurrent observer updates are never lost
                        recreateRecorderRequested = false
                        val spec = buildSubmixFilterSpec()
                        if (spec.whitelistMode && spec.uids.isEmpty()) {
                            // Exclusive/Whitelist mode with zero allowed apps -> stay cleanly parked at 0% CPU
                            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                                track.pause()
                                track.flush()
                            }
                            setLiveIdleGated(true)
                            livePeakLeftDb = -96f
                            livePeakRightDb = -96f
                            liveLimiterGrDb = 0f
                            liveClipping = false
                            Timber.i("Submix parked (Exclusive mode has no allowed apps)")
                            try {
                                idleLock.withLock {
                                    while (!isProcessorDisposing && !recreateRecorderRequested) {
                                        idleCondition.await()
                                    }
                                }
                            } catch (_: InterruptedException) {
                                break
                            }
                            continue
                        }

                        val handle = client.startCapture(
                            sampleRate,
                            encodingFormat,
                            bufferSizeBytes,
                            spec.uids,
                            spec.whitelistMode,
                            spec.bypassGames,
                            Process.myUid(),
                        )
                        if (handle == null) {
                            Timber.e("Submix startCapture returned null")
                            mainHandler.post { stopSelf() }
                            break
                        }
                        lastAppliedFilterSpec = spec
                        submixPolicyMode = handle.policyMode
                        if (handle.policyMode) {
                            // AudioPolicy LOOP_BACK excludes our UID -> Android handles routing & hardware volume natively!
                            try { track.setPreferredDevice(null) } catch (_: Exception) {}
                            Timber.i("Submix running in AudioPolicy LOOP_BACK mode (native volume & auto routing active)")
                        } else {
                            // Fallback global REMOTE_SUBMIX: must pin AudioTrack to physical output to avoid feedback loop
                            val bestOut = findBestPhysicalOutputDevice()
                            val pinned = bestOut != null && try { track.setPreferredDevice(bestOut) } catch (_: Exception) { false }
                            Timber.i("Submix fallback AudioTrack pinned to type=${bestOut?.type} (${bestOut?.productName}) pinned=$pinned")
                            if (!pinned) {
                                Timber.e("setPreferredDevice returned false in fallback mode — aborting to prevent feedback loop")
                                try { handle.readFd.close() } catch (_: Exception) {}
                                client.stopCapture()
                                mainHandler.post { stopSelf() }
                                break
                            }
                        }
                        readFd = handle.readFd
                        activeSubmixReadFd = readFd
                        inStream = FileInputStream(readFd!!.fileDescriptor)
                        silentFramesAccum = 0
                        silenceGated = false
                        frameProcessor.requestFadeIn()
                        mainHandler.post {
                            if (!isServiceDisposing) {
                                ServiceNotificationHelper.pushServiceNotification(
                                    applicationContext,
                                    notificationSessions,
                                    force = true,
                                )
                            }
                        }
                    }

                    val channel = inStream!!.channel
                    inBuf.clear()
                    var totalBytes = 0
                    while (totalBytes < bufferSizeBytes && !isProcessorDisposing) {
                        val n = channel.read(inBuf)
                        if (n <= 0) {
                            totalBytes = -1
                            break
                        }
                        totalBytes += n
                    }
                    if (totalBytes <= 0) {
                        if (!isProcessorDisposing) {
                            Timber.w("Submix pipe EOF — stopping service")
                            mainHandler.post { stopSelf() }
                        }
                        break
                    }

                    val framesRead = totalBytes / frameSizeBytes
                    if (framesRead <= 0) continue

                    val maxInAbs = frameProcessor.scanInputPeakAbs(framesRead)

                    if (maxInAbs < 1e-6f) {
                        if (AudioStabilityMonitor.isRunning) {
                            AudioStabilityMonitor.recordSilentBlock()
                        }
                        silentFramesAccum += framesRead
                        if (silentFramesAccum >= silenceGateFramesThreshold) {
                            if (!silenceGated) {
                                silenceGated = true
                                setLiveIdleGated(true)
                                livePeakLeftDb = -96f
                                livePeakRightDb = -96f
                                liveLimiterGrDb = 0f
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
                            if (suspendOnIdle && submixPolicyMode && silentFramesAccum >= deepSleepFramesThreshold &&
                                !submixHasActivePlayback && !audioManager.isMusicActive
                            ) {
                                submixSuspended = true
                            }
                            continue
                        }
                    } else {
                        val wasIdle = liveIdleGated
                        silentFramesAccum = 0
                        silenceGated = false
                        setLiveIdleGated(false)
                        if (wasIdle) {
                            frameProcessor.requestFadeIn()
                            if (notifLiveMonitor && isScreenInteractive) {
                                scheduleLiveNotifIfNeeded(immediate = true)
                            }
                        }
                    }

                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        track.play()
                    }

                    val triggerFade = fadeInRequested
                    if (triggerFade) fadeInRequested = false
                    val writeBuf = frameProcessor.processChunk(framesRead, liveBypassed, triggerFade, engine)
                    val writeBytes = framesRead * frameSizeBytes

                    val needTelemetry = liveHudActive || (notifLiveMonitor && notifShowMeters && isScreenInteractive)
                    frameProcessor.updateTelemetryIfWatched(framesRead, needTelemetry, track, initialUnderruns, engine)
                    frameProcessor.updateEarSafetyIfActive(applicationContext, framesRead, engine, earSafetyConfig, speakerActive)

                    writeBuf.position(0)
                    writeBuf.limit(writeBytes)
                    val written = track.write(writeBuf, writeBytes, AudioTrack.WRITE_BLOCKING)
                    if (AudioStabilityMonitor.isRunning) {
                        val curUnderruns = try { track.underrunCount } catch (_: Exception) { -1 }
                        if (curUnderruns >= 0) AudioStabilityMonitor.recordUnderruns(curUnderruns)
                    }
                    if (written < 0) {
                        Timber.w("Submix AudioTrack.write returned $written")
                        if (written == AudioTrack.ERROR_DEAD_OBJECT) break
                        try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                    }
                }
            } catch (e: IOException) {
                if (!isProcessorDisposing) Timber.w(e, "Submix pipe IO error")
            } catch (e: Exception) {
                Timber.e(e, "Exception in Submix recorderThread")
                mainHandler.post { stopSelf() }
            } finally {
                val self = Thread.currentThread()
                val isCurrentThread = recorderThread === self
                releasePipe()
                if (isCurrentThread) {
                    setLiveIdleGated(true)
                    livePeakLeftDb = -96f
                    livePeakRightDb = -96f
                    liveLimiterGrDb = 0f
                    liveClipping = false
                    submixClient?.stopCapture()
                    activeTrack = null
                }
                track?.let { t ->
                    try {
                        if (t.state != AudioTrack.STATE_UNINITIALIZED) t.stop()
                    } catch (_: Exception) {}
                    try { t.release() } catch (_: Exception) {}
                }
                if (!isProcessorDisposing && recorderThread === self) {
                    recorderThread = null
                    mainHandler.post {
                        if (!isServiceDisposing && recorderThread == null) stopSelf()
                    }
                }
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
        try { activeSubmixReadFd?.close() } catch (_: Exception) {}
        activeSubmixReadFd = null
        try { submixClient?.stopCapture() } catch (_: Exception) {}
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
        if (submixModeActive) startSubmixRecording() else startRecording()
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
    private fun buildAudioRecord(encoding: Int, sampleRate: Int, bufferSizeBytes: Int): AudioRecord? {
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
        if (appFilterWhitelist || !bypassGames) {
            configBuilder.addMatchingUsage(AudioAttributes.USAGE_GAME)
        }

        val restricted = (if(excludeRestrictedSessions)
            sessionManager?.sessionPolicyDatabase?.getRestrictedUids()?.toList().orEmpty()
        else {
            sessionManager?.pollOnce(false)
            emptyList()
        }).toSet()
        val myUid = Process.myUid()

        if (appFilterWhitelist) {
            val allowed = blockedApps.value
                ?.map { it.uid }
                ?.filter { it > 0 && it != myUid && it !in restricted }
                ?.distinct()
                .orEmpty()

            sessionManager?.sessionDatabase?.setAppFilter(whitelist = true, uids = allowed.toTypedArray())
            sessionManager?.pollOnce(false)

            if (allowed.isEmpty()) {
                Timber.i("buildAudioRecord: Exclusive/Whitelist mode has no allowed UIDs — standby")
                return null
            }

            allowed.forEach { configBuilder.addMatchingUid(it) }
            Timber.d("buildAudioRecord: Exclusive allowed UIDs: ${allowed.joinToString("; ")}")
        } else {
            val gameUids = if (bypassGames) resolveInstalledGameUids() else emptySet()
            val excluded = LinkedHashSet<Int>()
            excluded.addAll(restricted)
            blockedApps.value?.forEach { if (it.uid > 0) excluded.add(it.uid) }
            if (bypassGames) {
                excluded.addAll(gameUids)
            }
            excluded.add(myUid)

            excluded.forEach { configBuilder.excludeUid(it) }
            sessionManager?.sessionDatabase?.setAppFilter(whitelist = false, uids = excluded.toTypedArray())
            sessionManager?.pollOnce(false)

            Timber.d("buildAudioRecord: Excluded UIDs (${excluded.size}): ${excluded.joinToString("; ")}")
        }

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
            .also {
                audioStreamGuard?.scheduleAudit("capture_started", delayMs = 750L, resetHealEpoch = true)
            }
    }

    // Determine HAL sampling rate
    private fun determineSamplingRate(): Int {
        val srate = AudioSampleRateDetector.getActiveOutputSampleRate(audioManager)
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
        private const val DEFAULT_EAR_SAFETY_MAX_SPL_DB = 100f
        @Volatile private var liveServiceInstance: RootlessAudioProcessorService? = null

        val liveSubmixPolicyMode: Boolean
            get() = if (BuildConfig.DEBUG) liveServiceInstance?.submixPolicyMode ?: false else false
        val liveSubmixSuspended: Boolean
            get() = if (BuildConfig.DEBUG) liveServiceInstance?.submixSuspended ?: false else false

        fun debugForceAudioStreamAudit(): Boolean {
            if (!BuildConfig.DEBUG) return false
            val service = liveServiceInstance ?: return false
            if (service.isServiceDisposing || !service.isRunning || service.submixModeActive || service.isProcessorIdle) return false
            val guard = service.audioStreamGuard ?: return false
            guard.scheduleAudit("debug_force", delayMs = 0L, resetHealEpoch = true)
            return true
        }

        // Live telemetry for HUD / Quick Tile / Live Notification (lock-free volatile reads)
        @Volatile var liveHudActive: Boolean = false
        @Volatile var livePeakLeftDb: Float = -96f
        @Volatile var livePeakRightDb: Float = -96f
        @Volatile var liveLimiterGrDb: Float = 0f
        @Volatile var liveClipping: Boolean = false
        // Processing block duration (ms), not full HAL/Bluetooth end-to-end latency.
        @Volatile var liveLatencyMs: Float = 0f
        @Volatile var liveSampleRate: Int = 0
        @Volatile var liveBufferSamples: Int = 0
        @Volatile var liveOutputRouteType: AudioStabilityAdvisor.OutputRouteType = AudioStabilityAdvisor.OutputRouteType.OTHER
        @Volatile var liveIdleGated: Boolean = true
        @Volatile var liveBypassed: Boolean = false
        @Volatile var liveSubmixActive: Boolean = false
        @Volatile var liveUnderruns: Int = 0
        @Volatile var liveEarSafetyEnabled: Boolean = false
        @Volatile var liveEarSafetyShowHud: Boolean = true
        @Volatile var liveEarSafetyActive: Boolean = false
        @Volatile var liveEarSafetySpeakerPaused: Boolean = false
        @Volatile var liveEarSafetyDba: Float = 0f
        @Volatile var liveEarSafetyReductionDb: Float = 0f
        @Volatile var liveEarSafetyCeilingDba: Float = 82f
        @Volatile var liveEarSafetyTodayDosePct: Float = 0f
        @Volatile var liveEarSafetyWeeklyDosePct: Float = 0f
        @Volatile var liveOutputDeviceName: String? = null
        @Volatile var liveAudioConflict: AudioStreamGuard.AudioConflict? = null

        const val ACTION_START = BuildConfig.APPLICATION_ID + ".rootless.service.START"
        const val ACTION_START_SUBMIX = BuildConfig.APPLICATION_ID + ".rootless.service.START_SUBMIX"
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
                Timber.e(ex, "Failed to start RootlessAudioProcessorService")
            }
        }

        fun startSubmix(context: Context) {
            try {
                val intent = Intent(context, RootlessAudioProcessorService::class.java).apply {
                    action = ACTION_START_SUBMIX
                }
                context.startForegroundService(intent)
            }
            catch (ex: Exception) {
                Timber.e(ex, "Failed to start Shizuku Submix service")
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, RootlessAudioProcessorService::class.java))
            }
            catch(ex: Exception) {
                Timber.e(ex, "Failed to stop RootlessAudioProcessorService")
            }
        }
    }
}
