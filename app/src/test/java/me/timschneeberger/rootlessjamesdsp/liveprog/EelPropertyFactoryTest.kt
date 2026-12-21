package me.timschneeberger.rootlessjamesdsp.liveprog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EelPropertyFactoryTest {

    @Test
    fun `parses real number range header from 3bandSplitting script`() {
        val line = "freqSplit1:400<1,24000,1>Split 1 at frequency (Hz)"
        val contents = """
            desc: 3-Band splitting
            //tags: iir splitting

            freqSplit1:400<1,24000,1>Split 1 at frequency (Hz)

            @init
            freqSplit1 = 400;
        """.trimIndent()

        val property = EelPropertyFactory.create(line, contents)
        assertNotNull(property)
        assertFalse(property is EelListProperty)
        assertTrue(property is EelNumberRangeProperty<*>)

        val range = property as EelNumberRangeProperty<*>
        assertEquals("freqSplit1", range.key)
        assertEquals("Split 1 at frequency (Hz)", range.description)
        assertEquals(400f, range.default!!.toFloat(), 1e-5f)
        assertEquals(400f, range.value.toFloat(), 1e-5f)
        assertEquals(1f, range.minimum.toFloat(), 1e-5f)
        assertEquals(24000f, range.maximum.toFloat(), 1e-5f)
        assertEquals(1f, range.step.toFloat(), 1e-5f)
        assertTrue(range.handleAsInt())
        assertTrue(range.isDefault())
    }

    @Test
    fun `parses negative number range header and clamps out of range value`() {
        val line = "bandPart1:-6<-30,15,1>Low frequencies gain (dB)"
        val contents = """
            @init
            bandPart1 = -100;
        """.trimIndent()

        val range = EelPropertyFactory.create(line, contents) as EelNumberRangeProperty<*>
        assertEquals("bandPart1", range.key)
        assertEquals(-6f, range.default!!.toFloat(), 1e-5f)
        assertEquals(-30f, range.value.toFloat(), 1e-5f)
        assertEquals(-30f, range.minimum.toFloat(), 1e-5f)
        assertEquals(15f, range.maximum.toFloat(), 1e-5f)
        assertFalse(range.isDefault())
    }

    @Test
    fun `parses decimal step number range and updates script text`() {
        val line = "gain:0.5<-12.0,12.0,0.25>Output gain (dB)"
        val contents = """
            @init
            gain = 1.75;
        """.trimIndent()

        val range = EelPropertyFactory.create(line, contents) as EelNumberRangeProperty<*>
        assertFalse(range.handleAsInt())
        assertEquals(0.5f, range.default!!.toFloat(), 1e-5f)
        assertEquals(1.75f, range.value.toFloat(), 1e-5f)
        assertEquals("1.75", range.valueAsString())

        range.restoreDefaults()
        val updated = range.manipulateProperty(contents)
        assertNotNull(updated)
        assertTrue(updated!!.contains("gain = 0.50;"))
    }

    @Test
    fun `parses real list header from stereoPhaseInvert script`() {
        val line = "mode:0<0,3,1{Normal, Left, Right, Both}>Polarity Mode"
        val contents = """
            desc:Channel Polarity Control
            //tags: processing phase stereo

            mode:0<0,3,1{Normal, Left, Right, Both}>Polarity Mode

            @init
            mode = 2;
        """.trimIndent()

        val property = EelPropertyFactory.create(line, contents)
        assertNotNull(property)
        assertTrue(property is EelListProperty)

        val list = property as EelListProperty
        assertEquals("mode", list.key)
        assertEquals("Polarity Mode", list.description)
        assertEquals(0, list.default)
        assertEquals(2, list.value)
        assertEquals(0, list.minimum)
        assertEquals(3, list.maximum)
        assertEquals(listOf("Normal", "Left", "Right", "Both"), list.options)

        list.value = 3
        val updated = list.manipulateProperty(contents)
        assertNotNull(updated)
        assertTrue(updated!!.contains("mode = 3;"))
    }

    @Test
    fun `parses real list header from autoWideness script and clamps high value`() {
        val line = "slider7:0<0,2,1{Left and right,Left,Right}>0% Signal"
        val contents = """
            @init
            slider7=99;
        """.trimIndent()

        val list = EelPropertyFactory.create(line, contents) as EelListProperty
        assertEquals("slider7", list.key)
        assertEquals(2, list.value)
        assertEquals(listOf("Left and right", "Left", "Right"), list.options)
    }

    @Test
    fun `returns null for non parameter lines and missing script variable`() {
        assertNull(EelPropertyFactory.create("desc: 3-Band splitting", "@init\nx = 1;"))
        assertNull(EelPropertyFactory.create("//tags: iir splitting", "@init\nx = 1;"))
        assertNull(
            EelPropertyFactory.create(
                "missingVar:1<0,10,1>Missing assignment",
                "@init\notherVar = 1;",
            )
        )
    }
}
