package me.timschneeberger.rootlessjamesdsp.utils.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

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
}
