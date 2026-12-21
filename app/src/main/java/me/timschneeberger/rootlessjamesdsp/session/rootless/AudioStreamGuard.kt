package me.timschneeberger.rootlessjamesdsp.session.rootless

import android.content.Context
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.session.dump.utils.DumpUtils
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.getAppNameFromUid
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Conservative, strictly event-driven audio stream guard & duplicate-effect detector.
 *
 * Never runs a background timer loop. Only inspects `media.audio_flinger` after real state
 * transitions (capture start, Speaker <-> Bluetooth routing change, or active session set change)
 * with a hard 3-second cooldown so idle CPU / battery impact is 0%.
 */
class AudioStreamGuard(
    private val context: Context,
    private val scope: CoroutineScope,
    private val isActiveCheck: () -> Boolean,
    private val isUidCapturedCheck: (uid: Int) -> Boolean,
    private val reattachMuteEffect: (sid: Int, uid: Int, pkgName: String) -> Boolean,
    private val onConflictChanged: (AudioConflict?) -> Unit,
) {
    data class AudioConflict(
        val key: String,
        val title: String,
        val message: String,
    )

    private var scheduledJob: Job? = null
    private val auditRunning = AtomicBoolean(false)
    @Volatile
    private var lastAuditMs: Long = 0L
    @Volatile
    private var routingEpoch: Int = 0
    @Volatile
    private var pendingRoutingAudit: Boolean = false
    private val healedSessionsThisEpoch = HashSet<Int>()

    /**
     * Schedule a single debounced audit after a meaningful state switch.
     * Passing [resetHealEpoch] = true (e.g. on Bluetooth/output routing change) allows one fresh
     * auto-reattach attempt per active session.
     */
    fun scheduleAudit(reason: String, delayMs: Long = 600L, resetHealEpoch: Boolean = false) {
        if (resetHealEpoch) {
            synchronized(healedSessionsThisEpoch) {
                routingEpoch++
                healedSessionsThisEpoch.clear()
            }
        }
        if (!isActiveCheck()) {
            // If a routing switch happened while idle/paused (e.g. BT reconnect before Play),
            // remember to run one fresh audit as soon as playback resumes.
            if (resetHealEpoch) {
                pendingRoutingAudit = true
            }
            return
        }
        if (resetHealEpoch) {
            pendingRoutingAudit = false
        }
        scheduledJob?.cancel()
        scheduledJob = scope.launch(Dispatchers.IO) {
            delay(delayMs)
            runAuditIfAllowed(reason, forceBypassCooldown = resetHealEpoch)
        }
    }

    /**
     * Called when AudioPlaybackCallback observes active media playback or processor wakes from idle.
     * Respects the 3s cooldown normally, or bypasses it once if a routing change happened while idle.
     */
    fun onMediaPlaybackActive(reason: String = "playback_active") {
        val bypass = pendingRoutingAudit
        if (bypass) {
            pendingRoutingAudit = false
        }
        scheduleAudit(reason, delayMs = if (bypass) 500L else 700L, resetHealEpoch = bypass)
    }

    fun clear() {
        scheduledJob?.cancel()
        scheduledJob = null
        pendingRoutingAudit = false
        synchronized(healedSessionsThisEpoch) {
            healedSessionsThisEpoch.clear()
        }
        onConflictChanged(null)
    }

    private suspend fun runAuditIfAllowed(reason: String, forceBypassCooldown: Boolean) {
        if (!isActiveCheck()) {
            onConflictChanged(null)
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!forceBypassCooldown && (now - lastAuditMs) < MIN_AUDIT_COOLDOWN_MS) {
            return
        }
        if (!auditRunning.compareAndSet(false, true)) return

        try {
            lastAuditMs = SystemClock.elapsedRealtime()
            val dump = DumpUtils.dumpAll(
                context,
                "media.audio_flinger",
                timeoutMs = DUMP_TIMEOUT_MS,
                maxBytes = DUMP_MAX_BYTES,
            )
            if (dump.isNullOrBlank()) return

            val parsed = parseAudioFlingerDump(dump, Process.myUid(), Process.myPid())
            if (parsed.activeOtherTracks.isEmpty()) {
                // Slow BT/LDAC negotiation can leave tracks briefly inactive at 650ms; do one
                // single follow-up check on routing transitions before clearing.
                if (forceBypassCooldown) {
                    delay(1200L)
                    if (!isActiveCheck()) return
                    val retryDump = DumpUtils.dumpAll(
                        context,
                        "media.audio_flinger",
                        timeoutMs = DUMP_TIMEOUT_MS,
                        maxBytes = DUMP_MAX_BYTES,
                    )
                    if (!retryDump.isNullOrBlank()) {
                        val retryParsed = parseAudioFlingerDump(retryDump, Process.myUid(), Process.myPid())
                        if (retryParsed.activeOtherTracks.isNotEmpty()) {
                            handleParsedTracks(reason, retryParsed)
                            return
                        }
                    }
                }
                onConflictChanged(null)
                return
            }

            handleParsedTracks(reason, parsed)
        } catch (ex: Throwable) {
            Timber.w(ex, "AudioStreamGuard[$reason] failed safely")
        } finally {
            auditRunning.set(false)
        }
    }

    private suspend fun handleParsedTracks(reason: String, parsed: ParsedDump) {
            // 1. Check for unmuted duplicate streams among captured apps
            var healedAny = false
            var unmutedConflict: TrackInfo? = null
            for (track in parsed.activeOtherTracks) {
                if (!isUidCapturedCheck(track.uid)) continue
                val effects = parsed.effectsBySession[track.sid].orEmpty()
                val hasOurMute = effects.any { it.isOurMuteEffect }
                if (!hasOurMute && !track.portMuted && !track.internalMuted && track.gainDb > -45f) {
                    val alreadyHealed = synchronized(healedSessionsThisEpoch) {
                        !healedSessionsThisEpoch.add(track.sid)
                    }
                    if (!alreadyHealed) {
                        val pkg = context.packageManager.getNameForUid(track.uid) ?: track.uid.toString()
                        Timber.w("AudioStreamGuard[$reason]: unmuted stream sid=${track.sid} uid=${track.uid} ($pkg) — re-attaching mute effect")
                        if (reattachMuteEffect(track.sid, track.uid, pkg)) {
                            healedAny = true
                        } else if (unmutedConflict == null) {
                            unmutedConflict = track
                        }
                    } else if (unmutedConflict == null) {
                        unmutedConflict = track
                    }
                }
            }

            // If we just healed a session on a routing transition, run ONE follow-up verification
            // 850 ms later to confirm AudioFlinger kept our mute effect alive.
            if (healedAny) {
                delay(850L)
                if (!isActiveCheck()) return
                val verifyDump = DumpUtils.dumpAll(
                    context,
                    "media.audio_flinger",
                    timeoutMs = DUMP_TIMEOUT_MS,
                    maxBytes = DUMP_MAX_BYTES,
                )
                if (!verifyDump.isNullOrBlank()) {
                    val verified = parseAudioFlingerDump(verifyDump, Process.myUid(), Process.myPid())
                    evaluateAndPublishConflicts(verified)
                    return
                }
            }

            evaluateAndPublishConflicts(parsed, prefoundUnmuted = unmutedConflict)
    }

    private fun evaluateAndPublishConflicts(
        parsed: ParsedDump,
        prefoundUnmuted: TrackInfo? = null,
    ) {
        // Priority 1: Check for third-party / player-owned audio effects on captured sessions
        // (e.g., Namida's Loudness Enhancer, Wavelet, Poweramp EQ)
        for (track in parsed.activeOtherTracks) {
            if (!isUidCapturedCheck(track.uid)) continue
            val effects = parsed.effectsBySession[track.sid].orEmpty()
            val foreignFx = effects.firstOrNull { it.isConflictingForeignEffect }
            if (foreignFx != null) {
                val appLabel = context.getAppNameFromUid(track.uid)
                    ?: context.packageManager.getNameForUid(track.uid)
                    ?: "Another app"
                onConflictChanged(
                    AudioConflict(
                        key = "dupe_fx|${track.uid}|${foreignFx.name}",
                        title = context.getString(R.string.conflict_dupe_fx_title),
                        message = context.getString(R.string.conflict_dupe_fx_body, appLabel, foreignFx.name),
                    )
                )
                return
            }
        }

        // Priority 2: Captured stream STILL playing unmuted after auto-heal
        val stillUnmuted = prefoundUnmuted ?: parsed.activeOtherTracks.firstOrNull { track ->
            if (!isUidCapturedCheck(track.uid)) return@firstOrNull false
            val effects = parsed.effectsBySession[track.sid].orEmpty()
            val hasOurMute = effects.any { it.isOurMuteEffect }
            !hasOurMute && !track.portMuted && !track.internalMuted && track.gainDb > -45f
        }
        if (stillUnmuted != null) {
            val appLabel = context.getAppNameFromUid(stillUnmuted.uid)
                ?: context.packageManager.getNameForUid(stillUnmuted.uid)
                ?: "Another app"
            onConflictChanged(
                AudioConflict(
                    key = "unmuted|${stillUnmuted.uid}|${stillUnmuted.sid}",
                    title = context.getString(R.string.conflict_unmuted_stream_title),
                    message = context.getString(R.string.conflict_unmuted_stream_body, appLabel),
                )
            )
            return
        }

        onConflictChanged(null)
    }

    private data class TrackInfo(
        val pid: Int,
        val uid: Int,
        val sid: Int,
        val gainDb: Float,
        val portMuted: Boolean,
        val internalMuted: Boolean,
    )

    private data class EffectInfo(
        val sessionId: Int,
        val name: String,
        val enabled: Boolean,
        val clientPids: Set<Int>,
        val isOurMuteEffect: Boolean,
        val isConflictingForeignEffect: Boolean,
    )

    private data class ParsedDump(
        val activeOtherTracks: List<TrackInfo>,
        val effectsBySession: Map<Int, List<EffectInfo>>,
    )

    private fun parseAudioFlingerDump(dump: String, myUid: Int, myPid: Int): ParsedDump {
        val activeTracks = mutableListOf<TrackInfo>()
        val effectsBySession = hashMapOf<Int, MutableList<EffectInfo>>()

        var inOutputThread = false
        var inLocalLog = false
        var currentEffectSid = -1
        var currentEffectEnabled = false
        var currentEffectSuspended = false
        var currentEffectName: String? = null
        val currentClientPids = hashSetOf<Int>()

        fun flushCurrentEffect() {
            val name = currentEffectName
            if (currentEffectSid > 0 && name != null && currentEffectEnabled && !currentEffectSuspended) {
                val lower = name.lowercase()
                val ownedByUs = myPid in currentClientPids
                val isMuteType = lower.contains("dynamics processing") ||
                    lower.contains("dynamicsprocessing") ||
                    lower == "volume"
                val isOurMute = ownedByUs && isMuteType
                val isHarmlessSystem = HARMLESS_SYSTEM_EFFECTS.any { lower.contains(it) }
                val isForeignConflict = !ownedByUs && !isHarmlessSystem &&
                    CONFLICTING_EFFECT_KEYWORDS.any { lower.contains(it) }

                effectsBySession.getOrPut(currentEffectSid) { mutableListOf() }.add(
                    EffectInfo(
                        sessionId = currentEffectSid,
                        name = name,
                        enabled = currentEffectEnabled,
                        clientPids = currentClientPids.toSet(),
                        isOurMuteEffect = isOurMute,
                        isConflictingForeignEffect = isForeignConflict,
                    )
                )
            }
            currentEffectSid = -1
            currentEffectEnabled = false
            currentEffectSuspended = false
            currentEffectName = null
            currentClientPids.clear()
        }

        for (rawLine in dump.lineSequence()) {
            val line = rawLine.trimEnd()
            if (line.startsWith("Output thread ")) {
                flushCurrentEffect()
                inOutputThread = true
                inLocalLog = false
                continue
            }
            if (line.startsWith("Input thread ") || line.startsWith("Global session refs")) {
                flushCurrentEffect()
                inOutputThread = false
                inLocalLog = false
                continue
            }
            if (!inOutputThread) continue
            if (line.trimStart().startsWith("Local log:")) {
                flushCurrentEffect()
                inLocalLog = true
                continue
            }
            if (inLocalLog) continue

            // Parse active playback tracks on this Output thread
            val trackMatch = ACTIVE_TRACK_REGEX.find(line)
            if (trackMatch != null) {
                val pid = trackMatch.groupValues[1].toIntOrNull() ?: continue
                val uid = trackMatch.groupValues[2].toIntOrNull() ?: continue
                val sid = trackMatch.groupValues[3].toIntOrNull() ?: continue
                val streamType = trackMatch.groupValues[4].toIntOrNull() ?: -1
                val gainStr = trackMatch.groupValues[5]
                val portMuted = trackMatch.groupValues[6] == "true"
                val internalMuted = trackMatch.groupValues[7] == "true"
                // Stream 3 = STREAM_MUSIC (media)
                if (uid != myUid && uid >= 10000 && sid > 0 && streamType == 3) {
                    val gainDb = if (gainStr.equals("-inf", ignoreCase = true)) -120f else gainStr.toFloatOrNull() ?: 0f
                    activeTracks.add(TrackInfo(pid, uid, sid, gainDb, portMuted, internalMuted))
                }
                continue
            }

            // Parse effect blocks attached to sessions on this Output thread
            val trimmed = line.trim()
            if (trimmed.startsWith("Effect ID ")) {
                flushCurrentEffect()
                continue
            }
            val sessionStateMatch = EFFECT_STATE_REGEX.find(trimmed)
            if (sessionStateMatch != null) {
                currentEffectSid = sessionStateMatch.groupValues[1].toIntOrNull() ?: -1
                currentEffectEnabled = sessionStateMatch.groupValues[2] == "y"
                currentEffectSuspended = sessionStateMatch.groupValues[3] == "y"
                continue
            }
            if (trimmed.startsWith("- name: ")) {
                currentEffectName = trimmed.removePrefix("- name: ").trim()
                continue
            }
            val clientPidMatch = EFFECT_CLIENT_PID_REGEX.find(trimmed)
            if (clientPidMatch != null) {
                clientPidMatch.groupValues[1].toIntOrNull()?.let { currentClientPids.add(it) }
            }
        }
        flushCurrentEffect()

        return ParsedDump(activeTracks, effectsBySession)
    }

    companion object {
        private const val MIN_AUDIT_COOLDOWN_MS = 3000L
        private const val DUMP_TIMEOUT_MS = 2500L
        private const val DUMP_MAX_BYTES = 512 * 1024

        // Matches active AudioFlinger mixer tracks, e.g.:
        //   1390    yes   18201/  10420    7097    1639 A  0x000 00000005 00000003  48000  3   1  0    -6 ... -6  false ... false  818.08 t
        private val ACTIVE_TRACK_REGEX = Regex(
            """^\s*(?:[A-Z0-9]+\s+)?\d+\s+yes\s+(\d+)\s*/\s*(\d+)\s+(\d+)\s+\d+\s+[A-Z]\s+0x[0-9a-fA-F]+\s+[0-9a-fA-F]+\s+[0-9a-fA-F]+\s+\d+\s+(\d+)\s+\d+\s+\d+\s+(-inf|-?\d+(?:\.\d+)?)\s+.*?\s+(true|false)\s+[0-9a-fA-F]+\s+\d+\s+\d+\s+[a-zA-Z]\s+\d+\*?\s+\d+\s+(?:true|false)\s+(true|false)"""
        )

        // Matches: 07097   003   y          n        y       n  (Session State Reg Int Enabled Suspended)
        private val EFFECT_STATE_REGEX = Regex("""^0*(\d+)\s+\d+\s+[yn]\s+[yn]\s+([yn])\s+([yn])$""")

        // Matches client PID row inside "1 Clients: ...": "18201  0  yes  yes  0  0"
        private val EFFECT_CLIENT_PID_REGEX = Regex("""^(\d+)\s+-?\d+\s+(?:yes|no)\s+(?:yes|no)\s+\d+\s+\d+$""")

        private val HARMLESS_SYSTEM_EFFECTS = listOf(
            "volume listener",
            "music listener",
            "misound",
            "dap_offload",
            "dirac",
            "spatializer",
            "downmix",
            "visualizer",
        )

        private val CONFLICTING_EFFECT_KEYWORDS = listOf(
            "loudness enhancer",
            "equalizer",
            "bass boost",
            "virtualizer",
            "dynamics processing",
            "dynamicsprocessing",
            "reverb",
            "jamesdsp",
            "viper",
            "wavelet",
        )
    }
}
