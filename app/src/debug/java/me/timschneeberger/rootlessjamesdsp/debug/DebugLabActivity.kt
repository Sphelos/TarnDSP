package me.timschneeberger.rootlessjamesdsp.debug

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.getSystemService
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.EngineLauncherActivity
import me.timschneeberger.rootlessjamesdsp.service.BaseAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.service.RootlessAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.service.ShizukuSubmixClient
import me.timschneeberger.rootlessjamesdsp.session.dump.utils.DumpUtils
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.EngineUtils
import me.timschneeberger.rootlessjamesdsp.utils.RoutingObserver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DebugLabActivity : AppCompatActivity(), KoinComponent {
    private val routingObserver: RoutingObserver by inject()
    private val appPreferences by lazy { Preferences(this).App() }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val monitor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "TarnDSP-Debug-Monitor").apply { isDaemon = true }
    }
    private val transitionLog = ArrayDeque<String>()
    private var lastTrackSignature = ""
    private var lastDoubleAudio = false
    private lateinit var statusText: TextView
    private lateinit var alertBanner: TextView
    private lateinit var trackText: TextView
    private lateinit var logText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = COLOR_BACKGROUND
        window.navigationBarColor = COLOR_BACKGROUND
        buildUi()
        startMonitor()
    }

    override fun onDestroy() {
        monitor.shutdownNow()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    @SuppressLint("SetTextI18n")
    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(COLOR_BACKGROUND)
            isFillViewport = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(30))
        }
        scroll.addView(content)
        setContentView(scroll)

        addText(content, "TarnDSP Debug Lab", 26f, COLOR_TEXT, bold = true, bottom = 4)
        addText(content, "Android audio routing and double-audio monitor", 14f, COLOR_MUTED, bottom = 16)

        alertBanner = addText(content, "NO DOUBLE AUDIO DETECTED", 18f, Color.WHITE, bold = true, bottom = 12)
        alertBanner.setPadding(dp(16), dp(15), dp(16), dp(15))
        alertBanner.gravity = Gravity.CENTER
        alertBanner.setBackgroundColor(COLOR_OK)

        statusText = addText(content, "Waiting for audio status…", 15f, COLOR_TEXT, bottom = 6)
        trackText = addText(content, "AudioFlinger track details loading…", 13f, COLOR_MUTED, bottom = 14)

        addSectionTitle(content, "ENGINE")
        addButtonPair(content, "TarnDSP ON", "TarnDSP OFF", ::powerOn, ::powerOff)
        addSwitchRow(content, "Submix Mode", appPreferences.get(R.string.key_shizuku_submix_mode)) { enabled ->
            setSubmixMode(enabled)
        }
        addSwitchRow(content, "Idle Suspend (3s sleep)", appPreferences.get(R.string.key_powersave_suspend)) { enabled ->
            setPreference(R.string.key_powersave_suspend, enabled)
            true
        }

        addSectionTitle(content, "SPOTIFY / NAMIDA")
        addButtonPair(content, "Play / Pause", "Next Track", ::dispatchPlayPause, ::dispatchNext)
        addButtonPair(content, "Open Spotify", "Open Namida", {
            launchPackage("com.spotify.music", "Spotify")
        }, {
            launchPackage("com.msob7y.namida", "Namida")
        })

        addSectionTitle(content, "OUTPUT")
        addButton(content, "Open Bluetooth Settings", COLOR_BUTTON) {
            runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                .onFailure { toast("Bluetooth settings could not be opened") }
        }

        addSectionTitle(content, "CAPTURE")
        addButton(content, "I HEARD DOUBLE AUDIO — CAPTURE SNAPSHOT", COLOR_ALERT) {
            captureSnapshot()
        }.apply {
            textSize = 17f
            minHeight = dp(76)
        }

        addSectionTitle(content, "RECENT TRACK / GLITCH CHANGES")
        logText = addText(content, "No transitions recorded yet.", 12f, COLOR_TEXT)
        logText.typeface = android.graphics.Typeface.MONOSPACE
        logText.setPadding(dp(12), dp(12), dp(12), dp(12))
        logText.setBackgroundColor(COLOR_CARD)
    }

    private fun addSectionTitle(parent: LinearLayout, title: String) {
        addText(parent, title, 13f, COLOR_ACCENT, bold = true, top = 14, bottom = 7)
    }

    private fun addText(
        parent: LinearLayout,
        value: String,
        size: Float,
        color: Int,
        bold: Boolean = false,
        top: Int = 0,
        bottom: Int = 0,
    ): TextView = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = dp(top)
            bottomMargin = dp(bottom)
        }
        parent.addView(this)
    }

    private fun addButtonPair(
        parent: LinearLayout,
        leftLabel: String,
        rightLabel: String,
        leftAction: () -> Unit,
        rightAction: () -> Unit,
    ) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        parent.addView(row, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(8) })
        row.addView(makeButton(leftLabel, COLOR_BUTTON, leftAction), LinearLayout.LayoutParams(0, dp(58), 1f).apply {
            rightMargin = dp(5)
        })
        row.addView(makeButton(rightLabel, COLOR_BUTTON, rightAction), LinearLayout.LayoutParams(0, dp(58), 1f).apply {
            leftMargin = dp(5)
        })
    }

    private fun addButton(parent: LinearLayout, label: String, color: Int, action: () -> Unit): MaterialButton {
        val button = makeButton(label, color, action)
        parent.addView(button, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(58),
        ).apply { bottomMargin = dp(8) })
        return button
    }

    private fun makeButton(label: String, color: Int, action: () -> Unit) = MaterialButton(this).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        setTextColor(Color.WHITE)
        backgroundTintList = android.content.res.ColorStateList.valueOf(color)
        cornerRadius = dp(14)
        setOnClickListener { action() }
    }

    private fun addSwitchRow(parent: LinearLayout, label: String, checked: Boolean, onChanged: (Boolean) -> Boolean) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(5), dp(8), dp(5))
            setBackgroundColor(COLOR_CARD)
        }
        parent.addView(row, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(62),
        ).apply { bottomMargin = dp(8) })
        val labelView = TextView(this).apply {
            text = label
            textSize = 15f
            setTextColor(COLOR_TEXT)
        }
        row.addView(labelView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val toggle = MaterialSwitch(this).apply {
            isChecked = checked
            contentDescription = label
        }
        row.addView(toggle)
        var reverting = false
        toggle.setOnCheckedChangeListener { _, enabled ->
            if (reverting) return@setOnCheckedChangeListener
            if (!onChanged(enabled)) {
                reverting = true
                toggle.isChecked = !enabled
                reverting = false
            }
        }
        row.setOnClickListener { toggle.isChecked = !toggle.isChecked }
    }

    private fun powerOn() {
        if (appPreferences.get<Boolean>(R.string.key_shizuku_submix_mode) && ShizukuSubmixClient.isShizukuReady()) {
            RootlessAudioProcessorService.startSubmix(this)
        } else {
            with(EngineUtils) { this@DebugLabActivity.toggleEnginePower(true) }
        }
    }

    private fun powerOff() {
        with(EngineUtils) { this@DebugLabActivity.toggleEnginePower(false) }
    }

    private fun setSubmixMode(enabled: Boolean): Boolean {
        if (enabled && !ShizukuSubmixClient.isShizukuReady()) {
            Toast.makeText(this, "Shizuku is not ready", Toast.LENGTH_SHORT).show()
            return false
        }
        val wasRunning = BaseAudioProcessorService.activeServices > 0
        appPreferences.set(R.string.key_shizuku_submix_mode, enabled)
        sendLocalBroadcast(Intent(Constants.ACTION_PREFERENCES_UPDATED))
        if (!wasRunning) return true

        RootlessAudioProcessorService.stop(this)
        mainHandler.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            if (enabled) {
                RootlessAudioProcessorService.startSubmix(this)
            } else {
                startActivity(Intent(this, EngineLauncherActivity::class.java))
            }
        }, 450L)
        return true
    }

    private fun setPreference(key: Int, value: Boolean) {
        appPreferences.set(key, value)
        sendLocalBroadcast(Intent(Constants.ACTION_PREFERENCES_UPDATED))
    }

    private fun dispatchMediaKey(keyCode: Int) {
        val audioManager = getSystemService<AudioManager>() ?: return
        val now = android.os.SystemClock.uptimeMillis()
        audioManager.dispatchMediaKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, keyCode, 0))
        audioManager.dispatchMediaKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, keyCode, 0))
    }

    private fun dispatchPlayPause() = dispatchMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
    private fun dispatchNext() = dispatchMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_NEXT)

    private fun launchPackage(packageName: String, label: String) {
        val intent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(packageName)
        try {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            Toast.makeText(this, "$label is not installed or has no launcher activity", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startMonitor() {
        monitor.scheduleWithFixedDelay({
            val result = try {
                val dump = DumpUtils.dumpAll(this, "media.audio_flinger")
                val parsed = dump?.let { AudioFlingerDebugParser.parse(it, Process.myPid(), Process.myUid()) }
                DebugLabReading(dump != null, parsed, makeDisplayState())
            } catch (_: Exception) {
                DebugLabReading(false, null, makeDisplayState())
            }
            runOnUiThread { render(result) }
        }, 0L, 500L, TimeUnit.MILLISECONDS)
    }

    private fun makeDisplayState(): DebugDisplayState {
        val running = BaseAudioProcessorService.activeServices > 0
        val submixActive = RootlessAudioProcessorService.liveSubmixActive
        val mode = when {
            !running -> "Stopped"
            !submixActive -> "MediaProjection"
            RootlessAudioProcessorService.liveSubmixPolicyMode -> "Submix LOOP_BACK"
            else -> "Submix Fallback"
        }
        val idle = when {
            RootlessAudioProcessorService.liveSubmixSuspended -> "Sleeping"
            RootlessAudioProcessorService.liveIdleGated -> "Idle gated"
            else -> "Active"
        }
        val output = RootlessAudioProcessorService.liveOutputDeviceName
            ?: routingObserver.currentDevice?.name
            ?: "Unknown route"
        return DebugDisplayState(
            running = running,
            mode = mode,
            idle = idle,
            output = output,
            shizukuReady = ShizukuSubmixClient.isShizukuReady(),
            bypassed = RootlessAudioProcessorService.liveBypassed,
            sampleRate = RootlessAudioProcessorService.liveSampleRate,
            serviceConflict = RootlessAudioProcessorService.liveAudioConflict?.message,
        )
    }

    private fun render(reading: DebugLabReading) {
        if (isFinishing || isDestroyed) return
        val tracks = reading.audio?.tracks.orEmpty()
        val ownTracks = tracks.count { it.pid == Process.myPid() }
        val appTracks = tracks.filter { it.pid != Process.myPid() && it.uid >= 10000 }
        val audiblePhysicalUnmuted = appTracks.any {
            it.route == DebugOutputRoute.PHYSICAL && it.isAudible && !it.hasOurMuteEffect
        }
        val doubleAudio = reading.audio != null && reading.display.running &&
            (ownTracks >= 2 || audiblePhysicalUnmuted)

        val modeLine = "TarnDSP: ${if (reading.display.running) "RUNNING" else "STOPPED"}  •  ${reading.display.mode}"
        val idleLine = "Idle Sleep: ${reading.display.idle}  •  Bypass: ${if (reading.display.bypassed) "ON" else "OFF"}"
        val outputLine = "Output device: ${reading.display.output}  •  Shizuku: ${if (reading.display.shizukuReady) "READY" else "NOT READY"}"
        statusText.text = "$modeLine\n$idleLine\n$outputLine\nSample rate: ${reading.display.sampleRate.takeIf { it > 0 }?.let { "${it} Hz" } ?: "—"}" +
            (reading.display.serviceConflict?.let { "\nAudioStreamGuard: $it" } ?: "")

        alertBanner.text = if (doubleAudio) "DOUBLE AUDIO DETECTED — CHECK OUTPUT NOW" else "NO DOUBLE AUDIO DETECTED"
        alertBanner.setBackgroundColor(if (doubleAudio) COLOR_ALERT else COLOR_OK)
        alertBanner.visibility = View.VISIBLE

        trackText.text = if (!reading.dumpAvailable) {
            "AudioFlinger dump unavailable. The app process may not have DUMP permission."
        } else {
            val attached = appTracks.count { it.hasOurMuteEffect }
            val routeCounts = tracks.groupingBy { it.route.label }.eachCount().entries
                .joinToString("  •  ") { "${it.key}: ${it.value}" }.ifBlank { "none" }
            "Active STREAM_MUSIC tracks: ${tracks.size}  •  TarnDSP tracks: $ownTracks\n" +
                "Our mute effect attached: $attached/${appTracks.size} app tracks\n" +
                "Routes: $routeCounts"
        }

        val signature = tracks.map { "${it.pid}:${it.uid}:${it.sessionId}:${it.route.label}:${it.isAudible}:${it.hasOurMuteEffect}" }
            .sorted().joinToString("|")
        if (signature != lastTrackSignature && reading.dumpAvailable) {
            val brief = if (tracks.isEmpty()) "no active music tracks" else tracks.joinToString { it.shortLabel() }
            addTransition("Tracks changed: $brief")
            lastTrackSignature = signature
        }
        if (doubleAudio != lastDoubleAudio) {
            addTransition(if (doubleAudio) "DOUBLE AUDIO DETECTED" else "Double-audio condition cleared")
            lastDoubleAudio = doubleAudio
        }
        logText.text = transitionLog.joinToString("\n").ifBlank { "No transitions recorded yet." }
    }

    private fun addTransition(message: String) {
        val timestamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        transitionLog.addLast("$timestamp  $message")
        while (transitionLog.size > 25) transitionLog.removeFirst()
    }

    private fun captureSnapshot() {
        Thread({
            val filename = try {
                val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
                val directory = getExternalFilesDir("debug_glitches")
                    ?: throw IllegalStateException("External files directory is unavailable")
                directory.mkdirs()
                val file = File(directory, "glitch_$timestamp.txt")
                val dump = DumpUtils.dumpAll(this, "media.audio_flinger") ?: "AudioFlinger dump unavailable."
                val logs = runCatching {
                    ProcessBuilder("logcat", "-d", "-t", "400")
                        .redirectErrorStream(true)
                        .start()
                        .inputStream.bufferedReader().use { it.readText() }
                }.getOrElse { "logcat capture unavailable: ${it.message}" }
                file.writeText(buildString {
                    appendLine("TarnDSP heard-double-audio snapshot")
                    appendLine("timestamp=$timestamp")
                    appendLine("state=${currentStateForCapture()}")
                    appendLine("\n===== media.audio_flinger =====")
                    appendLine(dump)
                    appendLine("\n===== logcat -d -t 400 =====")
                    appendLine(logs)
                })
                file.name
            } catch (ex: Exception) {
                "capture failed: ${ex.message}"
            }
            runOnUiThread { Toast.makeText(this, filename, Toast.LENGTH_LONG).show() }
        }, "TarnDSP-Glitch-Capture").start()
    }

    private fun currentStateForCapture(): String {
        val submixActive = RootlessAudioProcessorService.liveSubmixActive
        return "running=${BaseAudioProcessorService.activeServices > 0}," +
            "submixActive=$submixActive," +
            "submixPolicy=${if (!submixActive) "OFF" else if (RootlessAudioProcessorService.liveSubmixPolicyMode) "LOOP_BACK" else "FALLBACK"}," +
            "submixSuspended=${RootlessAudioProcessorService.liveSubmixSuspended}," +
            "bypassed=${RootlessAudioProcessorService.liveBypassed}," +
            "idleGated=${RootlessAudioProcessorService.liveIdleGated}," +
            "sampleRate=${RootlessAudioProcessorService.liveSampleRate}," +
            "outputDevice=${RootlessAudioProcessorService.liveOutputDeviceName ?: routingObserver.currentDevice?.name ?: "unknown"}," +
            "conflict=${RootlessAudioProcessorService.liveAudioConflict?.key ?: "none"}"
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private data class DebugLabReading(
        val dumpAvailable: Boolean,
        val audio: DebugAudioSnapshot?,
        val display: DebugDisplayState,
    )

    private data class DebugDisplayState(
        val running: Boolean,
        val mode: String,
        val idle: String,
        val output: String,
        val shizukuReady: Boolean,
        val bypassed: Boolean,
        val sampleRate: Int,
        val serviceConflict: String?,
    )

    companion object {
        private const val COLOR_BACKGROUND = 0xFF10131B.toInt()
        private const val COLOR_CARD = 0xFF202431.toInt()
        private const val COLOR_TEXT = 0xFFF2F4F8.toInt()
        private const val COLOR_MUTED = 0xFFB4BBC8.toInt()
        private const val COLOR_ACCENT = 0xFFB9C9FF.toInt()
        private const val COLOR_BUTTON = 0xFF34415A.toInt()
        private const val COLOR_OK = 0xFF216A4B.toInt()
        private const val COLOR_ALERT = 0xFFB3261E.toInt()
    }
}

internal enum class DebugOutputRoute(val label: String) {
    PHYSICAL("physical"),
    REMOTE_SUBMIX("REMOTE_SUBMIX"),
    UNKNOWN("unknown"),
}

internal data class DebugAudioTrack(
    val pid: Int,
    val uid: Int,
    val sessionId: Int,
    val route: DebugOutputRoute,
    val gainDb: Float,
    val portMuted: Boolean,
    val internalMuted: Boolean,
    val hasOurMuteEffect: Boolean,
) {
    val isAudible: Boolean get() = !portMuted && !internalMuted && gainDb > -45f
    fun shortLabel() = "pid=$pid sid=$sessionId ${route.label}${if (isAudible) " audible" else " muted"}"
}

internal data class DebugAudioSnapshot(val tracks: List<DebugAudioTrack>)

internal object AudioFlingerDebugParser {
    private val activeTrackRegex = Regex(
        """^\s*(?:[A-Z0-9]+\s+)?\d+\s+yes\s+(\d+)\s*/\s*(\d+)\s+(\d+)\s+\d+\s+[A-Z]\s+0x[0-9a-fA-F]+\s+[0-9a-fA-F]+\s+[0-9a-fA-F]+\s+\d+\s+(\d+)\s+\d+\s+\d+\s+(-inf|-?\d+(?:\.\d+)?)\s+.*?\s+(true|false)\s+[0-9a-fA-F]+\s+\d+\s+\d+\s+[a-zA-Z]\s+\d+\*?\s+\d+\s+(?:true|false)\s+(true|false)"""
    )
    private val effectStateRegex = Regex("""^0*(\d+)\s+\d+\s+[yn]\s+[yn]\s+([yn])\s+[yn]$""")
    private val effectClientPidRegex = Regex("""^(\d+)\s+-?\d+\s+(?:yes|no)\s+(?:yes|no)\s+\d+\s+\d+$""")
    private val physicalDeviceRegex = Regex(
        """(?i)AUDIO_DEVICE_OUT_(?:SPEAKER|EARPIECE|BLUETOOTH|BLE|USB|WIRED|LINE|HDMI|SPDIF)|\b(?:A2DP|SPEAKER|USB|WIRED_HEADSET|WIRED_HEADPHONE|HEADPHONES|HDMI)\b"""
    )

    fun parse(dump: String, ownPid: Int, ownUid: Int): DebugAudioSnapshot {
        val sections = mutableListOf<List<String>>()
        var current: MutableList<String>? = null
        for (line in dump.lineSequence()) {
            when {
                line.startsWith("Output thread ") -> {
                    current?.let(sections::add)
                    current = mutableListOf(line)
                }
                line.startsWith("Input thread ") || line.startsWith("Global session refs") -> {
                    current?.let(sections::add)
                    current = null
                }
                current != null -> current.add(line)
            }
        }
        current?.let(sections::add)

        val tracks = mutableListOf<DebugAudioTrack>()
        sections.forEach { lines ->
            val route = classifyRoute(lines)
            val ownMuteSessions = parseOurMuteSessions(lines, ownPid)
            var inLocalLog = false
            for (line in lines) {
                if (line.trimStart().startsWith("Local log:")) {
                    inLocalLog = true
                    continue
                }
                if (inLocalLog) continue
                val match = activeTrackRegex.find(line) ?: continue
                val pid = match.groupValues[1].toIntOrNull() ?: continue
                val uid = match.groupValues[2].toIntOrNull() ?: continue
                val session = match.groupValues[3].toIntOrNull() ?: continue
                val streamType = match.groupValues[4].toIntOrNull() ?: continue
                if (streamType != 3 || uid < 10000 || session <= 0) continue
                val gain = if (match.groupValues[5].equals("-inf", true)) -120f else match.groupValues[5].toFloatOrNull() ?: 0f
                tracks += DebugAudioTrack(
                    pid = pid,
                    uid = uid,
                    sessionId = session,
                    route = route,
                    gainDb = gain,
                    portMuted = match.groupValues[6] == "true",
                    internalMuted = match.groupValues[7] == "true",
                    hasOurMuteEffect = uid != ownUid && session in ownMuteSessions,
                )
            }
        }
        return DebugAudioSnapshot(tracks)
    }

    private fun classifyRoute(lines: List<String>): DebugOutputRoute {
        val routeLines = lines.filter { line ->
            val lower = line.lowercase(Locale.ROOT)
            !lower.contains("supported") && !lower.contains("available") && !lower.contains("mask") &&
                (lower.contains("device") || lower.contains("route") || lower.contains("port") || lower.contains("mtype"))
        }
        if (lines.firstOrNull()?.contains("REMOTE_SUBMIX", ignoreCase = true) == true ||
            routeLines.any { it.contains("REMOTE_SUBMIX", ignoreCase = true) }
        ) return DebugOutputRoute.REMOTE_SUBMIX
        return if (routeLines.any { physicalDeviceRegex.containsMatchIn(it) }) {
            DebugOutputRoute.PHYSICAL
        } else {
            DebugOutputRoute.UNKNOWN
        }
    }

    private fun parseOurMuteSessions(lines: List<String>, ownPid: Int): Set<Int> {
        val sessions = mutableSetOf<Int>()
        var effectSession = -1
        var effectEnabled = false
        var effectName: String? = null
        val clientPids = mutableSetOf<Int>()

        fun flush() {
            val name = effectName?.lowercase(Locale.ROOT).orEmpty()
            val isMuteType = name.contains("dynamics processing") || name.contains("dynamicsprocessing") || name == "volume"
            if (effectSession > 0 && effectEnabled && isMuteType && ownPid in clientPids) sessions += effectSession
            effectSession = -1
            effectEnabled = false
            effectName = null
            clientPids.clear()
        }

        for (line in lines) {
            if (line.trimStart().startsWith("Local log:")) break
            val trimmed = line.trim()
            if (trimmed.startsWith("Effect ID ")) {
                flush()
                continue
            }
            val state = effectStateRegex.find(trimmed)
            if (state != null) {
                effectSession = state.groupValues[1].toIntOrNull() ?: -1
                effectEnabled = state.groupValues[2] == "y"
                continue
            }
            if (trimmed.startsWith("- name: ")) {
                effectName = trimmed.removePrefix("- name: ").trim()
                continue
            }
            effectClientPidRegex.find(trimmed)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let(clientPids::add)
        }
        flush()
        return sessions
    }
}
