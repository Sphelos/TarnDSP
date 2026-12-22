package me.timschneeberger.rootlessjamesdsp.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

class CustomFontManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun detectFontFormat_acceptsValidMagicBytes() {
        assertEquals(
            CustomFontManager.FontHeaderFormat.TTF,
            CustomFontManager.detectFontFormat(byteArrayOf(0x00, 0x01, 0x00, 0x00, 0x00)),
        )
        assertEquals(
            CustomFontManager.FontHeaderFormat.OTF,
            CustomFontManager.detectFontFormat("OTTO\u0000\u000C".toByteArray(Charsets.ISO_8859_1)),
        )
        assertEquals(
            CustomFontManager.FontHeaderFormat.TTF,
            CustomFontManager.detectFontFormat("true\u0000\u0000".toByteArray(Charsets.ISO_8859_1)),
        )
        assertEquals(
            CustomFontManager.FontHeaderFormat.TTC,
            CustomFontManager.detectFontFormat("ttcf\u0000\u0001".toByteArray(Charsets.ISO_8859_1)),
        )
    }

    @Test
    fun detectFontFormat_rejectsInvalidShortAndEmptyHeaders() {
        assertNull(CustomFontManager.detectFontFormat(byteArrayOf()))
        assertNull(CustomFontManager.detectFontFormat(byteArrayOf(0x00, 0x01, 0x00)))
        // PNG header
        assertNull(
            CustomFontManager.detectFontFormat(
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            )
        )
        // ZIP header
        assertNull(CustomFontManager.detectFontFormat("PK\u0003\u0004".toByteArray(Charsets.ISO_8859_1)))
        // Plain text
        assertNull(CustomFontManager.detectFontFormat("hello font".toByteArray(Charsets.ISO_8859_1)))
    }

    @Test
    fun copyValidatedFontStream_copiesValidTtfAndEnforcesAtomicResult() {
        val dest = File(tempFolder.root, "fonts/custom_font.ttf")
        val payload = byteArrayOf(0x00, 0x01, 0x00, 0x00) + ByteArray(256) { 0x42 }

        val result = CustomFontManager.copyValidatedFontStream(ByteArrayInputStream(payload), dest)

        assertTrue(result is CustomFontManager.CopyResult.Success)
        val success = result as CustomFontManager.CopyResult.Success
        assertEquals(CustomFontManager.FontHeaderFormat.TTF, success.format)
        assertEquals(payload.size.toLong(), success.bytesWritten)
        assertTrue(dest.isFile)
        assertEquals(payload.size.toLong(), dest.length())
        assertFalse(File(dest.parentFile, "${dest.name}.tmp").exists())
    }

    @Test
    fun copyValidatedFontStream_rejectsInvalidOrShortInputsWithoutCreatingFile() {
        val dest = File(tempFolder.root, "fonts/custom_font.ttf")

        val emptyRes = CustomFontManager.copyValidatedFontStream(ByteArrayInputStream(byteArrayOf()), dest)
        assertEquals(
            CustomFontManager.CopyResult.Failure(CustomFontManager.FailureReason.TOO_SHORT),
            emptyRes,
        )

        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val pngRes = CustomFontManager.copyValidatedFontStream(ByteArrayInputStream(pngBytes), dest)
        assertEquals(
            CustomFontManager.CopyResult.Failure(CustomFontManager.FailureReason.INVALID_HEADER),
            pngRes,
        )
        assertFalse(dest.exists())
    }

    @Test
    fun copyValidatedFontStream_enforcesSizeCapAndCleansUpTempFile() {
        val dest = File(tempFolder.root, "fonts/custom_font.ttf")
        val cap = 1024L
        val oversizedStream = object : InputStream() {
            private val header = byteArrayOf('O'.code.toByte(), 'T'.code.toByte(), 'T'.code.toByte(), 'O'.code.toByte())
            private var pos = 0L

            override fun read(): Int {
                if (pos >= cap + 5000L) return -1
                val out = if (pos < 4L) header[pos.toInt()].toInt() and 0xFF else 0x55
                pos++
                return out
            }
        }

        val result = CustomFontManager.copyValidatedFontStream(oversizedStream, dest, maxBytes = cap)
        assertEquals(
            CustomFontManager.CopyResult.Failure(CustomFontManager.FailureReason.TOO_LARGE),
            result,
        )
        assertFalse(dest.exists())
        assertFalse(File(dest.parentFile, "${dest.name}.tmp").exists())
    }

    @Test
    fun copyValidatedFontStream_handlesStreamErrorGracefully() {
        val dest = File(tempFolder.root, "fonts/custom_font.ttf")
        val failingStream = object : InputStream() {
            private var count = 0
            override fun read(): Int {
                if (count < 4) {
                    val b = byteArrayOf(0x00, 0x01, 0x00, 0x00)[count].toInt() and 0xFF
                    count++
                    return b
                }
                throw IOException("boom")
            }
        }

        val result = CustomFontManager.copyValidatedFontStream(failingStream, dest)
        assertEquals(
            CustomFontManager.CopyResult.Failure(CustomFontManager.FailureReason.IO_ERROR),
            result,
        )
        assertFalse(dest.exists())
        assertFalse(File(dest.parentFile, "${dest.name}.tmp").exists())
    }

    @Test
    fun hasRequiredCoreGlyphs_requiresAllCoreCharacters() {
        assertTrue(CustomFontManager.hasRequiredCoreGlyphs { true })
        assertFalse(CustomFontManager.hasRequiredCoreGlyphs { it != "5" })
        assertFalse(CustomFontManager.hasRequiredCoreGlyphs { it != "A" })
        assertFalse(CustomFontManager.hasRequiredCoreGlyphs { throw IllegalStateException("corrupt") })
    }

    @Test
    fun loadSafely_catchesFailureAndInvokesErrorCallback() {
        var captured: Throwable? = null
        val fallback = CustomFontManager.loadSafely<String>(
            loader = { throw RuntimeException("corrupt font") },
            onError = { captured = it },
        )
        assertNull(fallback)
        assertTrue(captured is RuntimeException)
    }

    @Test
    fun sanitizeDisplayName_cleansAndTruncatesLongNames() {
        assertEquals("Custom font", CustomFontManager.sanitizeDisplayName("   "))
        assertEquals("MyFont.ttf", CustomFontManager.sanitizeDisplayName("  MyFont.ttf\n"))
        val veryLong = "A".repeat(80) + ".otf"
        val sanitized = CustomFontManager.sanitizeDisplayName(veryLong)
        assertEquals(48, sanitized.length)
        assertTrue(sanitized.endsWith("…"))
    }

    @Test
    fun computeMetricRatios_normalizesAscentAndDescenderSafely() {
        val ratios = CustomFontManager.computeMetricRatios(
            top = -125f,
            ascent = -102f,
            descent = 30f,
            bottom = 44f,
            probeSizePx = 100f,
        )
        assertEquals(1.25f, ratios.topRatio, 0.001f)
        assertEquals(0.44f, ratios.bottomRatio, 0.001f)

        val fallback = CustomFontManager.computeMetricRatios(
            top = Float.NaN,
            ascent = -90f,
            descent = 20f,
            bottom = 25f,
            probeSizePx = 100f,
        )
        assertEquals(CustomFontManager.DEFAULT_TOP_RATIO, fallback.topRatio, 0.001f)
        assertEquals(CustomFontManager.DEFAULT_BOTTOM_RATIO, fallback.bottomRatio, 0.001f)
    }

    @Test
    fun computeMetricAdjustment_addsRoomOnlyForOversizedMetricsAndClamps() {
        // Standard Roboto-like metrics add zero bloat
        val roboto = CustomFontManager.FontMetricRatios(1.05f, 0.27f)
        val robotoAdj = CustomFontManager.computeMetricAdjustment(roboto, textSizePx = 42f)
        assertEquals(0, robotoAdj.extraTopPx)
        assertEquals(0, robotoAdj.extraBottomPx)
        assertFalse(robotoAdj.hasAdjustment)

        // Serif font with tall ascenders and deep descenders gets safe breathing room
        val serif = CustomFontManager.FontMetricRatios(1.26f, 0.42f)
        val serifAdj = CustomFontManager.computeMetricAdjustment(serif, textSizePx = 40f)
        assertEquals(8, serifAdj.extraTopPx)    // (1.26 - 1.06) * 40 = 8.0
        assertEquals(6, serifAdj.extraBottomPx) // (0.42 - 0.28) * 40 = 5.6 -> ceil 6
        assertTrue(serifAdj.hasAdjustment)

        // Broken extreme metrics are safely clamped to 50% of text size
        val extreme = CustomFontManager.FontMetricRatios(4.0f, 3.0f)
        val extremeAdj = CustomFontManager.computeMetricAdjustment(extreme, textSizePx = 40f)
        assertEquals(20, extremeAdj.extraTopPx)
        assertEquals(20, extremeAdj.extraBottomPx)
    }
}
