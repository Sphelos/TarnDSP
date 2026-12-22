package me.timschneeberger.rootlessjamesdsp.utils

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Synthesizes a 48 kHz minimum-phase FIR impulse response WAV directly from an
 * AutoEQ GraphicEQ frequency response string ("GraphicEQ: f1 g1; f2 g2; ...").
 *
 * Uses real-cepstrum Hilbert minimum-phase reconstruction (same technique as
 * jaakkopasanen/AutoEq) with optional preference tilt, upper-treble Gaussian
 * smoothing, mid-band loudness matching, and headroom normalization so the
 * resulting impulse loads cleanly into libjamesdsp's NEON PFFFT convolver with
 * minimal group delay and zero digital clipping.
 */
object AutoEqImpulseGenerator {
    private const val FFT_SIZE = 16384
    private const val IR_TAPS = 4096
    private const val FADE_TAPS = 512
    private const val DEFAULT_SAMPLE_RATE = 48000
    private const val LOG_GRID_POINTS = 1024
    private const val SMOOTH_BLEND_START_HZ = 3000.0
    private const val SMOOTH_BLEND_END_HZ = 4500.0
    private const val MIN_LOG_FREQ_HZ = 20.0
    private const val CEILING_DB = -0.3

    data class Point(val freqHz: Double, val gainDb: Double)

    fun parseGraphicEq(raw: String): List<Point> {
        val body = raw.substringAfter("GraphicEQ:", raw).trim()
        if (body.isBlank()) return emptyList()
        val pts = mutableListOf<Point>()
        body.split(';').forEach { token ->
            val parts = token.trim().split(Regex("\\s+"))
            if (parts.size >= 2) {
                val f = parts[0].toDoubleOrNull()
                val g = parts[1].toDoubleOrNull()
                if (f != null && g != null && f > 0.0 && f.isFinite() && g.isFinite()) {
                    pts += Point(f, g.coerceIn(-30.0, 30.0))
                }
            }
        }
        return pts.sortedBy { it.freqHz }
    }

