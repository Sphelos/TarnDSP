package me.timschneeberger.rootlessjamesdsp.utils

import android.app.Activity
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

/**
 * Privacy-first, zero-SDK opt-in crash reporter for TarnDSP.
 *
 * - Strictly OFF by default (auto-send and device/setup info are separate opt-in toggles).
 * - Captures uncaught Java/Kotlin exceptions AND Android 11+ native C/C++ tombstones
 *   (ApplicationExitInfo.REASON_CRASH_NATIVE) with zero extra native libraries.
 * - Scrubs emails, IPs, file paths, and tokens client-side BEFORE saving or uploading.
 * - Solves a lightweight 16-bit SHA-256 Proof-of-Work (~25 ms on background thread)
 *   required by the Cloudflare edge crash collector to block spam floods.
 */
object CrashReportManager {

    private const val PENDING_DIR = "pending_crashes"
    private const val MAX_PENDING_FILES = 5
    private const val MAX_PENDING_AGE_MS = 7L * 24L * 3600L * 1000L
    private const val MAX_TRACE_CHARS = 11_000
    private const val CLIENT_HEADER_VALUE = "tarndsp-v1"
    private const val POW_ZERO_BYTES = 2 // 16 leading zero bits
    const val DEFAULT_WORKER_BASE_URL = "https://tarndsp-crash.sphelos.workers.dev"

    fun workerBaseUrl(crashReportUrl: String = BuildConfig.CRASH_REPORT_URL): String {
        val normalized = crashReportUrl.trim().trimEnd('/')
        return if (normalized.startsWith("https://") && normalized.endsWith("/v1/crash")) {
            normalized.removeSuffix("/v1/crash")
        } else {
            DEFAULT_WORKER_BASE_URL
        }
    }

    private val EMAIL_RE = Regex("[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}")
    private val BT_MAC_RE = Regex("\\b(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}\\b")
    private val IPV6_RE = Regex("(?<![A-Za-z0-9_:])(?:(?:(?:[0-9A-Fa-f]{1,4}:){1,4}:|::(?:[fF]{4}(?::0{1,4})?:)?)(?:\\d{1,3}\\.){3}\\d{1,3}|(?:[0-9A-Fa-f]{1,4}:){7}[0-9A-Fa-f]{1,4}|(?:[0-9A-Fa-f]{1,4}:){1,6}:[0-9A-Fa-f]{1,4}|(?:[0-9A-Fa-f]{1,4}:){1,5}(?::[0-9A-Fa-f]{1,4}){1,2}|(?:[0-9A-Fa-f]{1,4}:){1,4}(?::[0-9A-Fa-f]{1,4}){1,3}|(?:[0-9A-Fa-f]{1,4}:){1,3}(?::[0-9A-Fa-f]{1,4}){1,4}|(?:[0-9A-Fa-f]{1,4}:){1,2}(?::[0-9A-Fa-f]{1,4}){1,5}|[0-9A-Fa-f]{1,4}:(?::[0-9A-Fa-f]{1,4}){1,6}|:(?::[0-9A-Fa-f]{1,4}){1,7}|(?:[0-9A-Fa-f]{1,4}:){1,7}:)(?![A-Za-z0-9_:])")
    private val IPV4_RE = Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b")
    private val PATH_RE = Regex("/(?:home|Users|storage/emulated/\\d+|sdcard|data/(?:user/\\d+|data))/[^\\s:,)\"']+")
    private val SECRET_RE = Regex("(?i)\\b(?:bearer|token|secret|apikey|api_key|password)\\s*[:=]\\s*[^\\s,;\"']+")
    private val BEARER_RE = Regex("(?i)\\bBearer\\s+[A-Za-z0-9._\\-~+/]+=*")
    private val TOKEN_RE = Regex("\\b(?:gh[po]|github_pat)_[A-Za-z0-9_]+\\b")

    @Volatile
    private var installed = false

    fun isEnabled(context: Context): Boolean {
        return Preferences(context.applicationContext).App()
            .get<Boolean>(R.string.key_share_crash_reports)
    }

    fun isDeviceInfoEnabled(context: Context): Boolean {
        return Preferences(context.applicationContext).App()
            .get<Boolean>(R.string.key_crash_report_include_device)
    }

