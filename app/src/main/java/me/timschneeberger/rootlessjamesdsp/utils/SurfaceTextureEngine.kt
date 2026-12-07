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
import androidx.annotation.StringRes
import androidx.core.graphics.ColorUtils
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.resolveColorAttribute
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Procedural, GPU-cached dead-space background textures rendered once per
 * (style, intensity, theme colors) as a seamless tile and drawn with zero
 * per-frame CPU overhead via BitmapShader.
 */
object SurfaceTextureEngine {

    enum class Style(
        val prefValue: String,
        @StringRes val titleResId: Int,
    ) {
        NONE("none", R.string.bg_texture_none),
        BRUSHED("brushed", R.string.bg_texture_brushed),
        GRILLE("grille", R.string.bg_texture_grille),
        SILK("silk", R.string.bg_texture_silk),
        FABRIC("fabric", R.string.bg_texture_fabric),
        DOTGRID("dotgrid", R.string.bg_texture_dotgrid),
        VELVET("velvet", R.string.bg_texture_velvet),
        MARBLE("marble", R.string.bg_texture_marble),
        FILM("film", R.string.bg_texture_film),
        ROCK("rock", R.string.bg_texture_rock);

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

    private val tileCache = LruCache<String, Bitmap>(16)

    fun currentStyle(prefs: Preferences.App): Style =
        Style.fromPref(prefs.get<String>(R.string.key_appearance_bg_texture))

    fun currentIntensity(prefs: Preferences.App): Intensity =
        Intensity.fromPref(prefs.get<String>(R.string.key_appearance_bg_texture_intensity))

    fun createBackgroundDrawable(context: Context, prefs: Preferences.App): Drawable =
        createDrawableForStyle(
            context = context,
            style = currentStyle(prefs),
            intensity = currentIntensity(prefs),
            previewScaleFactor = 1.0f,
        )

    fun createPreviewDrawable(
        context: Context,
        style: Style,
        prefs: Preferences.App,
    ): Drawable = createDrawableForStyle(
        context = context,
        style = style,
        intensity = currentIntensity(prefs),
        previewScaleFactor = when (style) {
            Style.MARBLE, Style.SILK -> 0.62f
            Style.VELVET -> 0.80f
            else -> 0.85f
        },
    )

    fun createDrawableForStyle(
        context: Context,
        style: Style,
        intensity: Intensity,
        previewScaleFactor: Float = 1.0f,
    ): Drawable {
        val bgColor = context.resolveColorAttribute(android.R.attr.colorBackground)
        if (style == Style.NONE) {
            return ColorDrawable(bgColor)
        }
        val primaryColor = context.resolveColorAttribute(com.google.android.material.R.attr.colorPrimary)
        val onBgColor = context.resolveColorAttribute(com.google.android.material.R.attr.colorOnBackground)

        // Derive a contrasting tone anchored in the selected theme's accent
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
        val baseScale = when (style) {
            Style.MARBLE -> 1.85f
            Style.SILK -> 1.95f
            Style.VELVET -> 1.60f
            Style.ROCK -> 1.15f
            Style.BRUSHED -> 1.10f
            Style.GRILLE -> 1.0f
            Style.FABRIC -> 1.0f
            Style.DOTGRID -> 1.0f
            Style.FILM -> 1.0f
            Style.NONE -> 1.0f
        }
        return TiledTextureDrawable(tile, baseScale * previewScaleFactor)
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
            Style.BRUSHED -> renderBrushedTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg)
            Style.GRILLE -> renderGrilleTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg)
            Style.SILK -> renderSilkTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg)
            Style.FABRIC -> renderFabricTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg)
            Style.DOTGRID -> renderDotGridTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg)
            Style.VELVET -> renderVelvetTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg)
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
     * 1. Brushed Anodized: ultra-fine horizontal aluminum hairlines with a soft warm sheen.
     */
    private fun renderBrushedTile(
        pixels: IntArray,
        size: Int,
        bgR: Int, bgG: Int, bgB: Int,
        cR: Int, cG: Int, cB: Int,
        scale: Float,
        isDarkBg: Boolean,
    ) {
        val twoPi = (2.0 * PI).toFloat()
        val rowAmp = FloatArray(size)
        val rowPhase = FloatArray(size)
        var seed = 0x1A2B3C4D
        for (y in 0 until size) {
            seed = nextXorShift(seed)
            val r1 = (seed and 0xFFFF) / 65535f
            seed = nextXorShift(seed)
            val r2 = (seed and 0xFFFF) / 65535f
            rowAmp[y] = (r1 - 0.5f) * 2f
            rowPhase[y] = r2 * twoPi
        }

        val sheenStrength = (if (isDarkBg) 0.11f else 0.09f) * scale
        val grainStrength = (if (isDarkBg) 9.5f else 8.0f) * scale
        val lightDir = if (isDarkBg) 1f else -1f

        var idx = 0
        for (y in 0 until size) {
            val v = y.toFloat() / size
            // Smooth periodic sheen band across vertical height
            val sheenBand = (0.5f + 0.5f * cos(v * twoPi - 0.8f)).pow(2.2f)
            val baseRow = rowAmp[y]
            val p = rowPhase[y]
            for (x in 0 until size) {
                val u = x.toFloat() / size
                // Periodic horizontal brushed streaks
                val streak = baseRow * (0.62f + 0.38f * sin(u * twoPi * 2f + p))
                seed = nextXorShift(seed)
                val fine = (((seed and 0xFFFF) / 65535f) - 0.5f) * 0.45f
                val lum = (streak + fine) * grainStrength * lightDir
                val tint = (sheenBand * sheenStrength + if (streak > 0f) streak * 0.045f * scale else 0f)
                    .coerceIn(0f, 0.35f)

                val r = (bgR + (cR - bgR) * tint + lum).toInt().coerceIn(0, 255)
                val g = (bgG + (cG - bgG) * tint + lum).toInt().coerceIn(0, 255)
                val b = (bgB + (cB - bgB) * tint + lum).toInt().coerceIn(0, 255)
                pixels[idx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    /**
     * 2. Acoustic Grille: staggered studio-monitor micro-perforations with subtle rim glint.
     */
    private fun renderGrilleTile(
        pixels: IntArray,
        size: Int,
        bgR: Int, bgG: Int, bgB: Int,
        cR: Int, cG: Int, cB: Int,
        scale: Float,
        isDarkBg: Boolean,
    ) {
        val spacing = 16 // divides 256 cleanly (16 x 16 cells)
        val half = spacing / 2f
        val holeRadius = 2.6f
        val rimRadius = 3.5f
        val pitDepth = (if (isDarkBg) -12f else -14f) * scale
        val rimMix = (if (isDarkBg) 0.16f else 0.13f) * scale

        var idx = 0
        for (y in 0 until size) {
            val row = y / spacing
            val dy = (y % spacing) - half + 0.5f
            val xShift = if ((row and 1) == 1) spacing / 2 else 0
            for (x in 0 until size) {
                val sx = (x + xShift) % spacing
                val dx = sx - half + 0.5f
                val dist = sqrt(dx * dx + dy * dy)

                var lum = 0f
                var tint = 0f
                if (dist < holeRadius) {
                    val t = 1f - (dist / holeRadius)
                    lum = pitDepth * (0.55f + 0.45f * t)
                } else if (dist < rimRadius && dy > 0.3f) {
                    // Subtle lower-edge rim specular catchlight
                    val edge = 1f - abs(dist - holeRadius) / (rimRadius - holeRadius)
                    tint = edge * rimMix * (dy / rimRadius)
                }

                val r = (bgR + (cR - bgR) * tint + lum).toInt().coerceIn(0, 255)
                val g = (bgG + (cG - bgG) * tint + lum).toInt().coerceIn(0, 255)
                val b = (bgB + (cB - bgB) * tint + lum).toInt().coerceIn(0, 255)
                pixels[idx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    /**
     * 3. Soft Silk Waves: wide, calm domain-warped topographic ribbons with smooth matte flow.
     */
    private fun renderSilkTile(
        pixels: IntArray,
        size: Int,
        bgR: Int, bgG: Int, bgB: Int,
        cR: Int, cG: Int, cB: Int,
        scale: Float,
        isDarkBg: Boolean,
    ) {
        val twoPi = (2.0 * PI).toFloat()
        val g1 = buildNoiseGrid(4, 3571)
        val g2 = buildNoiseGrid(8, 7919)

        val ribbonAlpha = (if (isDarkBg) 0.19f else 0.15f) * scale
        val glowAlpha = (if (isDarkBg) 0.08f else 0.06f) * scale

        var idx = 0
        for (y in 0 until size) {
            val v = y.toFloat() / size
            for (x in 0 until size) {
                val u = x.toFloat() / size
                val n1 = samplePeriodic(g1, 4, u, v)
                val n2 = samplePeriodic(g2, 8, u + n1 * 0.18f, v - n1 * 0.15f)
                val smooth = n1 * 0.68f + n2 * 0.32f

                // Broad, calm flowing bands (much gentler & cleaner than busy marble veins)
                val phase = (u * 1f + v * 1f) * twoPi + smooth * 4.2f
                val band = (1f - abs(sin(phase))).pow(3.6f)
                val secondary = (0.5f + 0.5f * cos((u - v) * twoPi + n1 * 3.0f)).pow(2.5f) * glowAlpha
                val alpha = (band * ribbonAlpha + secondary).coerceIn(0f, 0.38f)

                val r = (bgR + (cR - bgR) * alpha).toInt().coerceIn(0, 255)
                val g = (bgG + (cG - bgG) * alpha).toInt().coerceIn(0, 255)
                val b = (bgB + (cB - bgB) * alpha).toInt().coerceIn(0, 255)
                pixels[idx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    /**
     * 4. Acoustic Fabric: fine diagonal twill speaker-cloth weave with subtle warm textile depth.
     */
    private fun renderFabricTile(
        pixels: IntArray,
        size: Int,
        bgR: Int, bgG: Int, bgB: Int,
        cR: Int, cG: Int, cB: Int,
        scale: Float,
        isDarkBg: Boolean,
    ) {
        val threadLum = (if (isDarkBg) 7.5f else 6.5f) * scale
        val threadTint = (if (isDarkBg) 0.085f else 0.07f) * scale
        val sign = if (isDarkBg) 1f else -1f

        var idx = 0
        for (y in 0 until size) {
            for (x in 0 until size) {
                // Classic 2x2 diagonal speaker-grille twill weave (period 8 divides 256 cleanly)
                val diagA = (x + y) and 7
                val diagB = (x - y) and 7
                val warp = if (diagA < 4) 1f else -0.65f
                val weft = if (diagB < 2) 0.55f else -0.25f
                val micro = if (((x xor y) and 1) == 0) 0.20f else -0.20f
                val weave = (warp * 0.65f + weft * 0.25f + micro * 0.10f)

                val lum = weave * threadLum * sign
                val tint = if (weave > 0f) weave * threadTint else 0f

                val r = (bgR + (cR - bgR) * tint + lum).toInt().coerceIn(0, 255)
                val g = (bgG + (cG - bgG) * tint + lum).toInt().coerceIn(0, 255)
                val b = (bgB + (cB - bgB) * tint + lum).toInt().coerceIn(0, 255)
                pixels[idx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    /**
     * 5. Studio Dot Grid: clean Braun / Teenage Engineering precision pinpoint grid.
     */
    private fun renderDotGridTile(
        pixels: IntArray,
        size: Int,
        bgR: Int, bgG: Int, bgB: Int,
        cR: Int, cG: Int, cB: Int,
        scale: Float,
        isDarkBg: Boolean,
    ) {
        val step = 16 // 16px crisp grid dividing 256 cleanly
        val half = step / 2
        val baseAlpha = (if (isDarkBg) 0.22f else 0.18f) * scale

        var idx = 0
        for (y in 0 until size) {
            val gy = y / step
            val dy = abs((y % step) - half).toFloat()
            for (x in 0 until size) {
                val gx = x / step
                val dx = abs((x % step) - half).toFloat()
                val dist = sqrt(dx * dx + dy * dy)

                var alpha = 0f
                val isMajor = ((gx and 3) == 0) && ((gy and 3) == 0)
                val radius = if (isMajor) 1.55f else 1.15f
                if (dist < radius) {
                    val falloff = 1f - (dist / radius)
                    alpha = (falloff * baseAlpha * if (isMajor) 1.45f else 0.85f).coerceIn(0f, 0.45f)
                }

                val r = (bgR + (cR - bgR) * alpha).toInt().coerceIn(0, 255)
                val g = (bgG + (cG - bgG) * alpha).toInt().coerceIn(0, 255)
                val b = (bgB + (cB - bgB) * alpha).toInt().coerceIn(0, 255)
                pixels[idx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    /**
     * 6. Velvet Matte: whisper-soft ambient cloud with ultra-fine anti-banding OLED frost.
     */
    private fun renderVelvetTile(
        pixels: IntArray,
        size: Int,
        bgR: Int, bgG: Int, bgB: Int,
        cR: Int, cG: Int, cB: Int,
        scale: Float,
        isDarkBg: Boolean,
    ) {
        val gSoft = buildNoiseGrid(4, 5237)
        val glowStrength = (if (isDarkBg) 0.12f else 0.09f) * scale
        val ditherStrength = (if (isDarkBg) 3.8f else 3.2f) * scale
        var seed = 0x6B4C91E3

        var idx = 0
        for (y in 0 until size) {
            val v = y.toFloat() / size
            for (x in 0 until size) {
                val u = x.toFloat() / size
                val cloud = samplePeriodic(gSoft, 4, u, v)
                // Gentle matte radiance + triangular micro-dither to prevent 8-bit OLED banding
                val tint = (cloud * cloud * glowStrength).coerceIn(0f, 0.25f)
                seed = nextXorShift(seed)
                val a = ((seed and 0xFFFF) / 32767.5f) - 1f
                seed = nextXorShift(seed)
                val b = ((seed and 0xFFFF) / 32767.5f) - 1f
                val dither = (a + b) * 0.5f * ditherStrength

                val r = (bgR + (cR - bgR) * tint + dither).toInt().coerceIn(0, 255)
                val g = (bgG + (cG - bgG) * tint + dither).toInt().coerceIn(0, 255)
                val bl = (bgB + (cB - bgB) * tint + dither).toInt().coerceIn(0, 255)
                pixels[idx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
            }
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

        val g1 = buildNoiseGrid(8, 1013)
        val g2 = buildNoiseGrid(16, 4099)
        val g3 = buildNoiseGrid(32, 9973)

        var idx = 0
        for (y in 0 until size) {
            val v = y.toFloat() / size
            for (x in 0 until size) {
                val u = x.toFloat() / size

                val n1 = samplePeriodic(g1, 8, u, v)
                val n2 = samplePeriodic(g2, 16, u + n1 * 0.14f, v - n1 * 0.11f)
                val n3 = samplePeriodic(g3, 32, u - n2 * 0.07f, v + n2 * 0.07f)
                val fbm = n1 * 0.56f + n2 * 0.30f + n3 * 0.14f

                val phase = (u * 2f + v * 1f) * twoPi + fbm * 8.2f
                val contourA = (1f - abs(sin(phase))).pow(6.5f)
                val phaseB = (u * 1f - v * 2f) * twoPi + (n2 * 5.4f + n3 * 2.1f)
                val contourB = (1f - abs(sin(phaseB))).pow(9.0f) * 0.55f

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
            seed = nextXorShift(seed)
            val a = ((seed and 0xFFFF) / 32767.5f) - 1f
            seed = nextXorShift(seed)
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

                seed = nextXorShift(seed)
                val rnd = (seed and 0xFFFF) / 65535f

                var mix = stone * mottleAmt
                var shade = (stone - 0.5f) * 10f * scale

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

    private fun nextXorShift(s: Int): Int {
        var v = s
        v = v xor (v shl 13)
        v = v xor (v ushr 17)
        v = v xor (v shl 5)
        return v
    }

    private fun buildNoiseGrid(gridSize: Int, salt: Int): FloatArray {
        val arr = FloatArray(gridSize * gridSize)
        var s = salt * 747796405 + 289133645
        for (i in arr.indices) {
            s = nextXorShift(s)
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
