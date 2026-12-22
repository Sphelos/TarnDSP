package me.timschneeberger.rootlessjamesdsp.utils.storage

import org.junit.Assert.assertEquals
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
