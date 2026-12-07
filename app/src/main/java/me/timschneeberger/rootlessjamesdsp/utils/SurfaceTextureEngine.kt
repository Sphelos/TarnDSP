package me.timschneeberger.rootlessjamesdsp.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import android.view.View
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.resolveColorAttribute
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * Procedural, GPU-cached dead-space background textures (Marble Vein, Film Grain, Rock Grain)
 * rendered once per (style, intensity, theme colors) as a seamless tile and drawn with
 * zero per-frame CPU overhead via BitmapShader.
 */
object SurfaceTextureEngine {

    enum class Style(val prefValue: String) {
        NONE("none"),
        MARBLE("marble"),
        FILM("film"),
        ROCK("rock");

        companion object {
            fun fromPref(value: String?): Style =
                values().firstOrNull { it.prefValue == value } ?: NONE
        }
    }

    enum class Intensity(val prefValue: String, val scale: Float) {
        SUBTLE("subtle", 0.65f),
        BALANCED("balanced", 1.0f),
        EXPRESSIVE("expressive", 1.50f);

        companion object {
            fun fromPref(value: String?): Intensity =
                values().firstOrNull { it.prefValue == value } ?: BALANCED
        }
    }

    private val tileCache = LruCache<String, Bitmap>(4)

    fun currentStyle(prefs: Preferences.App): Style =
        Style.fromPref(prefs.get<String>(R.string.key_appearance_bg_texture))

    fun currentIntensity(prefs: Preferences.App): Intensity =
        Intensity.fromPref(prefs.get<String>(R.string.key_appearance_bg_texture_intensity))

    fun createBackgroundDrawable(context: Context, prefs: Preferences.App): Drawable {
        val bgColor = context.resolveColorAttribute(android.R.attr.colorBackground)
        val style = currentStyle(prefs)
        if (style == Style.NONE) {
            return ColorDrawable(bgColor)
        }
        val intensity = currentIntensity(prefs)
        val primaryColor = context.resolveColorAttribute(com.google.android.material.R.attr.colorPrimary)
        val onBgColor = context.resolveColorAttribute(com.google.android.material.R.attr.colorOnBackground)

        // Derive a contrasting mineral tone anchored in the selected theme's accent
        val isDarkBg = ColorUtils.calculateLuminance(bgColor) < 0.35
        val contrastColor = if (isDarkBg) {
            ColorUtils.blendARGB(primaryColor, onBgColor, 0.24f)
        } else {
            ColorUtils.blendARGB(primaryColor, onBgColor, 0.22f)
        }

        val key = "${style.prefValue}|${intensity.prefValue}|$bgColor|$contrastColor"
        val tile = tileCache.get(key) ?: generateTile(style, intensity, bgColor, contrastColor, isDarkBg).also {
            tileCache.put(key, it)
        }
        val tileScale = when (style) {
            Style.MARBLE -> 1.85f
            Style.ROCK -> 1.15f
            Style.FILM -> 1.0f
            Style.NONE -> 1.0f
        }
        return TiledTextureDrawable(tile, tileScale)
    }

    fun applyToView(view: View?, prefs: Preferences.App) {
        view ?: return
        view.background = createBackgroundDrawable(view.context, prefs)
    }