    fun synthesizeMinimumPhaseIr(
        graphicEqString: String,
        sampleRate: Int = DEFAULT_SAMPLE_RATE,
        bassShelfDb: Double = 0.0,
        trebleShelfDb: Double = 0.0,
        tiltDbPerOct: Double = 0.0,
        trebleSmoothOct: Double = 0.0,
        loudnessMatch: Boolean = true,
    ): FloatArray? {
        val points = parseGraphicEq(graphicEqString)
        if (points.size < 2) return null

        val logFreqs = DoubleArray(points.size) { ln(points[it].freqHz) }
        val gains = DoubleArray(points.size) { points[it].gainDb }
        val bassDb = bassShelfDb.coerceIn(-6.0, 6.0)
        val trebleDb = trebleShelfDb.coerceIn(-4.0, 4.0)
        val tilt = tiltDbPerOct.coerceIn(-1.0, 1.0)
        val smoothOct = trebleSmoothOct.coerceIn(0.0, 0.5)

        val half = FFT_SIZE / 2
        val rawDb = DoubleArray(half + 1)
        for (k in 0..half) {
            val freq = if (k == 0) points.first().freqHz else (k.toDouble() * sampleRate) / FFT_SIZE
            rawDb[k] = evaluateTargetDb(freq, logFreqs, gains, bassDb, trebleDb, tilt)
        }

        val targetDb = if (smoothOct > 1e-4) {
            applyTrebleGaussianSmoothing(rawDb, sampleRate, logFreqs, gains, bassDb, trebleDb, tilt, smoothOct)
        } else {
            rawDb
        }

        var maxBoostDb = Double.NEGATIVE_INFINITY
        var midEnergySum = 0.0
        var midWeightSum = 0.0
        for (k in 0..half) {
            val db = targetDb[k]
            if (db > maxBoostDb) maxBoostDb = db
            if (k > 0) {
                val freq = (k.toDouble() * sampleRate) / FFT_SIZE
                if (freq in 250.0..4000.0) {
                    // Log-frequency (1/f) weighting matches perceived pink-noise balance
                    val w = 1.0 / freq
                    midEnergySum += (10.0).pow(db / 10.0) * w
                    midWeightSum += w
                }
            }
        }
        val ceilingHeadroomDb = -(maxBoostDb + abs(CEILING_DB))
        val headroomDb = if (loudnessMatch) {
            val matched = if (midWeightSum > 0.0) {
                val avgMidDb = 10.0 * log10(max(midEnergySum / midWeightSum, 1e-12))
                (-avgMidDb).coerceAtMost(12.0)
            } else {
                0.0
            }
            min(matched, ceilingHeadroomDb)
        } else {
            -(max(maxBoostDb, 0.0) + abs(CEILING_DB))
        }

        val re = DoubleArray(FFT_SIZE)
        val im = DoubleArray(FFT_SIZE)
        val dbToLn = ln(10.0) / 20.0

        for (k in 0..half) {
            val logMag = (targetDb[k] + headroomDb) * dbToLn
            re[k] = logMag
            if (k in 1 until half) {
                re[FFT_SIZE - k] = logMag
            }
        }

        // 1. Real cepstrum: c = IFFT(log|H|)
        fft(re, im, inverse = true)

        // 2. Minimum-phase causal lifter
        for (n in 1 until half) {
            re[n] *= 2.0
            im[n] = 0.0
        }
        im[0] = 0.0
        im[half] = 0.0
        for (n in (half + 1) until FFT_SIZE) {
            re[n] = 0.0
            im[n] = 0.0
        }

        // 3. Complex log spectrum: H_log = FFT(c_min)
        fft(re, im, inverse = false)

        // 4. Complex exponential: H = exp(H_log)
        for (k in 0 until FFT_SIZE) {
            val mag = exp(re[k])
            val phase = im[k]
            re[k] = mag * cos(phase)
            im[k] = mag * sin(phase)
        }

        // 5. Minimum-phase impulse response: h = Re(IFFT(H))
        fft(re, im, inverse = true)

        // 6. Truncate to IR_TAPS with smooth half-Hann tail fade
        val ir = FloatArray(IR_TAPS)
        val fadeStart = IR_TAPS - FADE_TAPS
        var peakAbs = 0f
        for (i in 0 until IR_TAPS) {
            var v = re[i]
            if (i >= fadeStart) {
                val t = (i - fadeStart).toDouble() / FADE_TAPS
                v *= 0.5 * (1.0 + cos(PI * t))
            }
            val fv = if (v.isFinite()) v.toFloat() else 0f
            ir[i] = fv
            val a = abs(fv)
            if (a > peakAbs) peakAbs = a
        }

        // Safety clamp against any single-sample peak > -0.5 dBFS (strictly below -0.3 dBFS ceiling)
        if (peakAbs > 0.944f) {
            val scale = 0.944f / peakAbs
            for (i in ir.indices) ir[i] *= scale
        }
        return ir
    }

    private fun evaluateTargetDb(
        freq: Double,
        logFreqs: DoubleArray,
        gains: DoubleArray,
        bassDb: Double,
        trebleDb: Double,
        tiltDbPerOct: Double,
    ): Double {
        var db = interpolateLogDb(freq, logFreqs, gains)
        if (abs(bassDb) > 1e-4) {
            val r = freq / 105.0
            db += bassDb / (1.0 + r * r)
        }
        if (abs(trebleDb) > 1e-4) {
            val r = 8000.0 / max(freq, MIN_LOG_FREQ_HZ)
            db += trebleDb / (1.0 + r * r)
        }
        if (abs(tiltDbPerOct) > 1e-4) {
            db += tiltDbPerOct * log2(max(freq, MIN_LOG_FREQ_HZ) / 1000.0)
        }
        return db
    }

