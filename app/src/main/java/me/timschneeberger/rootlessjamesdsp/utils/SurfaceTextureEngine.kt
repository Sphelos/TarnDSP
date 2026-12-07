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
 *
 * All patterns are calibrated for both standard dark/light palettes AND Pure Black
 * AMOLED (#000000) so dark valleys never crush raised structures to invisibility,
 * and tile scale adapts cleanly to display density (dp) across phones and tablets.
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
        SUBTLE("subtle", 0.50f),
        BALANCED("balanced", 1.0f),
        EXPRESSIVE("expressive", 1.65f);

        companion object {
            fun fromPref(value: String?): Intensity =
                values().firstOrNull { it.prefValue == value } ?: BALANCED
        }
    }

    private val tileCache = LruCache<String, Bitmap>(20)

    fun currentStyle(prefs: Preferences.App): Style =
        Style.fromPref(prefs.get<String>(R.string.key_appearance_bg_texture))

    fun currentIntensity(prefs: Preferences.App): Intensity =
        Intensity.fromPref(prefs.get<String>(R.string.key_appearance_bg_texture_intensity))

    fun createBackgroundDrawable(context: Context, prefs: Preferences.App): Drawable =
        createDrawableForStyle(
            context = context,
            style = currentStyle(prefs),
            intensity = currentIntensity(prefs),
            isPreview = false,
        )

    fun createPreviewDrawable(
        context: Context,
        style: Style,
        prefs: Preferences.App,
    ): Drawable = createDrawableForStyle(
        context = context,
        style = style,
        intensity = currentIntensity(prefs),
        isPreview = true,
    )

    fun createDrawableForStyle(
        context: Context,
        style: Style,
        intensity: Intensity,
        isPreview: Boolean = false,
    ): Drawable {
        val bgColor = context.resolveColorAttribute(android.R.attr.colorBackground)
        if (style == Style.NONE) {
            return ColorDrawable(bgColor)
        }
        val primaryColor = context.resolveColorAttribute(com.google.android.material.R.attr.colorPrimary)
        val onBgColor = context.resolveColorAttribute(com.google.android.material.R.attr.colorOnBackground)

        val bgLuma = ColorUtils.calculateLuminance(bgColor)
        val isDarkBg = bgLuma < 0.35
        val isPureBlack = bgLuma < 0.015

        // Derive a clear contrasting mineral/accent tone that remains luminous on Pure Black AMOLED
        val contrastColor = when {
            isPureBlack -> ColorUtils.blendARGB(primaryColor, onBgColor, 0.34f)
            isDarkBg -> ColorUtils.blendARGB(primaryColor, onBgColor, 0.28f)
            else -> ColorUtils.blendARGB(primaryColor, onBgColor, 0.24f)
        }

        val key = "${style.prefValue}|${intensity.prefValue}|$bgColor|$contrastColor"
        val tile = tileCache.get(key) ?: generateTile(
            style = style,
            intensity = intensity,
            bgColor = bgColor,
            contrastColor = contrastColor,
            isDarkBg = isDarkBg,
            isPureBlack = isPureBlack,
        ).also {
            tileCache.put(key, it)
        }

        // Normalize physical pattern size to screen density (2.5x baseline) so textures look crisp on
        // 440+ ppi phones and tablets alike without moire or microscopic dots.
        val densityFactor = (context.resources.displayMetrics.density / 2.2f).coerceIn(0.85f, 1.85f)
        val fullScale = when (style) {
            Style.MARBLE -> 1.85f * densityFactor
            Style.SILK -> 2.15f * densityFactor
            Style.VELVET -> 2.60f * densityFactor
            Style.BRUSHED -> 1.65f * densityFactor
            Style.GRILLE -> 1.45f * densityFactor
            Style.FABRIC -> 1.50f * densityFactor
            Style.DOTGRID -> 1.60f * densityFactor
            Style.ROCK -> 1.35f * densityFactor
            Style.FILM -> 1.25f * densityFactor
            Style.NONE -> 1.0f
        }

        // Keep previews crisp and readable inside 106dp x 136dp cards (zoom macro patterns in slightly
        // so ribbons/veins are visible, keep geometric patterns razor-sharp with no muddy downscaling).
        val tileScale = if (isPreview) {
            when (style) {
                Style.MARBLE -> 0.95f * densityFactor
                Style.SILK -> 1.05f * densityFactor
                Style.VELVET -> 1.15f * densityFactor
                Style.BRUSHED -> 1.15f * densityFactor
                Style.GRILLE -> 1.05f * densityFactor
                Style.FABRIC -> 1.10f * densityFactor
                Style.DOTGRID -> 1.15f * densityFactor
                Style.ROCK -> 1.05f * densityFactor
                Style.FILM -> 1.0f * densityFactor
                Style.NONE -> 1.0f
            }
        } else {
            fullScale
        }

        val filterBitmap = style != Style.FILM
        return TiledTextureDrawable(tile, tileScale, filterBitmap)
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
        isPureBlack: Boolean,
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
            Style.BRUSHED -> renderBrushedTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg, isPureBlack)
            Style.GRILLE -> renderGrilleTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg, isPureBlack)
            Style.SILK -> renderSilkTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg)
            Style.FABRIC -> renderFabricTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg, isPureBlack)
            Style.DOTGRID -> renderDotGridTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg)
            Style.VELVET -> renderVelvetTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg, isPureBlack)
            Style.MARBLE -> renderMarbleTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg)
            Style.FILM -> renderFilmGrainTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg, isPureBlack)
            Style.ROCK -> renderRockGrainTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg, isPureBlack)
            Style.NONE -> pixels.fill(bgColor)
        }

        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, size, 0, 0, size, size)
        }
    }

    /**
     * 1. Brushed Anodized: crisp horizontal aluminum hairlines with a smooth vertical anodized sheen.
     * Calibrated so streaks remain clearly visible on Pure Black AMOLED as well as regular themes.
     */
    private fun renderBrushedTile(
        pixels: IntArray,
        size: Int,
        bgR: Int, bgG: Int, bgB: Int,
        cR: Int, cG: Int, cB: Int,
        scale: Float,
        isDarkBg: Boolean,
        isPureBlack: Boolean,
    ) {
        val twoPi = (2.0 * PI).toFloat()
        val rowVal = FloatArray(size)
        val rowPhase = FloatArray(size)
        var seed = 0x1A2B3C4D
        for (y in 0 until size) {
            seed = nextXorShift(seed)
            val r1 = (seed and 0xFFFF) / 65535f
            seed = nextXorShift(seed)
            val r2 = (seed and 0xFFFF) / 65535f
            // Sharp hairlines with occasional brighter machined scratches
            rowVal[y] = r1 * r1
            rowPhase[y] = r2 * twoPi
        }

        val sheenStrength = (if (isDarkBg) 0.14f else 0.11f) * scale
        val streakStrength = (if (isDarkBg) 0.19f else 0.15f) * scale
        val fineJitter = (if (isPureBlack) 8f else 7f) * scale
        val dir = if (isDarkBg) 1f else -1f

        var idx = 0
        for (y in 0 until size) {
            val v = y.toFloat() / size
            val sheenBand = (0.5f + 0.5f * cos(v * twoPi - 0.7f)).pow(2.0f)
            val rv = rowVal[y]
            val p = rowPhase[y]
            for (x in 0 until size) {
                val u = x.toFloat() / size
                val wave = 0.55f + 0.45f * sin(u * twoPi * 2f + p)
                val streak = rv * wave
                seed = nextXorShift(seed)
                val fine = ((seed and 0xFFFF) / 65535f) * fineJitter * dir

                // Positive contrast mix so Pure Black AMOLED never crushes hairlines to 0
                val mix = (sheenBand * sheenStrength + streak * streakStrength).coerceIn(0f, 0.48f)
                val r = (bgR + (cR - bgR) * mix + fine).toInt().coerceIn(0, 255)
                val g = (bgG + (cG - bgG) * mix + fine).toInt().coerceIn(0, 255)
                val b = (bgB + (cB - bgB) * mix + fine).toInt().coerceIn(0, 255)
                pixels[idx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    /**
     * 2. Acoustic Grille: staggered studio-monitor micro-perforations in a subtly lifted metal plate
     * so holes stay deep black while the surrounding grille mesh & rim highlights stay razor-crisp
     * even on Pure Black AMOLED.
     */
    private fun renderGrilleTile(
        pixels: IntArray,
        size: Int,
        bgR: Int, bgG: Int, bgB: Int,
        cR: Int, cG: Int, cB: Int,
        scale: Float,
        isDarkBg: Boolean,
        isPureBlack: Boolean,
    ) {
        val spacing = 16 // 16x16 staggered cells dividing 256 cleanly
        val half = spacing / 2f
        val holeRadius = 4.2f
        val rimRadius = 5.4f

        // On Pure Black AMOLED, lift the solid grille plate slightly so the black holes pop cleanly
        val plateMix = (if (isPureBlack) 0.14f else if (isDarkBg) 0.10f else 0.08f) * scale
        val rimMix = (if (isDarkBg) 0.34f else 0.26f) * scale
        val holePit = if (isPureBlack) 0f else (if (isDarkBg) -14f else -18f) * scale

        var idx = 0
        for (y in 0 until size) {
            val row = y / spacing
            val dy = (y % spacing) - half + 0.5f
            val xShift = if ((row and 1) == 1) spacing / 2 else 0
            for (x in 0 until size) {
                val sx = (x + xShift) % spacing
                val dx = sx - half + 0.5f
                val dist = sqrt(dx * dx + dy * dy)

                var mix = plateMix
                var lum = 0f
                if (dist < holeRadius) {
                    // Crisp dark speaker perforation hole
                    val t = smoothstep(1f - (dist / holeRadius))
                    mix = plateMix * (1f - t)
                    lum = holePit * t
                } else if (dist < rimRadius) {
                    // Anodized chamfer highlight strongest along lower rim
                    val edge = 1f - abs(dist - (holeRadius + 0.5f)) / (rimRadius - holeRadius)
                    val directional = ((dy / rimRadius) * 0.65f + 0.35f).coerceIn(0f, 1f)
                    mix = (plateMix + edge.coerceIn(0f, 1f) * directional * rimMix).coerceIn(0f, 0.55f)
                }

                val r = (bgR + (cR - bgR) * mix + lum).toInt().coerceIn(0, 255)
                val g = (bgG + (cG - bgG) * mix + lum).toInt().coerceIn(0, 255)
                val b = (bgB + (cB - bgB) * mix + lum).toInt().coerceIn(0, 255)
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

        val ribbonAlpha = (if (isDarkBg) 0.28f else 0.22f) * scale
        val glowAlpha = (if (isDarkBg) 0.11f else 0.09f) * scale

        var idx = 0
        for (y in 0 until size) {
            val v = y.toFloat() / size
            for (x in 0 until size) {
                val u = x.toFloat() / size
                val n1 = samplePeriodic(g1, 4, u, v)
                val n2 = samplePeriodic(g2, 8, u + n1 * 0.18f, v - n1 * 0.15f)
                val smooth = n1 * 0.68f + n2 * 0.32f

                val phase = (u * 1f + v * 1f) * twoPi + smooth * 4.4f
                val band = (1f - abs(sin(phase))).pow(3.2f)
                val secondary = (0.5f + 0.5f * cos((u - v) * twoPi + n1 * 3.0f)).pow(2.2f) * glowAlpha
                val alpha = (band * ribbonAlpha + secondary).coerceIn(0f, 0.52f)

                val r = (bgR + (cR - bgR) * alpha).toInt().coerceIn(0, 255)
                val g = (bgG + (cG - bgG) * alpha).toInt().coerceIn(0, 255)
                val b = (bgB + (cB - bgB) * alpha).toInt().coerceIn(0, 255)
                pixels[idx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    /**
     * 4. Acoustic Fabric: tactile diagonal twill speaker-cloth weave with crisp thread highlights
     * and deep inter-thread gaps that stay crisp on Pure Black AMOLED.
     */
    private fun renderFabricTile(
        pixels: IntArray,
        size: Int,
        bgR: Int, bgG: Int, bgB: Int,
        cR: Int, cG: Int, cB: Int,
        scale: Float,
        isDarkBg: Boolean,
        isPureBlack: Boolean,
    ) {
        val threadMix = (if (isPureBlack) 0.24f else if (isDarkBg) 0.20f else 0.17f) * scale
        val weftMix = (if (isDarkBg) 0.11f else 0.09f) * scale

        var idx = 0
        for (y in 0 until size) {
            for (x in 0 until size) {
                // Crisp 16px-period diagonal speaker cloth twill (period 16 divides 256 cleanly)
                val diagA = (x + y) and 15
                val diagB = (x - y) and 15
                // Smooth rounded yarn cross-section across each raised thread
                val warp = if (diagA < 8) {
                    val t = (diagA + 0.5f) / 8f
                    sin(t * PI).toFloat()
                } else 0f
                val weft = if (diagB < 6) {
                    val t = (diagB + 0.5f) / 6f
                    sin(t * PI).toFloat() * 0.6f
                } else 0f

                val mix = (warp * threadMix + weft * weftMix * (1f - warp * 0.45f)).coerceIn(0f, 0.46f)
                val r = (bgR + (cR - bgR) * mix).toInt().coerceIn(0, 255)
                val g = (bgG + (cG - bgG) * mix).toInt().coerceIn(0, 255)
                val b = (bgB + (cB - bgB) * mix).toInt().coerceIn(0, 255)
                pixels[idx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    /**
     * 5. Studio Dot Grid: Braun / Teenage Engineering precision dot grid with crisp anti-aliased
     * circular dots and subtle major-grid intersections clearly readable on every screen density.
     */
    private fun renderDotGridTile(
        pixels: IntArray,
        size: Int,
        bgR: Int, bgG: Int, bgB: Int,
        cR: Int, cG: Int, cB: Int,
        scale: Float,
        isDarkBg: Boolean,
    ) {
        val step = 32 // 8x8 clean grid per 256px tile -> crisp ~20dp physical spacing
        val half = step / 2
        val baseAlpha = (if (isDarkBg) 0.46f else 0.36f) * scale

        var idx = 0
        for (y in 0 until size) {
            val gy = y / step
            val dy = (y % step) - half + 0.5f
            for (x in 0 until size) {
                val gx = x / step
                val dx = (x % step) - half + 0.5f
                val dist = sqrt(dx * dx + dy * dy)

                val isMajor = ((gx and 1) == 0) && ((gy and 1) == 0)
                val innerR = if (isMajor) 2.2f else 1.5f
                val outerR = innerR + 1.2f

                var alpha = 0f
                if (dist < outerR) {
                    val cov = if (dist <= innerR) 1f else smoothstep(1f - (dist - innerR) / (outerR - innerR))
                    alpha = (cov * baseAlpha * if (isMajor) 1.35f else 0.80f).coerceIn(0f, 0.80f)
                }

                val r = (bgR + (cR - bgR) * alpha).toInt().coerceIn(0, 255)
                val g = (bgG + (cG - bgG) * alpha).toInt().coerceIn(0, 255)
                val b = (bgB + (cB - bgB) * alpha).toInt().coerceIn(0, 255)
                pixels[idx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    /**
     * 6. Velvet Matte: lush low-frequency ambient cloud glow with fine anti-banding OLED frost.
     */
    private fun renderVelvetTile(
        pixels: IntArray,
        size: Int,
        bgR: Int, bgG: Int, bgB: Int,
        cR: Int, cG: Int, cB: Int,
        scale: Float,
        isDarkBg: Boolean,
        isPureBlack: Boolean,
    ) {
        val gSoft = buildNoiseGrid(4, 5237)
        val gMid = buildNoiseGrid(8, 8191)
        val glowStrength = (if (isPureBlack) 0.24f else if (isDarkBg) 0.20f else 0.16f) * scale
        val frostStrength = (if (isDarkBg) 0.07f else 0.055f) * scale
        var seed = 0x6B4C91E3

        var idx = 0
        for (y in 0 until size) {
            val v = y.toFloat() / size
            for (x in 0 until size) {
                val u = x.toFloat() / size
                val cloud = samplePeriodic(gSoft, 4, u, v) * 0.72f + samplePeriodic(gMid, 8, u, v) * 0.28f

                seed = nextXorShift(seed)
                val a = (seed and 0xFFFF) / 65535f
                seed = nextXorShift(seed)
                val b = (seed and 0xFFFF) / 65535f
                val frost = (a + b) * 0.5f

                val mix = (cloud.pow(1.45f) * glowStrength + frost * frostStrength).coerceIn(0f, 0.45f)
                val r = (bgR + (cR - bgR) * mix).toInt().coerceIn(0, 255)
                val g = (bgG + (cG - bgG) * mix).toInt().coerceIn(0, 255)
                val bl = (bgB + (cB - bgB) * mix).toInt().coerceIn(0, 255)
                pixels[idx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
            }
        }
    }

    /**
     * 7. Marble Vein: periodic domain-warped architectural stone veins.
     */
    private fun renderMarbleTile(
        pixels: IntArray,
        size: Int,
        bgR: Int, bgG: Int, bgB: Int,
        cR: Int, cG: Int, cB: Int,
        scale: Float,
        isDarkBg: Boolean,
    ) {
        val baseVeinAlpha = (if (isDarkBg) 0.26f else 0.20f) * scale
        val baseShadowAlpha = (if (isDarkBg) 0.11f else 0.08f) * scale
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
                val alpha = ((contourA + contourB) * baseVeinAlpha + sheen).coerceIn(0f, 0.58f)

                val r = (bgR + (cR - bgR) * alpha).toInt().coerceIn(0, 255)
                val g = (bgG + (cG - bgG) * alpha).toInt().coerceIn(0, 255)
                val b = (bgB + (cB - bgB) * alpha).toInt().coerceIn(0, 255)
                pixels[idx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    /**
     * 8. Film Grain: analog 35mm silver-halide stipple tuned to stay crisp on both AMOLED & light themes.
     */
    private fun renderFilmGrainTile(
        pixels: IntArray,
        size: Int,
        bgR: Int, bgG: Int, bgB: Int,
        cR: Int, cG: Int, cB: Int,
        scale: Float,
        isDarkBg: Boolean,
        isPureBlack: Boolean,
    ) {
        var seed = 0x51A7F31D
        val strength = (if (isPureBlack) 0.24f else if (isDarkBg) 0.18f else 0.14f) * scale
        val lumaJitter = (if (isDarkBg) 14f else 12f) * scale

        for (i in pixels.indices) {
            seed = nextXorShift(seed)
            val a = (seed and 0xFFFF) / 65535f
            seed = nextXorShift(seed)
            val b = (seed and 0xFFFF) / 65535f
            val tri = (a + b) * 0.5f // [0, 1] peaked around 0.5

            val signed = (tri - 0.5f) * 2f // [-1, 1]
            val tintMix = if (isPureBlack) {
                (tri * tri * strength).coerceIn(0f, 0.45f)
            } else {
                (if (signed > 0f) signed * strength else 0f).coerceIn(0f, 0.42f)
            }
            val lumDelta = if (isPureBlack) tri * lumaJitter * 0.7f else signed * lumaJitter

            val r = (bgR + (cR - bgR) * tintMix + lumDelta).toInt().coerceIn(0, 255)
            val g = (bgG + (cG - bgG) * tintMix + lumDelta).toInt().coerceIn(0, 255)
            val bl = (bgB + (cB - bgB) * tintMix + lumDelta).toInt().coerceIn(0, 255)
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
        }
    }

    /**
     * 9. Rock Grain: matte granite/mineral speckle with multi-scale stone mottling and bright mineral flecks.
     */
    private fun renderRockGrainTile(
        pixels: IntArray,
        size: Int,
        bgR: Int, bgG: Int, bgB: Int,
        cR: Int, cG: Int, cB: Int,
        scale: Float,
        isDarkBg: Boolean,
        isPureBlack: Boolean,
    ) {
        val gCoarse = buildNoiseGrid(12, 2311)
        val gMed = buildNoiseGrid(32, 6133)
        var seed = 0x2F6E2B1

        val mottleAmt = (if (isPureBlack) 0.18f else if (isDarkBg) 0.14f else 0.11f) * scale
        val fleckAmt = (if (isDarkBg) 0.34f else 0.26f) * scale
        val pitDelta = if (isPureBlack) 0f else (if (isDarkBg) -10f else -14f) * scale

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
                var shade = if (isPureBlack) stone * 6f * scale else (stone - 0.5f) * 10f * scale

                if (rnd > 0.93f) {
                    mix += ((rnd - 0.93f) / 0.07f) * fleckAmt
                } else if (rnd < 0.08f) {
                    if (isPureBlack) {
                        mix *= 0.25f
                    } else {
                        shade += pitDelta * (1f - rnd / 0.08f)
                    }
                }

                mix = mix.coerceIn(0f, 0.55f)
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
        filterBitmap: Boolean,
    ) : Drawable() {
        private val paint = Paint(
            if (filterBitmap) Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG else Paint.ANTI_ALIAS_FLAG
        ).apply {
            shader = BitmapShader(bitmap, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT).apply {
                if (tileScale != 1f) {
                    setLocalMatrix(Matrix().apply { setScale(tileScale, tileScale) })
                }
            }
        }

        override fun draw(canvas: Canvas) {
            if (bounds.isEmpty) {
                canvas.drawPaint(paint)
            } else {
                canvas.drawRect(bounds, paint)
            }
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