    fun install(context: Context) {
        if (installed) return
        installed = true
        val appCtx = context.applicationContext

        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                if (isEnabled(appCtx)) {
                    saveJavaCrash(appCtx, throwable)
                }
            } catch (_: Throwable) {
                // Never interfere with crash teardown
            }
            prevHandler?.uncaughtException(thread, throwable)
        }

        // Background check for native crashes & upload of queued reports
        if (isEnabled(appCtx)) {
            triggerBackgroundFlush(appCtx)
        }
    }

    fun triggerBackgroundFlush(context: Context) {
        val appCtx = context.applicationContext
        if (!isEnabled(appCtx)) return
        val endpoint = BuildConfig.CRASH_REPORT_URL.trim()
        if (!endpoint.startsWith("https://")) return

        Thread({
            try {
                collectNativeExitCrashes(appCtx)
                flushPendingReports(appCtx, endpoint)
            } catch (t: Throwable) {
                Timber.d(t, "CrashReportManager background flush skipped")
            }
        }, "TarnDSP-CrashFlush").apply {
            priority = Thread.MIN_PRIORITY
            isDaemon = true
            start()
        }
    }

    fun buildSamplePreview(context: Context, includeDevice: Boolean): String {
        val obj = buildPayloadJson(
            context = context.applicationContext,
            crashType = "java",
            exception = "java.lang.IllegalStateException: Example audio buffer state",
            stackTrace = "at me.timschneeberger.rootlessjamesdsp.service.RootlessAudioProcessorService.startRecording(RootlessAudioProcessorService.kt:769)\n" +
                "at java.lang.Thread.run(Thread.java:1012)",
            includeDevice = includeDevice,
        )
        return obj.toString(2)
    }

    fun showFirstRunPromptIfNeeded(activity: Activity) {
        val prefsVar = Preferences(activity.applicationContext).Var()
        if (prefsVar.get<Boolean>(R.string.key_crash_report_prompt_shown)) return

        val prefsApp = Preferences(activity.applicationContext).App()
        val density = activity.resources.displayMetrics.density
        val padH = (24 * density).toInt()
        val padTop = (12 * density).toInt()
        val gap = (8 * density).toInt()

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padTop, padH, 0)
        }

        val intro = TextView(activity).apply {
            text = activity.getString(R.string.crash_prompt_body)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
        }
        container.addView(intro)

        val chkAutoSend = MaterialCheckBox(activity).apply {
            text = activity.getString(R.string.privacy_share_crash_reports)
            isChecked = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = gap * 2 }
        }
        val chkDeviceInfo = MaterialCheckBox(activity).apply {
            text = activity.getString(R.string.privacy_crash_include_device)
            isChecked = false
            isEnabled = false
            alpha = 0.55f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = gap }
        }
        val deviceHint = TextView(activity).apply {
            text = activity.getString(R.string.privacy_crash_include_device_off)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
            alpha = 0.75f
            setPadding((32 * density).toInt(), 0, 0, 0)
        }

        chkAutoSend.setOnCheckedChangeListener { _, checked ->
            chkDeviceInfo.isEnabled = checked
            chkDeviceInfo.alpha = if (checked) 1f else 0.55f
            if (!checked) chkDeviceInfo.isChecked = false
        }

        container.addView(chkAutoSend)
        container.addView(chkDeviceInfo)
        container.addView(deviceHint)

        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.crash_prompt_title)
            .setView(container)
            .setCancelable(false)
            .setNeutralButton(R.string.privacy_crash_preview) { _, _ ->
                showSamplePreviewDialog(activity, chkDeviceInfo.isChecked) {
                    // Re-open choice dialog after previewing so user can finish choosing
                    showFirstRunPromptIfNeeded(activity)
                }
            }
            .setNegativeButton(R.string.crash_prompt_not_now) { _, _ ->
                prefsApp.set(R.string.key_share_crash_reports, false)
                prefsApp.set(R.string.key_crash_report_include_device, false)
                prefsVar.set(R.string.key_crash_report_prompt_shown, true)
            }
            .setPositiveButton(R.string.crash_prompt_save) { _, _ ->
                val enabled = chkAutoSend.isChecked
                val includeDev = enabled && chkDeviceInfo.isChecked
                prefsApp.set(R.string.key_share_crash_reports, enabled)
                prefsApp.set(R.string.key_crash_report_include_device, includeDev)
                prefsVar.set(R.string.key_crash_report_prompt_shown, true)
                if (enabled) triggerBackgroundFlush(activity)
            }
            .show()
    }

    fun showSamplePreviewDialog(
        context: Context,
        includeDevice: Boolean,
        onDismissed: (() -> Unit)? = null,
    ) {
        val sample = buildSamplePreview(context, includeDevice)
        val tv = TextView(context).apply {
            text = sample
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            val p = (20 * context.resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, 0)
            gravity = Gravity.START
        }
        val scroll = android.widget.ScrollView(context).apply { addView(tv) }
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.privacy_crash_preview_title)
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener { onDismissed?.invoke() }
            .show()
    }

    private fun saveJavaCrash(context: Context, throwable: Throwable) {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val excTitle = "${throwable.javaClass.name}: ${throwable.message.orEmpty()}".trim()
        val payload = buildPayloadJson(
            context = context,
            crashType = "java",
            exception = excTitle,
            stackTrace = sw.toString(),
            includeDevice = isDeviceInfoEnabled(context),
        )
        writePendingReport(context, "java_${System.currentTimeMillis()}.json", payload)
    }

    private fun collectNativeExitCrashes(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val prefsVar = Preferences(context).Var()
        val lastSeenTs = prefsVar.get<Long>(R.string.key_crash_last_native_ts)

        val exits = try {
            am.getHistoricalProcessExitReasons(context.packageName, 0, 5)
        } catch (_: Throwable) {
            return
        }

        var newestTs = lastSeenTs
        for (info in exits) {
            if (info.reason != ApplicationExitInfo.REASON_CRASH_NATIVE) continue
            if (info.timestamp <= lastSeenTs) continue

            val signalDesc = info.description?.takeIf { it.isNotBlank() }
                ?: "Native crash (status=${info.status})"
            val traceText = try {
                info.traceInputStream?.bufferedReader()?.use { reader ->
                    val buf = CharArray(MAX_TRACE_CHARS)
                    val read = reader.read(buf)
                    if (read > 0) String(buf, 0, read) else signalDesc
                } ?: signalDesc
            } catch (_: Throwable) {
                signalDesc
            }

            val payload = buildPayloadJson(
                context = context,
                crashType = "native",
                exception = signalDesc,
                stackTrace = traceText,
                includeDevice = isDeviceInfoEnabled(context),
            )
            writePendingReport(context, "native_${info.timestamp}.json", payload)
            if (info.timestamp > newestTs) {
                newestTs = info.timestamp
            }
        }
        if (newestTs > lastSeenTs) {
            prefsVar.set(R.string.key_crash_last_native_ts, newestTs)
        }
    }

    private fun buildPayloadJson(
        context: Context,
        crashType: String,
        exception: String,
        stackTrace: String,
        includeDevice: Boolean,
    ): JSONObject {
        val root = JSONObject()
        root.put("schemaVersion", 1)
        root.put("appVersion", BuildConfig.VERSION_NAME)
        root.put("versionCode", BuildConfig.VERSION_CODE)
        root.put("crashType", crashType)
        root.put("exception", scrub(exception, 120))
        root.put("stackTrace", scrub(stackTrace, MAX_TRACE_CHARS))

        if (includeDevice) {
            val dev = JSONObject()
            dev.put("androidSdk", Build.VERSION.SDK_INT)
            dev.put("androidRelease", scrub(Build.VERSION.RELEASE ?: "unknown", 24))
            dev.put("abi", scrub(Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown", 24))
            dev.put("manufacturer", scrub(Build.MANUFACTURER ?: "unknown", 32))
            dev.put("model", scrub(Build.MODEL ?: "unknown", 40))

            val prefsApp = Preferences(context).App()
            val submix = prefsApp.get<Boolean>(R.string.key_shizuku_submix_mode)
            dev.put("captureMode", if (submix) "shizuku_submix" else "media_projection")
            dev.put("activeModules", collectActiveDspModules(context))
            root.put("deviceInfo", dev)
        }
        return root
    }

    private fun collectActiveDspModules(context: Context): JSONArray {
        val arr = JSONArray()
        val checks = listOf(
            Constants.PREF_BASS to R.string.key_bass_enable to "bass",
            Constants.PREF_BASS to R.string.key_bass_virtual_enable to "virtual_bass",
            Constants.PREF_COMPANDER to R.string.key_compander_enable to "compander",
            Constants.PREF_EQ to R.string.key_eq_enable to "eq",
            Constants.PREF_GEQ to R.string.key_geq_enable to "geq",
            Constants.PREF_PEQ to R.string.key_peq_enable to "peq",
            Constants.PREF_PEQ to R.string.key_hearing_match_enable to "hearing_match",
            Constants.PREF_CONVOLVER to R.string.key_convolver_enable to "convolver",
            Constants.PREF_DDC to R.string.key_ddc_enable to "ddc",
            Constants.PREF_LIVEPROG to R.string.key_liveprog_enable to "liveprog",
            Constants.PREF_CROSSFEED to R.string.key_crossfeed_enable to "crossfeed",
            Constants.PREF_STEREOWIDE to R.string.key_stereowide_enable to "soundstage",
            Constants.PREF_REVERB to R.string.key_reverb_enable to "reverb",
            Constants.PREF_TUBE to R.string.key_tube_enable to "tube",
            Constants.PREF_LOUDNESS to R.string.key_loudness_enable to "loudness",
            Constants.PREF_EAR_SAFETY to R.string.key_earsafety_enable to "ear_safety",
        )
        for ((prefAndKey, label) in checks) {
            val (ns, keyRes) = prefAndKey
            try {
                val sp = context.getSharedPreferences(ns, Context.MODE_PRIVATE)
                if (sp.getBoolean(context.getString(keyRes), false)) {
                    arr.put(label)
                }
            } catch (_: Throwable) {}
        }
        return arr
    }

    private fun scrub(raw: String, maxLen: Int): String {
        var s = raw.replace('\u0000', ' ').take(maxLen)
        s = EMAIL_RE.replace(s, "<redacted-email>")
        s = BT_MAC_RE.replace(s, "<redacted-mac>")
        s = IPV6_RE.replace(s, "<redacted-ip>")
        s = IPV4_RE.replace(s, "<redacted-ip>")
        s = PATH_RE.replace(s, "<redacted-path>")
        s = SECRET_RE.replace(s, "<redacted-secret>")
        s = BEARER_RE.replace(s, "<redacted-secret>")
        s = TOKEN_RE.replace(s, "<redacted-token>")
        return s.trim()
    }

    private fun writePendingReport(context: Context, fileName: String, payload: JSONObject) {
        val dir = File(context.filesDir, PENDING_DIR)
        if (!dir.exists()) dir.mkdirs()
        // Keep queue bounded
        val existing = dir.listFiles()?.sortedBy { it.lastModified() }.orEmpty()
        if (existing.size >= MAX_PENDING_FILES) {
            existing.take(existing.size - MAX_PENDING_FILES + 1).forEach { it.delete() }
        }
        File(dir, fileName).writeText(payload.toString(), Charsets.UTF_8)
    }

    private fun flushPendingReports(context: Context, endpoint: String) {
        val dir = File(context.filesDir, PENDING_DIR)
        if (!dir.exists()) return
        val nowMs = System.currentTimeMillis()
        val files = dir.listFiles()?.sortedBy { it.lastModified() } ?: return
        for (file in files) {
            if (!file.isFile) continue
            if (nowMs - file.lastModified() > MAX_PENDING_AGE_MS) {
                file.delete()
                continue
            }
            val bodyBytes = try {
                file.readBytes()
            } catch (_: Throwable) {
                file.delete()
                continue
            }
            if (bodyBytes.isEmpty() || bodyBytes.size > 24 * 1024) {
                file.delete()
                continue
            }
            val code = uploadReport(endpoint, bodyBytes)
            Timber.d("CrashReportManager upload ${file.name} -> HTTP $code")
            if (code in listOf(200, 202, 400, 409, 413, 415)) {
                file.delete()
            } else if (code == 429 || code < 0) {
                // Stop flushing for now; retry on next app launch
                break
            }
        }
    }

    private fun solvePow(bodyShaHex: String, tsSec: Long): String {
        val md = MessageDigest.getInstance("SHA-256")
        var n = 0L
        while (true) {
            val nonce = n.toString(36)
            md.reset()
            val digest = md.digest("$tsSec:$nonce:$bodyShaHex".toByteArray(Charsets.US_ASCII))
            var ok = true
            for (i in 0 until POW_ZERO_BYTES) {
                if (digest[i].toInt() != 0) {
                    ok = false
                    break
                }
            }
            if (ok) return nonce
            n++
        }
    }

    private fun uploadReport(endpoint: String, bodyBytes: ByteArray): Int {
        val md = MessageDigest.getInstance("SHA-256")
        val bodyShaHex = md.digest(bodyBytes).joinToString("") { "%02x".format(it) }
        val tsSec = System.currentTimeMillis() / 1000L
        val nonce = solvePow(bodyShaHex, tsSec)

        var conn: HttpsURLConnection? = null
        return try {
            conn = (URL(endpoint).openConnection() as HttpsURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 10_000
                instanceFollowRedirects = false
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("X-TarnDSP-Client", CLIENT_HEADER_VALUE)
                setRequestProperty("X-TarnDSP-Ts", tsSec.toString())
                setRequestProperty("X-TarnDSP-Nonce", nonce)
                setFixedLengthStreamingMode(bodyBytes.size)
            }
            conn.outputStream.use { it.write(bodyBytes) }
            conn.responseCode
        } catch (t: Throwable) {
            Timber.d(t, "CrashReportManager upload network error")
            -1
        } finally {
            conn?.disconnect()
        }
    }
}
