package me.timschneeberger.rootlessjamesdsp.utils.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

class SharedPrefsXmlImporterTest {

    @Test
    fun parsesAllSupportedPreferenceTypesAndEscapedEntities() {
        val xml = """
            <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
            <map>
                <string name="convolver_mode">0</string>
                <boolean name="convolver_enable" value="true" />
                <int name="sample_rate" value="48000" />
                <long name="saved_at" value="1797874000000" />
                <float name="peq_preamp" value="-3.5" />
                <string name="convolver_file">Convolver/AutoEQ - Truthear Hexa (Rtings on Bruel &amp; Kjaer 5128).wav</string>
                <string name="convolver_sample_rate_files">{&quot;48000&quot;:&quot;Convolver/Test.wav&quot;}</string>
                <set name="tags">
                    <string>alpha</string>
                    <string>beta</string>
                </set>
            </map>
        """.trimIndent()

        val map = SharedPrefsXmlImporter.parseXml(ByteArrayInputStream(xml.toByteArray()))
        assertEquals("0", map["convolver_mode"])
        assertEquals(true, map["convolver_enable"])
        assertEquals(48000, map["sample_rate"])
        assertEquals(1797874000000L, map["saved_at"])
        assertEquals(-3.5f, map["peq_preamp"])
        assertEquals(
            "Convolver/AutoEQ - Truthear Hexa (Rtings on Bruel & Kjaer 5128).wav",
            map["convolver_file"],
        )
        assertEquals("""{"48000":"Convolver/Test.wav"}""", map["convolver_sample_rate_files"])
        assertEquals(setOf("alpha", "beta"), map["tags"])
    }

