package me.timschneeberger.rootlessjamesdsp.utils

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * Synthesizes a 48 kHz minimum-phase FIR impulse response WAV directly from an
 * AutoEQ GraphicEQ frequency response string ("GraphicEQ: f1 g1; f2 g2; ...").
 *
 * Uses real-cepstrum Hilbert minimum-phase reconstruction (same technique as
 * jaakkopasanen/AutoEq) with headroom normalization so the resulting impulse
 * loads cleanly into libjamesdsp's NEON PFFFT convolver with minimal group delay
 * and zero digital clipping.
 */
object AutoEqImpulseGenerator {
    private const val FFT_SIZE = 16384
    private const val IR_TAPS = 4096
    private const val FADE_TAPS = 512
    private const val DEFAULT_SAMPLE_RATE = 48000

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
    ): FloatArray? {
        val points = parseGraphicEq(graphicEqString)
        if (points.size < 2) return null

        val logFreqs = DoubleArray(points.size) { ln(points[it].freqHz) }
        val gains = DoubleArray(points.size) { points[it].gainDb }
        val bassDb = bassShelfDb.coerceIn(-6.0, 6.0)
        val trebleDb = trebleShelfDb.coerceIn(-4.0, 4.0)

        val half = FFT_SIZE / 2
        val targetDb = DoubleArray(half + 1)
        var maxBoostDb = 0.0
        for (k in 0..half) {
            val freq = if (k == 0) points.first().freqHz else (k.toDouble() * sampleRate) / FFT_SIZE
            var db = interpolateLogDb(freq, logFreqs, gains)
            if (abs(bassDb) > 1e-4) {
                val r = freq / 105.0
                db += bassDb / (1.0 + r * r)
            }
            if (abs(trebleDb) > 1e-4) {
                val r = 8000.0 / max(freq, 20.0)
                db += trebleDb / (1.0 + r * r)
            }
            targetDb[k] = db
            if (db > maxBoostDb) maxBoostDb = db
        }
        val headroomDb = -(maxBoostDb + 0.3)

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

        // Safety clamp against any single-sample peak > -0.5 dBFS
        if (peakAbs > 0.944f) {
            val scale = 0.944f / peakAbs
            for (i in ir.indices) ir[i] *= scale
        }
        return ir
    }

    fun generateAndSaveWav(
        convolverDir: File,
        profileName: String,
        profileSource: String?,
        graphicEqString: String,
        sampleRate: Int = DEFAULT_SAMPLE_RATE,
        bassShelfDb: Double = 0.0,
        trebleShelfDb: Double = 0.0,
    ): File? {
        val ir = synthesizeMinimumPhaseIr(graphicEqString, sampleRate, bassShelfDb, trebleShelfDb) ?: return null
        if (!convolverDir.exists()) convolverDir.mkdirs()

        val tuneSuffix = buildString {
            val hasB = abs(bassShelfDb) >= 0.05
            val hasT = abs(trebleShelfDb) >= 0.05
            if (hasB || hasT) {
                append(" [")
                if (hasB) append(String.format(java.util.Locale.ENGLISH, "B%+.1f", bassShelfDb))
                if (hasB && hasT) append(" ")
                if (hasT) append(String.format(java.util.Locale.ENGLISH, "T%+.1f", trebleShelfDb))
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
        writeFloat32MonoWav(outFile, ir, sampleRate)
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