    /**
     * Smooths upper frequencies in uniform log2-frequency space using a Gaussian
     * kernel, fading in with a raised-cosine ramp between 3.0 kHz and 4.5 kHz so
     * midrange accuracy remains untouched while sharp >6 kHz coupler spikes soften.
     */
    private fun applyTrebleGaussianSmoothing(
        rawDb: DoubleArray,
        sampleRate: Int,
        logFreqs: DoubleArray,
        gains: DoubleArray,
        bassDb: Double,
        trebleDb: Double,
        tiltDbPerOct: Double,
        smoothOct: Double,
    ): DoubleArray {
        val nyquist = sampleRate * 0.5
        val logMin = log2(MIN_LOG_FREQ_HZ)
        val logMax = log2(max(nyquist, MIN_LOG_FREQ_HZ * 2.0))
        val span = logMax - logMin
        val step = span / (LOG_GRID_POINTS - 1)

        val logGrid = DoubleArray(LOG_GRID_POINTS) { i ->
            val f = (2.0).pow(logMin + i * step)
            evaluateTargetDb(f, logFreqs, gains, bassDb, trebleDb, tiltDbPerOct)
        }

        val sigmaBins = max(smoothOct / step, 1e-4)
        val radius = max(1, ceil(sigmaBins * 3.0).toInt())
        val kernel = DoubleArray(radius * 2 + 1)
        val invTwoSigmaSq = 1.0 / (2.0 * sigmaBins * sigmaBins)
        for (offset in -radius..radius) {
            kernel[offset + radius] = exp(-(offset * offset) * invTwoSigmaSq)
        }

        val smoothedGrid = DoubleArray(LOG_GRID_POINTS)
        for (i in 0 until LOG_GRID_POINTS) {
            var acc = 0.0
            var wSum = 0.0
            for (offset in -radius..radius) {
                val idx = (i + offset).coerceIn(0, LOG_GRID_POINTS - 1)
                val w = kernel[offset + radius]
                acc += logGrid[idx] * w
                wSum += w
            }
            smoothedGrid[i] = if (wSum > 0.0) acc / wSum else logGrid[i]
        }

        val out = rawDb.copyOf()
        val half = rawDb.size - 1
        for (k in 1..half) {
            val freq = (k.toDouble() * sampleRate) / FFT_SIZE
            if (freq <= SMOOTH_BLEND_START_HZ) continue
            val blend = if (freq >= SMOOTH_BLEND_END_HZ) {
                1.0
            } else {
                val t = (freq - SMOOTH_BLEND_START_HZ) / (SMOOTH_BLEND_END_HZ - SMOOTH_BLEND_START_HZ)
                0.5 * (1.0 - cos(PI * t))
            }
            val pos = ((log2(max(freq, MIN_LOG_FREQ_HZ)) - logMin) / step)
                .coerceIn(0.0, (LOG_GRID_POINTS - 1).toDouble())
            val idxLo = pos.toInt().coerceIn(0, LOG_GRID_POINTS - 2)
            val frac = pos - idxLo
            val smoothVal = smoothedGrid[idxLo] + frac * (smoothedGrid[idxLo + 1] - smoothedGrid[idxLo])
            out[k] = rawDb[k] * (1.0 - blend) + smoothVal * blend
        }
        return out
    }

