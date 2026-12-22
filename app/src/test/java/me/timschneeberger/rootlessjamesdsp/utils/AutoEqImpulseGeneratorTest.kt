package me.timschneeberger.rootlessjamesdsp.utils

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin

class AutoEqImpulseGeneratorTest {
    private val sampleRate = 48000
    private val flatEq = "GraphicEQ: 20 0; 100 0; 1000 0; 10000 0; 20000 0"

    private fun magnitudeDb(ir: FloatArray, freqHz: Double): Double {
        var re = 0.0
        var im = 0.0
        val step = 2.0 * PI * freqHz / sampleRate
        for (i in ir.indices) {
            val angle = step * i
            re += ir[i] * cos(angle)
            im -= ir[i] * sin(angle)
        }
        return 20.0 * log10(max(hypot(re, im), 1e-12))
    }

    private fun variance(values: List<Double>): Double {
        val mean = values.average()
        return values.sumOf { (it - mean) * (it - mean) } / values.size
    }

    @Test
    fun tiltFollowsExpectedOctaveSlope() {
        val warm = AutoEqImpulseGenerator.synthesizeMinimumPhaseIr(
            graphicEqString = flatEq,
            sampleRate = sampleRate,
            tiltDbPerOct = -0.6,
            loudnessMatch = true,
        )
        val bright = AutoEqImpulseGenerator.synthesizeMinimumPhaseIr(
            graphicEqString = flatEq,
            sampleRate = sampleRate,
            tiltDbPerOct = 0.6,
            loudnessMatch = true,
        )
        assertNotNull(warm)
        assertNotNull(bright)
        warm!!
        bright!!

        // 500 Hz -> 4000 Hz spans 3 octaves: expected delta = 3 * tiltDbPerOct = +/- 1.8 dB
        val warmSlope = magnitudeDb(warm, 4000.0) - magnitudeDb(warm, 500.0)
        val brightSlope = magnitudeDb(bright, 4000.0) - magnitudeDb(bright, 500.0)
        assertTrue("Expected warm slope ~ -1.8 dB, got $warmSlope", abs(warmSlope - (-1.8)) < 0.25)
        assertTrue("Expected bright slope ~ +1.8 dB, got $brightSlope", abs(brightSlope - 1.8) < 0.25)
    }

    @Test
    fun trebleSmoothingReducesSharp8kSpikeVarianceWhileKeepingMidsIntact() {
        val spikyEq = "GraphicEQ: 20 0; 250 0; 1000 0; 2000 0; 4000 0; 7200 0; 8000 12; 8800 0; 12000 0; 20000 0"
        val raw = AutoEqImpulseGenerator.synthesizeMinimumPhaseIr(
            graphicEqString = spikyEq,
            sampleRate = sampleRate,
            trebleSmoothOct = 0.0,
            loudnessMatch = true,
        )
        val smoothed = AutoEqImpulseGenerator.synthesizeMinimumPhaseIr(
            graphicEqString = spikyEq,
            sampleRate = sampleRate,
            trebleSmoothOct = 0.35,
            loudnessMatch = true,
        )
        assertNotNull(raw)
        assertNotNull(smoothed)
        raw!!
        smoothed!!

        val trebleFreqs = listOf(6000.0, 6800.0, 7400.0, 8000.0, 8600.0, 9200.0, 10000.0, 11000.0)
        val rawTreble = trebleFreqs.map { magnitudeDb(raw, it) }
        val smoothTreble = trebleFreqs.map { magnitudeDb(smoothed, it) }
        val rawVar = variance(rawTreble)
        val smoothVar = variance(smoothTreble)
        assertTrue("Expected smoothing variance reduction: raw=$rawVar smooth=$smoothVar", smoothVar < rawVar * 0.45)

        // Midrange shape (500 Hz vs 1000 Hz vs 2000 Hz) stays crisp and essentially identical
        val rawMidDelta = magnitudeDb(raw, 2000.0) - magnitudeDb(raw, 500.0)
        val smoothMidDelta = magnitudeDb(smoothed, 2000.0) - magnitudeDb(smoothed, 500.0)
        assertTrue("Midrange tilted unexpectedly: raw=$rawMidDelta smooth=$smoothMidDelta", abs(rawMidDelta - smoothMidDelta) < 0.15)
    }

    @Test
    fun outputIsFiniteAndStaysUnderCeilingAcrossExtremeBlends() {
        val eq = "GraphicEQ: 20 3; 60 4; 250 -2; 1000 1; 3500 5; 8000 -4; 12000 6; 20000 -2"
        val configs = listOf(
            Triple(0.0, 0.0, 0.0),
            Triple(6.0, 4.0, 1.0),
            Triple(-6.0, -4.0, -1.0),
            Triple(4.0, -2.0, -0.6),
        )
        for ((bass, treble, tilt) in configs) {
            val ir = AutoEqImpulseGenerator.synthesizeMinimumPhaseIr(
                graphicEqString = eq,
                sampleRate = sampleRate,
                bassShelfDb = bass,
                trebleShelfDb = treble,
                tiltDbPerOct = tilt,
                trebleSmoothOct = 0.5,
                loudnessMatch = true,
            )
            assertNotNull(ir)
            ir!!
            assertTrue("Expected 4096 taps, got ${ir.size}", ir.size == 4096)
            var peak = 0f
            for (s in ir) {
                assertTrue("Non-finite IR sample found", s.isFinite())
                val a = abs(s)
                if (a > peak) peak = a
            }
            assertTrue("Peak exceeded 0 dBFS: $peak", peak <= 1.0f)
        }
    }

    @Test
    fun shelvesCombineWithTiltAndLoudnessMatchPreservesCeiling() {
        val warmCut = "GraphicEQ: 20 -4; 100 -4; 1000 -4; 10000 -4; 20000 -4"
        val unmatched = AutoEqImpulseGenerator.synthesizeMinimumPhaseIr(
            graphicEqString = warmCut,
            sampleRate = sampleRate,
            loudnessMatch = false,
        )!!
        val matched = AutoEqImpulseGenerator.synthesizeMinimumPhaseIr(
            graphicEqString = warmCut,
            sampleRate = sampleRate,
            loudnessMatch = true,
        )!!
        val matchedDb = magnitudeDb(matched, 1000.0)
        val unmatchedDb = magnitudeDb(unmatched, 1000.0)
        assertTrue("Expected loudness match to raise uniform -4 dB curve near -0.3 dBFS (matched=$matchedDb, unmatched=$unmatchedDb)", matchedDb > unmatchedDb + 3.0)
        assertTrue("Expected matched curve to honor -0.3 dBFS ceiling, got $matchedDb", matchedDb <= -0.25)

        val shelfIr = AutoEqImpulseGenerator.synthesizeMinimumPhaseIr(
            graphicEqString = flatEq,
            sampleRate = sampleRate,
            bassShelfDb = 4.0,
            trebleShelfDb = -2.0,
            tiltDbPerOct = -0.25,
            trebleSmoothOct = 0.25,
            loudnessMatch = true,
        )!!
        val lowGain = magnitudeDb(shelfIr, 60.0)
        val highGain = magnitudeDb(shelfIr, 12000.0)
        assertTrue("Expected bass shelf + negative tilt to lift 60 Hz well over 12 kHz (low=$lowGain, high=$highGain)", lowGain > highGain + 5.0)
    }
}
