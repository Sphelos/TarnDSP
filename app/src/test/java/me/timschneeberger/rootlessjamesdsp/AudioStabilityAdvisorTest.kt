package me.timschneeberger.rootlessjamesdsp

import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityAdvisor
import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityAdvisor.OutputRouteType
import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityAdvisor.StabilitySampleReport
import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityAdvisor.UsageScenario
import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityAdvisor.VerdictSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioStabilityAdvisorTest {

    private fun baseReport(
        scenario: UsageScenario = UsageScenario.EVERYDAY_SCROLLING,
        route: OutputRouteType = OutputRouteType.WIRED_OR_USB,
        currentBufferSamples: Int = 2048,
        sampleRate: Int = 48000,
        durationSec: Int = 30,
        activeBlocks: Int = 200,
        silentBlocks: Int = 10,
        underrunDelta: Int = 0,
        p50LoadPct: Float = 6f,
        p99LoadPct: Float = 14f,
        maxLoadPct: Float = 24f,
        convolverActive: Boolean = false,
    ) = StabilitySampleReport(
        scenario = scenario,
        route = route,
        currentBufferSamples = currentBufferSamples,
        sampleRate = sampleRate,
        durationSec = durationSec,
        activeBlocks = activeBlocks,
        silentBlocks = silentBlocks,
        underrunDelta = underrunDelta,
        p50LoadPct = p50LoadPct,
        p99LoadPct = p99LoadPct,
        maxLoadPct = maxLoadPct,
        convolverActive = convolverActive,
    )

    @Test
    fun `insufficient active blocks returns friendly retry message`() {
        val zeroBlocks = AudioStabilityAdvisor.evaluate(baseReport(activeBlocks = 0, silentBlocks = 100))
        assertEquals(VerdictSeverity.INSUFFICIENT_AUDIO, zeroBlocks.severity)
        assertTrue(zeroBlocks.body.contains("No active audio", ignoreCase = true))
        assertNull(zeroBlocks.recommendedBufferSamples)

        val tooFewBlocks = AudioStabilityAdvisor.evaluate(baseReport(activeBlocks = 14, silentBlocks = 0))
        assertEquals(VerdictSeverity.INSUFFICIENT_AUDIO, tooFewBlocks.severity)
        assertNull(tooFewBlocks.recommendedBufferSamples)

        val tooQuietRatio = AudioStabilityAdvisor.evaluate(baseReport(activeBlocks = 20, silentBlocks = 80))
        assertEquals(VerdictSeverity.INSUFFICIENT_AUDIO, tooQuietRatio.severity)
        assertNull(tooQuietRatio.recommendedBufferSamples)
    }

    @Test
    fun `dropouts step buffer up and tailor advice per scenario`() {
        val pocket = AudioStabilityAdvisor.evaluate(
            baseReport(
                scenario = UsageScenario.POCKET_SCREEN_OFF,
                currentBufferSamples = 1024,
                underrunDelta = 3,
                convolverActive = true,
            )
        )
        assertEquals(VerdictSeverity.WARNING, pocket.severity)
        assertEquals(2048, pocket.recommendedBufferSamples)
        assertTrue(pocket.tip!!.contains("battery", ignoreCase = true))

        val gaming = AudioStabilityAdvisor.evaluate(
            baseReport(
                scenario = UsageScenario.GAMING_HEAVY,
                currentBufferSamples = 512,
                underrunDelta = 2,
            )
        )
        assertEquals(VerdictSeverity.WARNING, gaming.severity)
        assertEquals(1024, gaming.recommendedBufferSamples)
        assertTrue(gaming.body.contains("CPU", ignoreCase = true))

        val scrollingBt = AudioStabilityAdvisor.evaluate(
            baseReport(
                scenario = UsageScenario.EVERYDAY_SCROLLING,
                route = OutputRouteType.BLUETOOTH,
                currentBufferSamples = 2048,
                underrunDelta = 1,
            )
        )
        assertEquals(VerdictSeverity.WARNING, scrollingBt.severity)
        assertEquals(4096, scrollingBt.recommendedBufferSamples)
        assertTrue(scrollingBt.body.contains("Bluetooth", ignoreCase = true))

        val scrollingWired = AudioStabilityAdvisor.evaluate(
            baseReport(
                scenario = UsageScenario.EVERYDAY_SCROLLING,
                route = OutputRouteType.WIRED_OR_USB,
                currentBufferSamples = 1024,
                underrunDelta = 2,
            )
        )
        assertEquals(VerdictSeverity.WARNING, scrollingWired.severity)
        assertEquals(2048, scrollingWired.recommendedBufferSamples)
    }

    @Test
    fun `dropouts at max buffer do not recommend invalid size`() {
        val atMax = AudioStabilityAdvisor.evaluate(
            baseReport(
                currentBufferSamples = AudioStabilityAdvisor.MAX_BUFFER_SAMPLES,
                underrunDelta = 2,
            )
        )
        assertEquals(VerdictSeverity.WARNING, atMax.severity)
        assertNull(atMax.recommendedBufferSamples)
    }

    @Test
    fun `high p99 or max load with zero dropouts recommends one step up`() {
        val highP99 = AudioStabilityAdvisor.evaluate(
            baseReport(
                currentBufferSamples = 1024,
                underrunDelta = 0,
                p99LoadPct = 55f,
                maxLoadPct = 70f,
                convolverActive = true,
            )
        )
        assertEquals(VerdictSeverity.TIGHT, highP99.severity)
        assertEquals("A bit tight under load", highP99.headline)
        assertEquals(2048, highP99.recommendedBufferSamples)
        assertNotNull(highP99.tip)

        val highMax = AudioStabilityAdvisor.evaluate(
            baseReport(
                currentBufferSamples = 2048,
                underrunDelta = 0,
                p99LoadPct = 35f,
                maxLoadPct = 85f,
            )
        )
        assertEquals(VerdictSeverity.TIGHT, highMax.severity)
        assertEquals(4096, highMax.recommendedBufferSamples)

        val tightAtMax = AudioStabilityAdvisor.evaluate(
            baseReport(
                currentBufferSamples = AudioStabilityAdvisor.MAX_BUFFER_SAMPLES,
                underrunDelta = 0,
                p99LoadPct = 62f,
                maxLoadPct = 88f,
            )
        )
        assertEquals(VerdictSeverity.TIGHT, tightAtMax.severity)
        assertNull(tightAtMax.recommendedBufferSamples)

        val tightBt = AudioStabilityAdvisor.evaluate(
            baseReport(
                route = OutputRouteType.BLUETOOTH,
                currentBufferSamples = 2048,
                underrunDelta = 0,
                p99LoadPct = 60f,
                maxLoadPct = 80f,
            )
        )
        assertEquals(VerdictSeverity.TIGHT, tightBt.severity)
        assertTrue(tightBt.tip!!.contains("Bluetooth", ignoreCase = true))
    }

    @Test
    fun `bluetooth with zero dropouts gives honest latency explanation`() {
        val btAt2048 = AudioStabilityAdvisor.evaluate(
            baseReport(
                route = OutputRouteType.BLUETOOTH,
                currentBufferSamples = 2048,
                p99LoadPct = 15f,
                maxLoadPct = 28f,
            )
        )
        assertEquals(VerdictSeverity.EXCELLENT, btAt2048.severity)
        assertNull(btAt2048.recommendedBufferSamples)
        assertTrue(btAt2048.body.contains("120 to 250 ms"))

        val btAt1024Light = AudioStabilityAdvisor.evaluate(
            baseReport(
                route = OutputRouteType.BLUETOOTH,
                currentBufferSamples = 1024,
                p99LoadPct = 12f,
                maxLoadPct = 25f,
            )
        )
        assertEquals(VerdictSeverity.EXCELLENT, btAt1024Light.severity)
        assertNull(btAt1024Light.recommendedBufferSamples)
        assertTrue(btAt1024Light.headline.contains("great", ignoreCase = true))

        val btAt1024Moderate = AudioStabilityAdvisor.evaluate(
            baseReport(
                route = OutputRouteType.BLUETOOTH,
                currentBufferSamples = 1024,
                p99LoadPct = 28f,
                maxLoadPct = 40f,
            )
        )
        assertEquals(VerdictSeverity.GOOD, btAt1024Moderate.severity)
        assertEquals(2048, btAt1024Moderate.recommendedBufferSamples)
        assertTrue(btAt1024Moderate.body.contains("120 to 250 ms"))

        val btAt4096 = AudioStabilityAdvisor.evaluate(
            baseReport(
                route = OutputRouteType.BLUETOOTH,
                currentBufferSamples = 4096,
                p99LoadPct = 10f,
                maxLoadPct = 22f,
            )
        )
        assertEquals(VerdictSeverity.EXCELLENT, btAt4096.severity)
        assertNull(btAt4096.recommendedBufferSamples)
        assertTrue(btAt4096.tip!!.contains("2,048"))
    }

    @Test
    fun `wired or speaker with low load recommends stepping down one notch`() {
        val wired4096 = AudioStabilityAdvisor.evaluate(
            baseReport(
                route = OutputRouteType.WIRED_OR_USB,
                currentBufferSamples = 4096,
                p99LoadPct = 10f,
                maxLoadPct = 22f,
            )
        )
        assertEquals(VerdictSeverity.GOOD, wired4096.severity)
        assertEquals("Room to go snappier!", wired4096.headline)
        assertEquals(2048, wired4096.recommendedBufferSamples)

        val speaker2048 = AudioStabilityAdvisor.evaluate(
            baseReport(
                route = OutputRouteType.SPEAKER,
                currentBufferSamples = 2048,
                p99LoadPct = 12f,
                maxLoadPct = 30f,
            )
        )
        assertEquals(VerdictSeverity.GOOD, speaker2048.severity)
        assertEquals("Room to go snappier!", speaker2048.headline)
        assertEquals(1024, speaker2048.recommendedBufferSamples)
    }

    @Test
    fun `sweet spot returns rock solid with no change needed`() {
        val lowBuffer = AudioStabilityAdvisor.evaluate(
            baseReport(
                route = OutputRouteType.WIRED_OR_USB,
                currentBufferSamples = 1024,
                p99LoadPct = 14f,
                maxLoadPct = 28f,
            )
        )
        assertEquals(VerdictSeverity.EXCELLENT, lowBuffer.severity)
        assertEquals("Rock solid!", lowBuffer.headline)
        assertNull(lowBuffer.recommendedBufferSamples)

        val moderateLoad = AudioStabilityAdvisor.evaluate(
            baseReport(
                route = OutputRouteType.WIRED_OR_USB,
                currentBufferSamples = 2048,
                p99LoadPct = 35f,
                maxLoadPct = 58f,
            )
        )
        assertEquals(VerdictSeverity.GOOD, moderateLoad.severity)
        assertEquals("Rock solid!", moderateLoad.headline)
        assertNull(moderateLoad.recommendedBufferSamples)
    }

    @Test
    fun `step recommendations are valid TarnDSP buffer sizes`() {
        val inputs = listOf(128, 256, 512, 1024, 1536, 2048, 3072, 4096, 8192, 16384)
        for (size in inputs) {
            AudioStabilityAdvisor.stepUpBuffer(size)?.let {
                assertTrue("Invalid stepUp $it from $size", AudioStabilityAdvisor.isValidBufferSize(it))
            }
            AudioStabilityAdvisor.stepDownBuffer(size)?.let {
                assertTrue("Invalid stepDown $it from $size", AudioStabilityAdvisor.isValidBufferSize(it))
            }
        }
        assertEquals("0 dropouts · 8% p99 load · 48 kHz · Bluetooth", AudioStabilityAdvisor.formatSummaryLine(
            baseReport(
                route = OutputRouteType.BLUETOOTH,
                sampleRate = 48000,
                underrunDelta = 0,
                p99LoadPct = 8.2f,
            )
        ))
        assertEquals("1 dropout · <1% p99 load · 44.1 kHz · Speaker · Convolver on", AudioStabilityAdvisor.formatSummaryLine(
            baseReport(
                route = OutputRouteType.SPEAKER,
                sampleRate = 44100,
                underrunDelta = 1,
                p99LoadPct = 0.4f,
                convolverActive = true,
            )
        ))
        assertEquals("0%", AudioStabilityAdvisor.formatPct(Float.NaN))
    }

    @Test
    fun `bluetooth LE audio gives low-latency guidance distinct from classic A2DP`() {
        val leLight1024 = AudioStabilityAdvisor.evaluate(
            baseReport(
                route = OutputRouteType.BLUETOOTH_LE,
                currentBufferSamples = 1024,
                p99LoadPct = 10f,
                maxLoadPct = 22f,
            )
        )
        assertEquals(VerdictSeverity.EXCELLENT, leLight1024.severity)
        assertNull(leLight1024.recommendedBufferSamples)
        assertTrue(leLight1024.body.contains("20 to 40 ms"))
        assertTrue(!leLight1024.body.contains("120 to 250 ms"))

        val leRoomToLower = AudioStabilityAdvisor.evaluate(
            baseReport(
                route = OutputRouteType.BLUETOOTH_LE,
                currentBufferSamples = 2048,
                p99LoadPct = 12f,
                maxLoadPct = 24f,
            )
        )
        assertEquals(VerdictSeverity.GOOD, leRoomToLower.severity)
        assertEquals(1024, leRoomToLower.recommendedBufferSamples)
        assertTrue(leRoomToLower.body.contains("20 to 40 ms"))

        val leDropouts = AudioStabilityAdvisor.evaluate(
            baseReport(
                scenario = UsageScenario.EVERYDAY_SCROLLING,
                route = OutputRouteType.BLUETOOTH_LE,
                currentBufferSamples = 1024,
                underrunDelta = 2,
            )
        )
        assertEquals(VerdictSeverity.WARNING, leDropouts.severity)
        assertEquals(2048, leDropouts.recommendedBufferSamples)
        assertTrue(leDropouts.body.contains("LE Audio"))
        assertTrue(leDropouts.body.contains("20 to 40 ms"))

        val leTight = AudioStabilityAdvisor.evaluate(
            baseReport(
                route = OutputRouteType.BLUETOOTH_LE,
                currentBufferSamples = 1024,
                p99LoadPct = 62f,
                maxLoadPct = 78f,
            )
        )
        assertEquals(VerdictSeverity.TIGHT, leTight.severity)
        assertEquals(2048, leTight.recommendedBufferSamples)
        assertTrue(leTight.tip!!.contains("20 to 40 ms"))

        assertEquals("Bluetooth LE Audio", AudioStabilityAdvisor.formatRouteName(OutputRouteType.BLUETOOTH_LE))
    }

    @Test
    fun `load histogram preserves early spikes and computes accurate percentiles`() {
        val hist = AudioStabilityAdvisor.LoadHistogram()
        assertEquals(0, hist.sampleCount)
        assertEquals(0f, hist.maxLoadPct, 0.001f)
        assertEquals(0f, hist.percentile(0.50f), 0.001f)
        assertEquals(0f, hist.percentile(0.99f), 0.001f)

        // Inject an early severe spike followed by > 11,000 calm blocks (far beyond old 2048 ring)
        hist.record(154.5f)
        hist.record(Float.NaN)
        hist.record(-5f)
        for (i in 0 until 11_250) {
            hist.record(10.25f)
        }
        assertEquals(11_253, hist.sampleCount)
        assertEquals(154.5f, hist.maxLoadPct, 0.001f)
        assertEquals(10.0f, hist.percentile(0.50f), 0.5f)
        assertEquals(10.0f, hist.percentile(0.99f), 0.5f)

        // High-load percentile accuracy in 2% coarse range (100..210%) and overflow
        hist.reset()
        assertEquals(0, hist.sampleCount)
        assertEquals(0f, hist.maxLoadPct, 0.001f)
        for (i in 0 until 98) hist.record(20.0f)
        hist.record(121.5f)
        hist.record(240.0f)
        assertEquals(100, hist.sampleCount)
        assertEquals(240.0f, hist.maxLoadPct, 0.001f)
        assertEquals(20.0f, hist.percentile(0.50f), 0.5f)
        assertEquals(120.0f, hist.percentile(0.99f), 2.5f)
        assertEquals(210.0f, hist.percentile(1.0f), 0.5f)
    }
}
