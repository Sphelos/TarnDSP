package me.timschneeberger.rootlessjamesdsp.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AnonymousCounterManagerTest {

    @Test
    fun optedOutPreferenceSkipsPing() {
        var sent = false
        var savedDay: String? = null

        val result = AnonymousCounterManager.executeIfNeeded(
            enabled = false,
            lastDay = "",
            todayUtc = "2026-12-22",
            versionName = "0.7.0",
            endpoint = "https://tarndsp-crash.sphelos.workers.dev/v1/ping",
            sender = { _, _ ->
                sent = true
                true
            },
            saveLastDay = { savedDay = it },
        )

        assertFalse(result)
        assertFalse(sent)
        assertNull(savedDay)
    }

    @Test
    fun sameDayLastDaySkipsPing() {
        var sent = false
        var savedDay: String? = null

        val result = AnonymousCounterManager.executeIfNeeded(
            enabled = true,
            lastDay = "2026-12-22",
            todayUtc = "2026-12-22",
            versionName = "0.7.0",
            endpoint = "https://tarndsp-crash.sphelos.workers.dev/v1/ping",
            sender = { _, _ ->
                sent = true
                true
            },
            saveLastDay = { savedDay = it },
        )

        assertFalse(result)
        assertFalse(sent)
        assertNull(savedDay)
    }

    @Test
    fun newDaySendsExactVersionPayloadAndSavesTodayOnSuccess() {
        var capturedEndpoint: String? = null
        var capturedPayload: String? = null
        var savedDay: String? = null
        val endpoint = AnonymousCounterManager.pingEndpoint(
            CrashReportManager.workerBaseUrl("https://tarndsp-crash.sphelos.workers.dev/v1/crash")
        )

        val result = AnonymousCounterManager.executeIfNeeded(
            enabled = true,
            lastDay = "2026-12-21",
            todayUtc = "2026-12-22",
            versionName = "0.7.0",
            endpoint = endpoint,
            sender = { url, body ->
                capturedEndpoint = url
                capturedPayload = body
                true
            },
            saveLastDay = { savedDay = it },
        )

        assertTrue(result)
        assertEquals("https://tarndsp-crash.sphelos.workers.dev/v1/ping", capturedEndpoint)
        assertEquals("""{"v":"0.7.0"}""", capturedPayload)
        assertEquals("2026-12-22", savedDay)
    }

    @Test
    fun failedOrThrowingNetworkCallDoesNotCrashOrSaveToday() {
        var savedDay: String? = null

        val failedResult = AnonymousCounterManager.executeIfNeeded(
            enabled = true,
            lastDay = "2026-12-21",
            todayUtc = "2026-12-22",
            versionName = "0.7.0",
            endpoint = "https://tarndsp-crash.sphelos.workers.dev/v1/ping",
            sender = { _, _ -> false },
            saveLastDay = { savedDay = it },
        )
        assertFalse(failedResult)
        assertNull(savedDay)

        val throwingResult = AnonymousCounterManager.executeIfNeeded(
            enabled = true,
            lastDay = "2026-12-21",
            todayUtc = "2026-12-22",
            versionName = "0.7.0",
            endpoint = "https://tarndsp-crash.sphelos.workers.dev/v1/ping",
            sender = { _, _ -> throw IOException("offline") },
            saveLastDay = { savedDay = it },
        )
        assertFalse(throwingResult)
        assertNull(savedDay)
    }
}
