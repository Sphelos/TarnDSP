package me.timschneeberger.rootlessjamesdsp.utils

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import timber.log.Timber
import java.net.URL
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

/**
 * Ultra-uninvasive, zero-ID daily active counter (opt-out).
 *
 * Sends at most one HTTPS POST per UTC day containing ONLY {"v":"<versionName>"}.
 * Zero device IDs, zero model/OS info, zero identifying User-Agent, zero persistent cookies.
 * Failures are silently ignored and retried on the next foreground launch.
 */
object AnonymousCounterManager {

    private const val PING_PATH = "/v1/ping"
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 5_000
    private const val STATIC_USER_AGENT = "tarndsp-ping"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = AtomicBoolean(false)

    fun maybePingToday(
        @Suppress("UNUSED_PARAMETER") context: Context,
        prefsApp: Preferences.App,
        prefsVar: Preferences.Var,
    ) {
        if (!prefsApp.get<Boolean>(R.string.key_anonymous_install_counter)) return
        val todayUtc = todayUtcString()
        val lastDay = prefsVar.get<String>(R.string.key_anonymous_counter_last_day)
        if (lastDay == todayUtc) return
        if (!inFlight.compareAndSet(false, true)) return

        val endpoint = pingEndpoint()
        val versionName = BuildConfig.VERSION_NAME
        scope.launch {
            try {
                executeIfNeeded(
                    enabled = prefsApp.get<Boolean>(R.string.key_anonymous_install_counter),
                    lastDay = prefsVar.get<String>(R.string.key_anonymous_counter_last_day),
                    todayUtc = todayUtc,
                    versionName = versionName,
                    endpoint = endpoint,
                    sender = ::sendPing,
                    saveLastDay = { day ->
                        prefsVar.set(R.string.key_anonymous_counter_last_day, day)
                    },
                )
            } catch (t: Throwable) {
                Timber.d(t, "AnonymousCounterManager ping skipped")
            } finally {
                inFlight.set(false)
            }
        }
    }

    internal fun todayUtcString(nowMillis: Long = System.currentTimeMillis()): String =
        Instant.ofEpochMilli(nowMillis).atZone(ZoneOffset.UTC).toLocalDate().toString()

    internal fun pingEndpoint(baseUrl: String = CrashReportManager.workerBaseUrl()): String =
        baseUrl.trim().trimEnd('/') + PING_PATH

    internal fun buildPayload(versionName: String): String {
        val escaped = versionName
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
        return "{\"v\":\"$escaped\"}"
    }

    internal fun executeIfNeeded(
        enabled: Boolean,
        lastDay: String,
        todayUtc: String,
        versionName: String,
        endpoint: String,
        sender: (endpoint: String, payloadJson: String) -> Boolean,
        saveLastDay: (String) -> Unit,
    ): Boolean {
        if (!enabled) return false
        if (lastDay == todayUtc) return false
        val payload = buildPayload(versionName)
        val ok = try {
            sender(endpoint, payload)
        } catch (_: Throwable) {
            false
        }
        if (ok) {
            saveLastDay(todayUtc)
        }
        return ok
    }

    private fun sendPing(endpoint: String, payloadJson: String): Boolean {
        if (!endpoint.startsWith("https://")) return false
        val body = payloadJson.toByteArray(Charsets.UTF_8)
        var conn: HttpsURLConnection? = null
        return try {
            val activeConn = (URL(endpoint).openConnection() as HttpsURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                doOutput = true
                useCaches = false
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("User-Agent", STATIC_USER_AGENT)
                setFixedLengthStreamingMode(body.size)
            }
            conn = activeConn
            activeConn.outputStream.use { it.write(body) }
            activeConn.responseCode in 200..299
        } catch (t: Throwable) {
            Timber.d(t, "AnonymousCounterManager network error")
            false
        } finally {
            conn?.disconnect()
        }
    }
}