    @Test
    fun parsesLongAutoEqGraphicEqAndEscapedConvolverJson() {
        val longGraphicEq = buildString {
            append("GraphicEQ: ")
            for (i in 1..200) {
                if (i > 1) append("; ")
                val freq = 20 + i * 95
                val gain = ((i % 13) - 6) * 0.4
                append("$freq $gain")
            }
        }
        assertTrue("Expected GraphicEQ string > 2 KB", longGraphicEq.length > 2048)

        val xml = """
            <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
            <map>
                <string name="convolver_autoeq_last_profile">$longGraphicEq</string>
                <string name="convolver_sample_rate_files">{&quot;44100&quot;:&quot;Convolver/A &amp; B's &lt;IEM&gt;.wav&quot;,&quot;48000&quot;:&quot;Convolver/A &amp; B&apos;s &quot;Ref&quot;.wav&quot;}</string>
                <boolean name="convolver_autoeq_loudness_match" value="true" />
                <float name="convolver_autoeq_tilt" value="-0.75" />
                <string name="liveprog_file" />
            </map>
        """.trimIndent()

        val map = SharedPrefsXmlImporter.parseXml(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
        assertEquals(longGraphicEq, map["convolver_autoeq_last_profile"])
        assertEquals(
            """{"44100":"Convolver/A & B's <IEM>.wav","48000":"Convolver/A & B's "Ref".wav"}""",
            map["convolver_sample_rate_files"],
        )
        assertEquals(true, map["convolver_autoeq_loudness_match"])
        assertEquals(-0.75f, map["convolver_autoeq_tilt"])
        assertEquals("", map["liveprog_file"])
    }

    @Test
    fun handlesEmptyMapAndSkipsMalformedOrNonFiniteValues() {
        val emptyMap = SharedPrefsXmlImporter.parseXml(ByteArrayInputStream("<map />".toByteArray()))
        assertTrue(emptyMap.isEmpty())

        val mixedXml = """
            <?xml version='1.0' encoding='utf-8'?>
            <map>
                <float name="bad_nan" value="NaN" />
                <float name="bad_inf" value="Infinity" />
                <int name="bad_int" value="notanint" />
                <long name="bad_long" value="notalong" />
                <boolean name="bad_bool" value="maybe" />
                <string name="">empty-key</string>
                <boolean name="bass_virtual_enable" value="false" />
                <int name="bass_virtual_strength" value="55" />
                <set name="empty_set" />
            </map>
        """.trimIndent()

        val parsed = SharedPrefsXmlImporter.parseXml(ByteArrayInputStream(mixedXml.toByteArray()))
        assertFalse(parsed.containsKey("bad_nan"))
        assertFalse(parsed.containsKey("bad_inf"))
        assertFalse(parsed.containsKey("bad_int"))
        assertFalse(parsed.containsKey("bad_long"))
        assertFalse(parsed.containsKey("bad_bool"))
        assertFalse(parsed.containsKey(""))
        assertEquals(false, parsed["bass_virtual_enable"])
        assertEquals(55, parsed["bass_virtual_strength"])
        assertEquals(emptySet<String>(), parsed["empty_set"])
    }

    @Test
    fun blocksDoctypeXxePayload() {
        val evil = """
            <?xml version="1.0"?>
            <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
            <map><string name="a">&xxe;</string></map>
        """.trimIndent()

        var threw = false
        try {
            SharedPrefsXmlImporter.parseXml(ByteArrayInputStream(evil.toByteArray()))
        } catch (_: Exception) {
            threw = true
        }
        assertTrue("Expected XXE DOCTYPE to be rejected", threw)
    }

    @Test
    fun blocksDoctypeAndEntityAcrossEncodingsWhileAllowingEscapedText() {
        val lowerCase = """<?xml version="1.0"?><!doctype map [<!entity x "y">]><map />"""
        val payloads = listOf(
            lowerCase.toByteArray(Charsets.UTF_8),
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + lowerCase.toByteArray(Charsets.UTF_8),
            byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + lowerCase.toByteArray(Charsets.UTF_16LE),
            byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + lowerCase.toByteArray(Charsets.UTF_16BE),
            lowerCase.toByteArray(Charsets.UTF_16LE),
            lowerCase.toByteArray(Charsets.UTF_16BE),
        )
        for ((idx, bytes) in payloads.withIndex()) {
            try {
                SharedPrefsXmlImporter.parseXml(ByteArrayInputStream(bytes))
                fail("Expected payload #$idx to be rejected")
            } catch (_: IOException) {
                // Expected
            }
        }

        val escaped = """<map><string name="note">literal &lt;!DOCTYPE foo&gt; and &lt;!ENTITY x&gt;</string></map>"""
        val parsed = SharedPrefsXmlImporter.parseXml(ByteArrayInputStream(escaped.toByteArray(Charsets.UTF_8)))
        assertEquals("literal <!DOCTYPE foo> and <!ENTITY x>", parsed["note"])
    }

    @Test
    fun parseXmlFiles_parsesAllValidAndFailsAtomicallyOnAnyBadOrXxeFile() {
        val dir = Files.createTempDirectory("prefs_parse_files_").toFile()
        try {
            val bass = File(dir, "dsp_bass.xml").apply {
                writeText("""<map><boolean name="bass_enable" value="true" /><int name="bass_maxgain" value="50" /></map>""")
            }
            val out = File(dir, "dsp_output_control.xml").apply {
                writeText("""<map><float name="output_postgain" value="-1.5" /></map>""")
            }

            val parsed = SharedPrefsXmlImporter.parseXmlFiles(listOf(bass, out))
            assertEquals(setOf("dsp_bass", "dsp_output_control"), parsed.keys)
            assertEquals(true, parsed["dsp_bass"]!!["bass_enable"])
            assertEquals(50, parsed["dsp_bass"]!!["bass_maxgain"])
            assertEquals(-1.5f, parsed["dsp_output_control"]!!["output_postgain"])

            val bad = File(dir, "dsp_convolver.xml").apply {
                writeText("""<map><string name="convolver_file">unclosed""")
            }
            try {
                SharedPrefsXmlImporter.parseXmlFiles(listOf(bass, bad))
                fail("Expected parseXmlFiles to throw IOException on malformed XML")
            } catch (_: IOException) {
                // Expected
            }

            val nonDsp = File(dir, "application.xml").apply {
                writeText("""<map><boolean name="x" value="true" /></map>""")
            }
            try {
                SharedPrefsXmlImporter.parseXmlFiles(listOf(bass, nonDsp))
                fail("Expected parseXmlFiles to reject non-dsp_* namespace")
            } catch (_: IOException) {
                // Expected
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun serializeXml_roundTripsAllTypesAndSpecialChars() {
        val input = linkedMapOf<String, Any>(
            "flag" to true,
            "count" to 48000,
            "ts" to 1797874000999L,
            "gain" to -2.25f,
            "text" to "A & B <C> \"D\" 'E'\nline2\r\nline3\tend <!DOCTYPE",
            "empty_text" to "",
            "tags" to linkedSetOf("alpha & 1", "<beta>"),
            "empty_set" to emptySet<String>(),
        )
        val xml = SharedPrefsXmlImporter.serializeXml(input)
        val parsed = SharedPrefsXmlImporter.parseXml(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
        assertEquals(input, parsed)

        val emptyXml = SharedPrefsXmlImporter.serializeXml(emptyMap())
        assertTrue(SharedPrefsXmlImporter.parseXml(ByteArrayInputStream(emptyXml.toByteArray(Charsets.UTF_8))).isEmpty())
    }

    @Test
    fun replaceDspPrefsTransactionally_replacesClearsAndSupportsDirtyMode() {
        val backend = FakeDspPrefsBackend(
            linkedMapOf(
                "dsp_bass" to mutableMapOf<String, Any>("bass_enable" to false, "bass_maxgain" to 20),
                "dsp_ear_safety" to mutableMapOf<String, Any>("earsafety_enable" to true),
                "dsp_loudness" to mutableMapOf<String, Any>("loudness_enable" to true),
            )
        )

        val incoming = linkedMapOf<String, Map<String, Any>>(
            "dsp_bass" to mapOf("bass_enable" to true, "bass_maxgain" to 65),
            "dsp_output_control" to mapOf("output_postgain" to -3.0f),
        )

        // Clean replacement clears missing stale namespaces
        SharedPrefsXmlImporter.replaceDspPrefsTransactionally(backend, incoming, clearMissingNamespaces = true)
        assertEquals(mapOf<String, Any>("bass_enable" to true, "bass_maxgain" to 65), backend.store["dsp_bass"])
        assertEquals(mapOf<String, Any>("output_postgain" to -3.0f), backend.store["dsp_output_control"])
        assertEquals(emptyMap<String, Any>(), backend.store["dsp_ear_safety"])
        assertEquals(emptyMap<String, Any>(), backend.store["dsp_loudness"])

        // Dirty mode preserves unmentioned namespaces
        backend.store["dsp_ear_safety"] = mutableMapOf("earsafety_enable" to true)
        SharedPrefsXmlImporter.replaceDspPrefsTransactionally(
            backend,
            mapOf("dsp_bass" to mapOf("bass_enable" to false)),
            clearMissingNamespaces = false,
        )
        assertEquals(mapOf<String, Any>("bass_enable" to false), backend.store["dsp_bass"])
        assertEquals(mapOf<String, Any>("earsafety_enable" to true), backend.store["dsp_ear_safety"])
        assertEquals(mapOf<String, Any>("output_postgain" to -3.0f), backend.store["dsp_output_control"])
    }

    @Test
    fun replaceDspPrefsTransactionally_rollsBackOnCommitFalseExceptionAndNewNamespace() {
        val initial = linkedMapOf<String, MutableMap<String, Any>>(
            "dsp_bass" to mutableMapOf("bass_enable" to true, "bass_maxgain" to 77),
            "dsp_ear_safety" to mutableMapOf("earsafety_enable" to true),
            "dsp_convolver" to mutableMapOf("convolver_file" to "Convolver/Keep.wav"),
        )
        val incoming = linkedMapOf<String, Map<String, Any>>(
            "dsp_bass" to mapOf("bass_enable" to false),
            "dsp_future_fx" to mapOf("future_enable" to true),
            "dsp_convolver" to mapOf("convolver_file" to "Convolver/New.wav"),
        )

        // 1) Simulate commit() returning false on 2nd write
        val backendFalse = FakeDspPrefsBackend(initial.deepCopy()).apply {
            failNamespace = "dsp_convolver"
            failMode = FailMode.RETURN_FALSE
        }
        try {
            SharedPrefsXmlImporter.replaceDspPrefsTransactionally(backendFalse, incoming)
            fail("Expected IOException when commit returns false")
        } catch (_: IOException) {
            // Expected
        }
        assertEquals(initial, backendFalse.store.filterValues { it.isNotEmpty() })
        assertTrue(backendFalse.store["dsp_future_fx"].isNullOrEmpty())

        // 2) Simulate RuntimeException during commit() on clear phase
        val backendThrow = FakeDspPrefsBackend(initial.deepCopy()).apply {
            failNamespace = "dsp_ear_safety"
            failMode = FailMode.THROW_RUNTIME
        }
        try {
            SharedPrefsXmlImporter.replaceDspPrefsTransactionally(backendThrow, incoming)
            fail("Expected IOException when commit throws")
        } catch (_: IOException) {
            // Expected
        }
        assertEquals(initial, backendThrow.store.filterValues { it.isNotEmpty() })
        assertTrue(backendThrow.store["dsp_future_fx"].isNullOrEmpty())
    }

    private enum class FailMode { NONE, RETURN_FALSE, THROW_RUNTIME }

    private class FakeDspPrefsBackend(
        val store: LinkedHashMap<String, MutableMap<String, Any>>,
    ) : SharedPrefsXmlImporter.DspPrefsBackend {
        var failNamespace: String? = null
        var failMode: FailMode = FailMode.NONE

        override fun knownNamespaces(): Set<String> = store.keys.toSet()

        override fun readAll(namespace: String): Map<String, Any> {
            val existing = store[namespace] ?: return emptyMap()
            return existing.mapValues { (_, v) -> if (v is Set<*>) v.toSet() else v }
        }

        override fun replaceAll(namespace: String, entries: Map<String, Any>): Boolean {
            if (namespace == failNamespace) {
                val mode = failMode
                failNamespace = null
                failMode = FailMode.NONE
                if (mode == FailMode.RETURN_FALSE) return false
                if (mode == FailMode.THROW_RUNTIME) throw IllegalStateException("Simulated commit crash")
            }
            store[namespace] = entries.toMutableMap()
            return true
        }
    }

    private fun LinkedHashMap<String, MutableMap<String, Any>>.deepCopy(): LinkedHashMap<String, MutableMap<String, Any>> {
        val copy = linkedMapOf<String, MutableMap<String, Any>>()
        for ((k, v) in this) {
            copy[k] = v.toMutableMap()
        }
        return copy
    }
}
