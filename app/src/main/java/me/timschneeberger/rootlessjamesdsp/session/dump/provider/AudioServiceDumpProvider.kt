package me.timschneeberger.rootlessjamesdsp.session.dump.provider

import android.content.Context
import me.timschneeberger.rootlessjamesdsp.model.AudioSessionDumpEntry
import me.timschneeberger.rootlessjamesdsp.session.dump.data.AudioServiceDump
import me.timschneeberger.rootlessjamesdsp.session.dump.data.ISessionInfoDump
import me.timschneeberger.rootlessjamesdsp.session.dump.utils.AudioFlingerServiceDumpUtils
import me.timschneeberger.rootlessjamesdsp.session.dump.utils.DumpUtils
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.getPackageNameFromUid
import timber.log.Timber

class AudioServiceDumpProvider : ISessionDumpProvider {

    override fun dump(context: Context): ISessionInfoDump? {
        val dump = DumpUtils.dumpAll(context, TARGET_SERVICE)
        dump ?: return null

        return process(context, dump)
    }

    private fun process(context: Context, dump: String): ISessionInfoDump {
        val sessions = hashMapOf<Int, AudioSessionDumpEntry>()

        var matches = playbackConfRegex31.findAll(dump).toList()
        var needsAudioFlingerFallback = false
        if (matches.isEmpty()) {
            matches = playbackConfRegex30.findAll(dump).toList()
            needsAudioFlingerFallback = true
        }
        if (matches.isEmpty()) {
            matches = playbackConfRegex29.findAll(dump).toList()
            needsAudioFlingerFallback = true
        }

        // Only dump media.audio_flinger if sessionId wasn't already present (API 29/30)
        val sidPidLookupMap = mutableMapOf<Int /* pid */, Int /* sid */>()
        if (needsAudioFlingerFallback && matches.isNotEmpty()) {
            val globalSessionRefs = AudioFlingerServiceDumpUtils.dump(context)
            globalSessionRefs?.forEach {
                sidPidLookupMap[it.pid] = it.sid
            }
        }

        matches.forEach next@ {
            try {
                // Skip inactive/paused/stopped/idle tracks when state is present (Android 12+)
                val line = it.value
                if (line.contains("state:") && !line.contains("state:started")) {
                    return@next
                }

                var uid: Int? = null
                var pid: Int? = null
                var usage: String? = null
                var content = "CONTENT_TYPE_UNKNOWN"
                try{
                    uid = it.groups[1]?.value?.toInt()
                    pid = it.groups[2]?.value?.toInt()
                    usage = it.groups[3]?.value
                    content = it.groups[4]?.value ?: "CONTENT_TYPE_UNKNOWN"
                }
                catch(ex: IndexOutOfBoundsException)
                {
                    Timber.e(ex)
                }

                if(pid == null || uid == null || usage == null)
                {
                    Timber.e("Failed to parse match for p/uid: $pid/$uid (usage=$usage)")
                    return@next
                }

                var sid = try {
                    it.groups[5]?.value?.toInt()
                }
                catch(ex: Exception) {
                    null
                }
                if((sid == null || sid == 0) && sidPidLookupMap.contains(pid))
                {
                    // Fallback to SID/PID table from AudioFlinger
                    sid = sidPidLookupMap[pid]
                }

                if(sid == null || sid <= 0)
                {
                    return@next
                }

                val pkg = context.getPackageNameFromUid(uid) ?: uid.toString()
                sessions[sid] = AudioSessionDumpEntry(uid, pkg, usage, content)
            } catch (ex: NumberFormatException) {
                Timber.e("Failed to parse match")
                Timber.e(ex)
            }
        }

        Timber.d("Dump processed")
        return AudioServiceDump(sessions)
    }

    override fun dumpString(context: Context): String {
        val dump = DumpUtils.dumpAll(context, TARGET_SERVICE)
        val sb = StringBuilder("=====> $TARGET_SERVICE raw dump\n")
        sb.append(dump)
        sb.append("\n\n")
        sb.append("=====> $TARGET_SERVICE processed dump\n")
        sb.append(process(context, dump ?: ""))
        sb.append("\n\n")
        sb.append(AudioFlingerServiceDumpUtils.dumpString(context))

        return sb.toString()
    }

    companion object {
        const val TARGET_SERVICE = "audio"

        // Pre-compiled regexes (avoids recompilation on every poll)
        private val playbackConfRegex29 = """ID:\d+.*u/pid:(\d+)/(\d+).*usage=(\w+).*content=(\w+)""".toRegex()
        private val playbackConfRegex30 = """AudioPlaybackConfiguration.*u/pid:(\d+)/(\d+).*usage=(\w+).*content=(\w+)""".toRegex()
        private val playbackConfRegex31 = """AudioPlaybackConfiguration.*u/pid:(\d+)/(\d+).*usage=(\w+).*content=(\w+).*sessionId:(\d+)""".toRegex()
    }
}