    fun generateAndSaveWav(
        convolverDir: File,
        profileName: String,
        profileSource: String?,
        graphicEqString: String,
        sampleRate: Int = DEFAULT_SAMPLE_RATE,
        bassShelfDb: Double = 0.0,
        trebleShelfDb: Double = 0.0,
        tiltDbPerOct: Double = 0.0,
        trebleSmoothOct: Double = 0.0,
        loudnessMatch: Boolean = true,
    ): File? {
        val ir = synthesizeMinimumPhaseIr(
            graphicEqString = graphicEqString,
            sampleRate = sampleRate,
            bassShelfDb = bassShelfDb,
            trebleShelfDb = trebleShelfDb,
            tiltDbPerOct = tiltDbPerOct,
            trebleSmoothOct = trebleSmoothOct,
            loudnessMatch = loudnessMatch,
        ) ?: return null
        if (!convolverDir.exists()) convolverDir.mkdirs()

        val tuneSuffix = buildString {
            val parts = mutableListOf<String>()
            if (abs(bassShelfDb) >= 0.05) {
                parts += String.format(java.util.Locale.ENGLISH, "B%+.1f", bassShelfDb)
            }
            if (abs(trebleShelfDb) >= 0.05) {
                parts += String.format(java.util.Locale.ENGLISH, "T%+.1f", trebleShelfDb)
            }
            if (abs(tiltDbPerOct) >= 0.025) {
                parts += String.format(java.util.Locale.ENGLISH, "TL%+.2f", tiltDbPerOct)
            }
            if (trebleSmoothOct >= 0.025) {
                parts += String.format(java.util.Locale.ENGLISH, "SM%d", (trebleSmoothOct * 100.0).roundToInt())
            }
            if (parts.isNotEmpty()) {
                append(" [")
                append(parts.joinToString(" "))
                append("]")
            }
        }
        val rawLabel = buildString {
            append("AutoEQ - ")
            append(profileName.ifBlank { "Headphones" })
            if (!profileSource.isNullOrBlank()) {
                append(" (")
                append(profileSource)
                append(")")
            }
            append(tuneSuffix)
        }
        val safeName = rawLabel
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(80)

        val outFile = File(convolverDir, "$safeName.wav")
        val tmpFile = File(convolverDir, "$safeName.wav.tmp")
        try {
            writeFloat32MonoWav(tmpFile, ir, sampleRate)
            if (!tmpFile.renameTo(outFile)) {
                throw IOException("Failed to move temporary WAV into place: ${outFile.name}")
            }
        } finally {
            if (tmpFile.exists()) {
                tmpFile.delete()
            }
        }
        return outFile
    }

    private fun interpolateLogDb(freqHz: Double, logFreqs: DoubleArray, gains: DoubleArray): Double {
        val lf = ln(max(freqHz, 1.0))
        if (lf <= logFreqs[0]) return gains[0]
        val last = logFreqs.size - 1
        if (lf >= logFreqs[last]) return gains[last]

        var lo = 0
        var hi = last
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (logFreqs[mid] <= lf) lo = mid else hi = mid
        }
        val span = logFreqs[hi] - logFreqs[lo]
        val t = if (span > 1e-12) (lf - logFreqs[lo]) / span else 0.0
        return gains[lo] + t * (gains[hi] - gains[lo])
    }

    private fun writeFloat32MonoWav(file: File, samples: FloatArray, sampleRate: Int) {
        val dataBytes = samples.size * 4
        val buf = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataBytes)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)                  // PCM/IEEE fmt chunk size
        buf.putShort(3)                 // IEEE 754 float (WAVE_FORMAT_IEEE_FLOAT)
        buf.putShort(1)                 // Mono
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * 4)      // Byte rate
        buf.putShort(4)                 // Block align
        buf.putShort(32)                // Bits per sample
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataBytes)
        for (s in samples) buf.putFloat(s)
        FileOutputStream(file).use { it.write(buf.array()) }
    }

    /** In-place iterative Cooley-Tukey radix-2 FFT. */
    private fun fft(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        val sign = if (inverse) 1.0 else -1.0
        var len = 2
        while (len <= n) {
            val ang = sign * 2.0 * PI / len
            val wLenRe = cos(ang)
            val wLenIm = sin(ang)
            val halfLen = len shr 1
            var i = 0
            while (i < n) {
                var wRe = 1.0
                var wIm = 0.0
                for (k in 0 until halfLen) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + halfLen] * wRe - im[i + k + halfLen] * wIm
                    val vIm = re[i + k + halfLen] * wIm + im[i + k + halfLen] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + halfLen] = uRe - vRe
                    im[i + k + halfLen] = uIm - vIm
                    val nextWRe = wRe * wLenRe - wIm * wLenIm
                    wIm = wRe * wLenIm + wIm * wLenRe
                    wRe = nextWRe
                }
                i += len
            }
            len = len shl 1
        }
        if (inverse) {
            val invN = 1.0 / n
            for (i in 0 until n) {
                re[i] *= invN
                im[i] *= invN
            }
        }
    }
}
