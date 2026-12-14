package me.timschneeberger.rootlessjamesdsp.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.service.BaseAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.service.RootlessAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.service.ShizukuSubmixClient
import me.timschneeberger.rootlessjamesdsp.session.dump.utils.DumpUtils
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.EngineUtils
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DebugControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_CONTROL) return

        when (intent.getStringExtra(EXTRA_CMD)?.lowercase(Locale.ROOT)) {
            "status" -> logStatus(context)
            "power_on" -> powerOn(context)
            "power_off" -> with(EngineUtils) { context.toggleEnginePower(false) }
            "toggle_bypass" -> context.sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_TOGGLE_BYPASS))
            "set_pref" -> setPreference(context, intent)
            "force_audit" -> {
                val accepted = RootlessAudioProcessorService.debugForceAudioStreamAudit()
                Log.i(TAG, "force_audit accepted=$accepted")
            }
            "dump_snapshot" -> saveSnapshot(context, intent.getStringExtra(EXTRA_TAG).orEmpty())
            else -> Log.w(TAG, "ignored control with missing or unknown cmd")
        }
    }

    private fun powerOn(context: Context) {
        val preferences = Preferences(context).App()
        if (preferences.get<Boolean>(R.string.key_shizuku_submix_mode) && ShizukuSubmixClient.isShizukuReady()) {
            RootlessAudioProcessorService.startSubmix(context)
        } else {
            with(EngineUtils) { context.toggleEnginePower(true) }
        }
    }

    private fun setPreference(context: Context, intent: Intent) {
        val requestedKey = intent.getStringExtra(EXTRA_KEY)?.trim().orEmpty()
        if (requestedKey.isEmpty() || !intent.hasExtra(EXTRA_BOOL_VAL)) {
            Log.w(TAG, "set_pref rejected: key and bool_val are required")
            return
        }

        val name = requestedKey.removePrefix("key_")
        val keyName = when (name) {
            "submix" -> "shizuku_submix_mode"
            "suspend" -> "powersave_suspend"
            "bypass_games" -> "audioformat_bypass_games"
            "bypass_speaker" -> "audioformat_bypass_speaker"
            else -> name
        }
        val keyRes = context.resources.getIdentifier("key_$keyName", "string", context.packageName)
        val boolDefault = context.resources.getIdentifier("default_$keyName", "bool", context.packageName)
        if (keyRes == 0 || boolDefault == 0) {
            Log.w(TAG, "set_pref rejected: '$requestedKey' is not a known boolean preference")
            return
        }

        val newValue = intent.getBooleanExtra(EXTRA_BOOL_VAL, false)
        val preferences = Preferences(context).App()
        val wasRunning = BaseAudioProcessorService.activeServices > 0
        preferences.set(keyRes, newValue)
        context.sendLocalBroadcast(Intent(Constants.ACTION_PREFERENCES_UPDATED))
        Log.i(TAG, "set_pref key=$keyName value=$newValue")

        if (keyName == "shizuku_submix_mode" && wasRunning) {
            RootlessAudioProcessorService.stop(context)
            if (newValue && ShizukuSubmixClient.isShizukuReady()) {
                Handler(Looper.getMainLooper()).postDelayed({
                    RootlessAudioProcessorService.startSubmix(context.applicationContext)
                }, RESTART_DELAY_MS)
            }
        }
    }

    private fun logStatus(context: Context) {
        val preferences = Preferences(context).App()
        val running = BaseAudioProcessorService.activeServices > 0
        val submixActive = RootlessAudioProcessorService.liveSubmixActive
        val submixPolicy = when {
            !submixActive -> "OFF"
            RootlessAudioProcessorService.liveSubmixPolicyMode -> "LOOP_BACK"
            else -> "FALLBACK"
        }
        val json = JSONObject()
            .put("running", running)
            .put("submixActive", submixActive)
            .put("submixPolicy", submixPolicy)
            .put("submixSuspended", RootlessAudioProcessorService.liveSubmixSuspended)
            .put("bypassed", RootlessAudioProcessorService.liveBypassed)
            .put("idleGated", RootlessAudioProcessorService.liveIdleGated)
            .put("sampleRate", RootlessAudioProcessorService.liveSampleRate)
            .put("outputDevice", RootlessAudioProcessorService.liveOutputDeviceName ?: "system route")
            .put("conflict", RootlessAudioProcessorService.liveAudioConflict != null)
            .put("prefSubmix", preferences.get<Boolean>(R.string.key_shizuku_submix_mode))
            .put("prefSuspendOnIdle", preferences.get<Boolean>(R.string.key_powersave_suspend))
            .put("prefBypassGames", preferences.get<Boolean>(R.string.key_audioformat_bypass_games))
            .put("prefBypassSpeaker", preferences.get<Boolean>(R.string.key_audioformat_bypass_speaker))
            .put("shizukuReady", ShizukuSubmixClient.isShizukuReady())
        Log.i(TAG, json.toString())
    }

    private fun saveSnapshot(context: Context, tag: String) {
        val pending = goAsync()
        Thread({
            try {
                val timestamp = TIMESTAMP.format(Date())
                val dir = context.getExternalFilesDir("debug_glitches")
                    ?: throw IllegalStateException("External files directory is unavailable")
                dir.mkdirs()
                val safeTag = tag.replace(Regex("[^A-Za-z0-9._-]"), "_").take(64).ifBlank { "manual" }
                val file = File(dir, "snapshot_${timestamp}_$safeTag.txt")
                val dump = DumpUtils.dumpAll(context, "media.audio_flinger") ?: "AudioFlinger dump unavailable (DUMP permission may be missing)."
                val body = buildString {
                    appendLine("TarnDSP debug snapshot")
                    appendLine("timestamp=$timestamp")
                    appendLine("tag=$tag")
                    appendLine("state=${statusJson(context)}")
                    appendLine()
                    appendLine("===== media.audio_flinger =====")
                    appendLine(dump)
                }
                file.writeText(body)
                Log.i(TAG, "dump_snapshot saved=${file.absolutePath}")
            } catch (ex: Exception) {
                Log.e(TAG, "dump_snapshot failed: ${ex.message}")
            } finally {
                pending.finish()
            }
        }, "TarnDSP-Debug-Snapshot").start()
    }

    private fun statusJson(context: Context): String {
        val preferences = Preferences(context).App()
        val submixActive = RootlessAudioProcessorService.liveSubmixActive
        return JSONObject()
            .put("running", BaseAudioProcessorService.activeServices > 0)
            .put("submixActive", submixActive)
            .put("submixPolicy", when {
                !submixActive -> "OFF"
                RootlessAudioProcessorService.liveSubmixPolicyMode -> "LOOP_BACK"
                else -> "FALLBACK"
            })
            .put("submixSuspended", RootlessAudioProcessorService.liveSubmixSuspended)
            .put("bypassed", RootlessAudioProcessorService.liveBypassed)
            .put("idleGated", RootlessAudioProcessorService.liveIdleGated)
            .put("sampleRate", RootlessAudioProcessorService.liveSampleRate)
            .put("outputDevice", RootlessAudioProcessorService.liveOutputDeviceName ?: "system route")
            .put("conflict", RootlessAudioProcessorService.liveAudioConflict != null)
            .put("prefSubmix", preferences.get<Boolean>(R.string.key_shizuku_submix_mode))
            .put("prefSuspendOnIdle", preferences.get<Boolean>(R.string.key_powersave_suspend))
            .put("prefBypassGames", preferences.get<Boolean>(R.string.key_audioformat_bypass_games))
            .put("prefBypassSpeaker", preferences.get<Boolean>(R.string.key_audioformat_bypass_speaker))
            .put("shizukuReady", ShizukuSubmixClient.isShizukuReady())
            .toString()
    }

    companion object {
        const val ACTION_CONTROL = "com.sphelos.tarndsp.debug.CONTROL"
        private const val TAG = "TarnDebug"
        private const val EXTRA_CMD = "cmd"
        private const val EXTRA_KEY = "key"
        private const val EXTRA_BOOL_VAL = "bool_val"
        private const val EXTRA_TAG = "tag"
        private const val RESTART_DELAY_MS = 450L
        private val TIMESTAMP = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
    }
}