    private fun generateTile(
        style: Style,
        intensity: Intensity,
        @ColorInt bgColor: Int,
        @ColorInt contrastColor: Int,
        isDarkBg: Boolean,
    ): Bitmap {
        val size = 256
        val pixels = IntArray(size * size)
        val bgR = Color.red(bgColor)
        val bgG = Color.green(bgColor)
        val bgB = Color.blue(bgColor)
        val cR = Color.red(contrastColor)
        val cG = Color.green(contrastColor)
        val cB = Color.blue(contrastColor)

        when (style) {
            Style.MARBLE -> renderMarbleTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg)
            Style.FILM -> renderFilmGrainTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg)
            Style.ROCK -> renderRockGrainTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg)
            Style.NONE -> pixels.fill(bgColor)
        }

        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, size, 0, 0, size, size)
        }
    }

    /**
     * Seamless periodic domain-warped contour/marble veins (inspired by architectural stone
     * and topographic light-and-shadow relief).
     */
    private fun renderMarbleTile(
        pixels: IntArray,
        size: Int,
        bgR: Int, bgG: Int, bgB: Int,
        cR: Int, cG: Int, cB: Int,
        scale: Float,
        isDarkBg: Boolean,
    ) {
        val baseVeinAlpha = (if (isDarkBg) 0.24f else 0.19f) * scale
        val baseShadowAlpha = (if (isDarkBg) 0.10f else 0.08f) * scale
        val twoPi = (2.0 * PI).toFloat()

        // Precompute periodic grid tables for fast tileable value noise
        val g1 = buildNoiseGrid(8, 1013)
        val g2 = buildNoiseGrid(16, 4099)
        val g3 = buildNoiseGrid(32, 9973)

        var idx = 0
        for (y in 0 until size) {
            val v = y.toFloat() / size
            for (x in 0 until size) {
                val u = x.toFloat() / size

                // Domain-warped periodic FBM
                val n1 = samplePeriodic(g1, 8, u, v)
                val n2 = samplePeriodic(g2, 16, u + n1 * 0.14f, v - n1 * 0.11f)
                val n3 = samplePeriodic(g3, 32, u - n2 * 0.07f, v + n2 * 0.07f)
                val fbm = n1 * 0.56f + n2 * 0.30f + n3 * 0.14f

                // Flowing diagonal contour veins + delicate topographic rings
                val phase = (u * 2f + v * 1f) * twoPi + fbm * 8.2f
                val contourA = (1f - abs(sin(phase))).pow(6.5f)
                val phaseB = (u * 1f - v * 2f) * twoPi + (n2 * 5.4f + n3 * 2.1f)
                val contourB = (1f - abs(sin(phaseB))).pow(9.0f) * 0.55f

                // Soft broad mineral sheen
                val sheen = (fbm * fbm) * baseShadowAlpha
                val alpha = ((contourA + contourB) * baseVeinAlpha + sheen).coerceIn(0f, 0.55f)

                val r = (bgR + (cR - bgR) * alpha).toInt().coerceIn(0, 255)
                val g = (bgG + (cG - bgG) * alpha).toInt().coerceIn(0, 255)
                val b = (bgB + (cB - bgB) * alpha).toInt().coerceIn(0, 255)
                pixels[idx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    /**
     * Seamless analog 35mm film grain with subtle theme-tinted silver halide stipple.
     */
    private fun renderFilmGrainTile(
        pixels: IntArray,
        size: Int,
        bgR: Int, bgG: Int, bgB: Int,
        cR: Int, cG: Int, cB: Int,
        scale: Float,
        isDarkBg: Boolean,
    ) {
        var seed = 0x51A7F31D
        val strength = (if (isDarkBg) 0.14f else 0.11f) * scale
        val lumaJitter = (if (isDarkBg) 13f else 11f) * scale

        for (i in pixels.indices) {
            // Fast xorshift32 triangular noise in [-1, 1]
            seed = seed xor (seed shl 13)
            seed = seed xor (seed ushr 17)
            seed = seed xor (seed shl 5)
            val a = ((seed and 0xFFFF) / 32767.5f) - 1f
            seed = seed xor (seed shl 13)
            seed = seed xor (seed ushr 17)
            seed = seed xor (seed shl 5)
            val b = ((seed and 0xFFFF) / 32767.5f) - 1f
            val n = (a + b) * 0.5f

            val tintMix = if (n > 0f) n * strength else 0f
            val lumDelta = n * lumaJitter
            val r = (bgR + (cR - bgR) * tintMix + lumDelta).toInt().coerceIn(0, 255)
            val g = (bgG + (cG - bgG) * tintMix + lumDelta).toInt().coerceIn(0, 255)
            val bl = (bgB + (cB - bgB) * tintMix + lumDelta).toInt().coerceIn(0, 255)
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
        }
    }

    /**
     * Seamless tactile matte rock/mineral granite texture with multi-scale stone mottling
     * and fine contrasting mineral flecks.
     */
    private fun renderRockGrainTile(
        pixels: IntArray,
        size: Int,
        bgR: Int, bgG: Int, bgB: Int,
        cR: Int, cG: Int, cB: Int,
        scale: Float,
        isDarkBg: Boolean,
    ) {
        val gCoarse = buildNoiseGrid(12, 2311)
        val gMed = buildNoiseGrid(32, 6133)
        var seed = 0x2F6E2B1

        val mottleAmt = (if (isDarkBg) 0.10f else 0.08f) * scale
        val fleckAmt = (if (isDarkBg) 0.24f else 0.19f) * scale
        val pitDelta = (if (isDarkBg) -10f else -12f) * scale

        var idx = 0
        for (y in 0 until size) {
            val v = y.toFloat() / size
            for (x in 0 until size) {
                val u = x.toFloat() / size
                val coarse = samplePeriodic(gCoarse, 12, u, v)
                val med = samplePeriodic(gMed, 32, u, v)
                val stone = coarse * 0.55f + med * 0.45f

                seed = seed xor (seed shl 13)
                seed = seed xor (seed ushr 17)
                seed = seed xor (seed shl 5)
                val rnd = (seed and 0xFFFF) / 65535f

                var mix = stone * mottleAmt
                var shade = (stone - 0.5f) * 10f * scale

                // Fine contrasting mineral crystals & dark stone pores
                if (rnd > 0.945f) {
                    mix += ((rnd - 0.945f) / 0.055f) * fleckAmt
                } else if (rnd < 0.07f) {
                    shade += pitDelta * (1f - rnd / 0.07f)
                }

                mix = mix.coerceIn(0f, 0.45f)
                val r = (bgR + (cR - bgR) * mix + shade).toInt().coerceIn(0, 255)
                val g = (bgG + (cG - bgG) * mix + shade).toInt().coerceIn(0, 255)
                val b = (bgB + (cB - bgB) * mix + shade).toInt().coerceIn(0, 255)
                pixels[idx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    private fun buildNoiseGrid(gridSize: Int, salt: Int): FloatArray {
        val arr = FloatArray(gridSize * gridSize)
        var s = salt * 747796405 + 289133645
        for (i in arr.indices) {
            s = s xor (s shl 13)
            s = s xor (s ushr 17)
            s = s xor (s shl 5)
            arr[i] = (s and 0xFFFF) / 65535f
        }
        return arr
    }

    private fun samplePeriodic(grid: FloatArray, n: Int, u: Float, v: Float): Float {
        val fx = ((u % 1f) + 1f) % 1f * n
        val fy = ((v % 1f) + 1f) % 1f * n
        val x0 = fx.toInt() % n
        val y0 = fy.toInt() % n
        val x1 = (x0 + 1) % n
        val y1 = (y0 + 1) % n
        val tx = smoothstep(fx - fx.toInt())
        val ty = smoothstep(fy - fy.toInt())

        val v00 = grid[y0 * n + x0]
        val v10 = grid[y0 * n + x1]
        val v01 = grid[y1 * n + x0]
        val v11 = grid[y1 * n + x1]

        val top = v00 + (v10 - v00) * tx
        val bot = v01 + (v11 - v01) * tx
        return top + (bot - top) * ty
    }

    private fun smoothstep(t: Float): Float = t * t * (3f - 2f * t)

    private class TiledTextureDrawable(
        bitmap: Bitmap,
        tileScale: Float,
    ) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            shader = BitmapShader(bitmap, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT).apply {
                if (tileScale != 1f) {
                    setLocalMatrix(Matrix().apply { setScale(tileScale, tileScale) })
                }
            }
        }

        override fun draw(canvas: Canvas) {
            canvas.drawRect(bounds, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.OPAQUE
    }
}
