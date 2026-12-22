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
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import android.view.View
import androidx.annotation.ColorInt
import androidx.annotation.StringRes
import androidx.core.graphics.ColorUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
        ROCK("rock", R.string.bg_texture_rock),
        BAUHAUS_ARCS("bauhaus", R.string.bg_texture_bauhaus);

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

    private const val MAX_TILE_CACHE_BYTES = 1536 * 1024 // ~1.5 MB (up to 6x 256x256 ARGB_8888 tiles)

    private val tileCache = object : LruCache<String, Bitmap>(MAX_TILE_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    class BackgroundSpec internal constructor(
        val bgColor: Int,
        internal val style: Style,
        internal val intensity: Intensity,
        internal val seed: Int,
        internal val accentColor: Int,
        internal val secondaryColor: Int,
        internal val contrastColor: Int,
        internal val isDarkBg: Boolean,
        internal val isPureBlack: Boolean,
        internal val cacheKey: String,
        internal val tileScale: Float,
        internal val filterBitmap: Boolean,
    )

    fun currentStyle(prefs: Preferences.App): Style =
        Style.fromPref(prefs.get<String>(R.string.key_appearance_bg_texture))

    fun currentIntensity(prefs: Preferences.App): Intensity =
        Intensity.fromPref(prefs.get<String>(R.string.key_appearance_bg_texture_intensity))

    fun currentSeed(prefs: Preferences.App): Int =
        prefs.get<Int>(R.string.key_appearance_bg_texture_seed)

    fun rollRandomSeed(prefs: Preferences.App): Int {
        val next = kotlin.random.Random.nextInt(1, 999999)
        prefs.set(R.string.key_appearance_bg_texture_seed, next)
        return next
    }

    fun loadSavedSeeds(prefs: Preferences.App): List<Int> {
        val raw = prefs.get<String>(R.string.key_appearance_bg_texture_saved_seeds)
        if (raw.isBlank()) return emptyList()
        return raw.split(',')
            .mapNotNull { it.trim().toIntOrNull() }
            .distinct()
    }

    fun saveSeed(prefs: Preferences.App, seed: Int): Boolean {
        val current = loadSavedSeeds(prefs).toMutableList()
        if (seed in current) return false
        current.add(0, seed)
        prefs.set(R.string.key_appearance_bg_texture_saved_seeds, current.take(24).joinToString(","))
        return true
    }

    fun removeSavedSeed(prefs: Preferences.App, seed: Int) {
        val updated = loadSavedSeeds(prefs).filter { it != seed }
        prefs.set(R.string.key_appearance_bg_texture_saved_seeds, updated.joinToString(","))
    }

    fun createBackgroundDrawable(context: Context, prefs: Preferences.App): Drawable =
        createDrawableForStyle(
            context = context,
            style = currentStyle(prefs),
            intensity = currentIntensity(prefs),
            seed = currentSeed(prefs),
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
        seed = currentSeed(prefs),
        isPreview = true,
    )

    fun resolveBackgroundColor(context: Context): Int =
        context.resolveColorAttribute(android.R.attr.colorBackground)

    fun resolveBackgroundSpec(
        context: Context,
        prefs: Preferences.App,
    ): BackgroundSpec = resolveSpec(
        context = context,
        style = currentStyle(prefs),
        intensity = currentIntensity(prefs),
        seed = currentSeed(prefs),
        isPreview = false,
    )

    fun getCachedDrawable(spec: BackgroundSpec): Drawable? {
        if (spec.style == Style.NONE) {
            return ColorDrawable(spec.bgColor)
        }
        val tile = tileCache.get(spec.cacheKey) ?: return null
        return TiledTextureDrawable(tile, spec.tileScale, spec.filterBitmap)
    }

    suspend fun generateDrawableAsync(spec: BackgroundSpec): Drawable {
        getCachedDrawable(spec)?.let { return it }
        val tile = withContext(Dispatchers.Default) {
            tileCache.get(spec.cacheKey) ?: generateTile(
                style = spec.style,
                intensity = spec.intensity,
                seed = spec.seed,
                bgColor = spec.bgColor,
                accentColor = spec.accentColor,
                secondaryColor = spec.secondaryColor,
                contrastColor = spec.contrastColor,
                isDarkBg = spec.isDarkBg,
                isPureBlack = spec.isPureBlack,
            ).also {
                tileCache.put(spec.cacheKey, it)
            }
        }
        return TiledTextureDrawable(tile, spec.tileScale, spec.filterBitmap)
    }

    fun createDrawableForStyle(
        context: Context,
        style: Style,
        intensity: Intensity,
        seed: Int = 0,
        isPreview: Boolean = false,
    ): Drawable {
        val spec = resolveSpec(
            context = context,
            style = style,
            intensity = intensity,
            seed = seed,
            isPreview = isPreview,
        )
        if (spec.style == Style.NONE) {
            return ColorDrawable(spec.bgColor)
        }
        val tile = tileCache.get(spec.cacheKey) ?: generateTile(
            style = spec.style,
            intensity = spec.intensity,
            seed = spec.seed,
            bgColor = spec.bgColor,
            accentColor = spec.accentColor,
            secondaryColor = spec.secondaryColor,
            contrastColor = spec.contrastColor,
            isDarkBg = spec.isDarkBg,
            isPureBlack = spec.isPureBlack,
        ).also {
            tileCache.put(spec.cacheKey, it)
        }
        return TiledTextureDrawable(tile, spec.tileScale, spec.filterBitmap)
    }

    private fun resolveSpec(
        context: Context,
        style: Style,
        intensity: Intensity,
        seed: Int,
        isPreview: Boolean,
    ): BackgroundSpec {
        val bgColor = resolveBackgroundColor(context)
        if (style == Style.NONE) {
            return BackgroundSpec(
                bgColor = bgColor,
                style = style,
                intensity = intensity,
                seed = seed,
                accentColor = bgColor,
                secondaryColor = bgColor,
                contrastColor = bgColor,
                isDarkBg = false,
                isPureBlack = false,
                cacheKey = "",
                tileScale = 1.0f,
                filterBitmap = false,
            )
        }
        val primaryColor = context.resolveColorAttribute(com.google.android.material.R.attr.colorPrimary)
        val secondaryColor = context.resolveColorAttribute(com.google.android.material.R.attr.colorSecondary)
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

        val key = "${style.prefValue}|${intensity.prefValue}|$seed|$bgColor|$contrastColor|$secondaryColor"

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
            Style.BAUHAUS_ARCS -> 1.85f * densityFactor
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
                Style.BAUHAUS_ARCS -> 0.95f * densityFactor
                Style.NONE -> 1.0f
            }
        } else {
            fullScale
        }

        val filterBitmap = style != Style.FILM
        return BackgroundSpec(
            bgColor = bgColor,
            style = style,
            intensity = intensity,
            seed = seed,
            accentColor = primaryColor,
            secondaryColor = secondaryColor,
            contrastColor = contrastColor,
            isDarkBg = isDarkBg,
            isPureBlack = isPureBlack,
            cacheKey = key,
            tileScale = tileScale,
            filterBitmap = filterBitmap,
        )
    }

    fun applyToView(view: View?, prefs: Preferences.App) {
        view ?: return
        view.background = createBackgroundDrawable(view.context, prefs)
    }

    private fun generateTile(
        style: Style,
        intensity: Intensity,
        seed: Int,
        @ColorInt bgColor: Int,
        @ColorInt accentColor: Int,
        @ColorInt secondaryColor: Int,
        @ColorInt contrastColor: Int,
        isDarkBg: Boolean,
        isPureBlack: Boolean,
    ): Bitmap {
        val size = 256
        val mixSeed = if (seed == 0) 0 else nextXorShift(seed * 0x45D9F3B xor 0x27D4EB2D)
        if (style == Style.BAUHAUS_ARCS) {
            return renderBauhausArcsTile(
                size = size,
                bgColor = bgColor,
                accentColor = accentColor,
                secondaryColor = secondaryColor,
                contrastColor = contrastColor,
                scale = intensity.scale,
                isDarkBg = isDarkBg,
                isPureBlack = isPureBlack,
                seedMix = mixSeed,
            )
        }
        val pixels = IntArray(size * size)
        val bgR = Color.red(bgColor)
        val bgG = Color.green(bgColor)
        val bgB = Color.blue(bgColor)
        val cR = Color.red(contrastColor)
        val cG = Color.green(contrastColor)
        val cB = Color.blue(contrastColor)

        when (style) {
            Style.BRUSHED -> renderBrushedTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg, isPureBlack, mixSeed)
            Style.GRILLE -> renderGrilleTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg, isPureBlack, mixSeed)
            Style.SILK -> renderSilkTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg, mixSeed)
            Style.FABRIC -> renderFabricTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg, isPureBlack, mixSeed)
            Style.DOTGRID -> renderDotGridTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg, mixSeed)
            Style.VELVET -> renderVelvetTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg, isPureBlack, mixSeed)
            Style.MARBLE -> renderMarbleTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg, mixSeed)
            Style.FILM -> renderFilmGrainTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg, isPureBlack, mixSeed)
            Style.ROCK -> renderRockGrainTile(pixels, size, bgR, bgG, bgB, cR, cG, cB, intensity.scale, isDarkBg, isPureBlack, mixSeed)
            Style.BAUHAUS_ARCS, Style.NONE -> pixels.fill(bgColor)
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
        seedMix: Int,
    ) {
        val twoPi = (2.0 * PI).toFloat()
        val rowVal = FloatArray(size)
        val rowPhase = FloatArray(size)
        var seed = (0x1A2B3C4D xor seedMix).let { if (it == 0) 0x1A2B3C4D else it }
        val sheenOffset = 0.7f + ((seedMix and 0xFF) / 255f) * twoPi
        for (y in 0 until size) {
            seed = nextXorShift(seed)
            val r1 = (seed and 0xFFFF) / 65535f
            seed = nextXorShift(seed)
            val r2 = (seed and 0xFFFF) / 65535f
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
            val sheenBand = (0.5f + 0.5f * cos(v * twoPi - sheenOffset)).pow(2.0f)
            val rv = rowVal[y]
            val p = rowPhase[y]
            for (x in 0 until size) {
                val u = x.toFloat() / size
                val wave = 0.55f + 0.45f * sin(u * twoPi * 2f + p)
                val streak = rv * wave
                seed = nextXorShift(seed)
                val fine = ((seed and 0xFFFF) / 65535f) * fineJitter * dir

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
        seedMix: Int,
    ) {
        val spacing = if (seedMix != 0 && ((seedMix ushr 2) and 1) == 1) 16 else 16
        val half = spacing / 2f
        val holeRadius = if (seedMix == 0) 4.2f else 3.7f + ((seedMix and 0x7) / 7f) * 1.1f
        val rimRadius = holeRadius + 1.2f
        val lightAngle = if (seedMix == 0) (PI * 0.5).toFloat() else ((seedMix ushr 4) and 0xFF) / 255f * (2.0 * PI).toFloat()
        val lx = cos(lightAngle)
        val ly = sin(lightAngle)
        val stagger = if (seedMix == 0 || ((seedMix ushr 3) and 1) == 0) spacing / 2 else 0

        val plateMix = (if (isPureBlack) 0.14f else if (isDarkBg) 0.10f else 0.08f) * scale
        val rimMix = (if (isDarkBg) 0.34f else 0.26f) * scale
        val holePit = if (isPureBlack) 0f else (if (isDarkBg) -14f else -18f) * scale

        var idx = 0
        for (y in 0 until size) {
            val row = y / spacing
            val dy = (y % spacing) - half + 0.5f
            val xShift = if ((row and 1) == 1) stagger else 0
            for (x in 0 until size) {
                val sx = (x + xShift) % spacing
                val dx = sx - half + 0.5f
                val dist = sqrt(dx * dx + dy * dy)

                var mix = plateMix
                var lum = 0f
                if (dist < holeRadius) {
                    val t = smoothstep(1f - (dist / holeRadius))
                    mix = plateMix * (1f - t)
                    lum = holePit * t
                } else if (dist < rimRadius) {
                    val edge = 1f - abs(dist - (holeRadius + 0.5f)) / (rimRadius - holeRadius)
                    val dotLight = (dx * lx + dy * ly) / rimRadius
                    val directional = (dotLight * 0.65f + 0.35f).coerceIn(0f, 1f)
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
        seedMix: Int,
    ) {
        val twoPi = (2.0 * PI).toFloat()
        val g1 = buildNoiseGrid(4, 3571 xor seedMix)
        val g2 = buildNoiseGrid(8, 7919 xor (seedMix * 31))
        val flipDir = if ((seedMix and 1) == 1) -1f else 1f
        val phaseShift = ((seedMix ushr 8) and 0xFF) / 255f * twoPi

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

                val phase = (u * 1f + v * flipDir) * twoPi + phaseShift + smooth * 4.4f
                val band = (1f - abs(sin(phase))).pow(3.2f)
                val secondary = (0.5f + 0.5f * cos((u - v * flipDir) * twoPi + n1 * 3.0f)).pow(2.2f) * glowAlpha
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
        seedMix: Int,
    ) {
        val threadMix = (if (isPureBlack) 0.24f else if (isDarkBg) 0.20f else 0.17f) * scale
        val weftMix = (if (isDarkBg) 0.11f else 0.09f) * scale
        val mode = if (seedMix == 0) 0 else (seedMix and 3) // 0: +45 twill, 1: -45 twill, 2: cross-basket, 3: herringbone
        val phase = (seedMix ushr 4) and 15

        var idx = 0
        for (y in 0 until size) {
            for (x in 0 until size) {
                val tx = when (mode) {
                    1 -> (x - y + phase) and 15
                    3 -> (if (((x ushr 4) and 1) == 0) (x + y + phase) else (x - y + phase)) and 15
                    else -> (x + y + phase) and 15
                }
                val ty = when (mode) {
                    2 -> (x - y + phase) and 15
                    else -> (x - y) and 15
                }
                val warp = if (tx < 8) sin(((tx + 0.5f) / 8f) * PI).toFloat() else 0f
                val weftWidth = if (mode == 2) 8 else 6
                val weft = if (ty < weftWidth) sin(((ty + 0.5f) / weftWidth) * PI).toFloat() * (if (mode == 2) 0.85f else 0.6f) else 0f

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
        seedMix: Int,
    ) {
        val step = 32 // 8x8 clean grid per 256px tile
        val half = step / 2
        val baseAlpha = (if (isDarkBg) 0.46f else 0.36f) * scale
        val patternMode = if (seedMix == 0) 0 else (seedMix and 3)
        val accentMask = (seedMix ushr 4)

        var idx = 0
        for (y in 0 until size) {
            val gy = y / step
            val dy = (y % step) - half + 0.5f
            for (x in 0 until size) {
                val gx = x / step
                val dx = (x % step) - half + 0.5f
                val dist = sqrt(dx * dx + dy * dy)

                val isMajor = when (patternMode) {
                    1 -> ((gx + gy) and 1) == 0
                    2 -> (gx and 3) == 0 && (gy and 3) == 0
                    3 -> (((gx * 7 + gy * 13 + accentMask) xor (gx * 3)) and 3) == 0
                    else -> ((gx and 1) == 0) && ((gy and 1) == 0)
                }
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
        seedMix: Int,
    ) {
        val gSoft = buildNoiseGrid(4, 5237 xor seedMix)
        val gMid = buildNoiseGrid(8, 8191 xor (seedMix * 17))
        val glowStrength = (if (isPureBlack) 0.24f else if (isDarkBg) 0.20f else 0.16f) * scale
        val frostStrength = (if (isDarkBg) 0.07f else 0.055f) * scale
        var seed = (0x6B4C91E3 xor seedMix).let { if (it == 0) 0x6B4C91E3 else it }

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
        seedMix: Int,
    ) {
        val baseVeinAlpha = (if (isDarkBg) 0.26f else 0.20f) * scale
        val baseShadowAlpha = (if (isDarkBg) 0.11f else 0.08f) * scale
        val twoPi = (2.0 * PI).toFloat()

        val g1 = buildNoiseGrid(8, 1013 xor seedMix)
        val g2 = buildNoiseGrid(16, 4099 xor (seedMix * 13))
        val g3 = buildNoiseGrid(32, 9973 xor (seedMix * 29))
        val phaseShift = ((seedMix ushr 6) and 0xFF) / 255f * twoPi

        var idx = 0
        for (y in 0 until size) {
            val v = y.toFloat() / size
            for (x in 0 until size) {
                val u = x.toFloat() / size

                val n1 = samplePeriodic(g1, 8, u, v)
                val n2 = samplePeriodic(g2, 16, u + n1 * 0.14f, v - n1 * 0.11f)
                val n3 = samplePeriodic(g3, 32, u - n2 * 0.07f, v + n2 * 0.07f)
                val fbm = n1 * 0.56f + n2 * 0.30f + n3 * 0.14f

                val phase = (u * 2f + v * 1f) * twoPi + phaseShift + fbm * 8.2f
                val contourA = (1f - abs(sin(phase))).pow(6.5f)
                val phaseB = (u * 1f - v * 2f) * twoPi - phaseShift + (n2 * 5.4f + n3 * 2.1f)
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
        seedMix: Int,
    ) {
        var seed = (0x51A7F31D xor seedMix).let { if (it == 0) 0x51A7F31D else it }
        val strength = (if (isPureBlack) 0.24f else if (isDarkBg) 0.18f else 0.14f) * scale
        val lumaJitter = (if (isDarkBg) 14f else 12f) * scale

        for (i in pixels.indices) {
            seed = nextXorShift(seed)
            val a = (seed and 0xFFFF) / 65535f
            seed = nextXorShift(seed)
            val b = (seed and 0xFFFF) / 65535f
            val tri = (a + b) * 0.5f

            val signed = (tri - 0.5f) * 2f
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
        seedMix: Int,
    ) {
        val gCoarse = buildNoiseGrid(12, 2311 xor seedMix)
        val gMed = buildNoiseGrid(32, 6133 xor (seedMix * 19))
        var seed = (0x2F6E2B1 xor seedMix).let { if (it == 0) 0x2F6E2B1 else it }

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

    /**
     * 10. Bauhaus Arcs: seamless recursive quadtree-subdivided square grid (mixed 2x2 / 4x4 cells)
     * where each cell draws 2-3 concentric quarter-circle arcs anchored to one corner with crisp
     * thin architectural hairlines tinted from the active theme's primary, secondary, and canvas.
     */
    private fun renderBauhausArcsTile(
        size: Int,
        @ColorInt bgColor: Int,
        @ColorInt accentColor: Int,
        @ColorInt secondaryColor: Int,
        @ColorInt contrastColor: Int,
        scale: Float,
        isDarkBg: Boolean,
        isPureBlack: Boolean,
        seedMix: Int,
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(bgColor)

        val blendedMid = ColorUtils.blendARGB(accentColor, secondaryColor, 0.5f)
        val primaryFillAmt = ((if (isPureBlack) 0.11f else if (isDarkBg) 0.09f else 0.075f) * scale)
            .coerceIn(0f, 0.24f)
        val secondaryFillAmt = ((if (isPureBlack) 0.09f else if (isDarkBg) 0.075f else 0.06f) * scale)
            .coerceIn(0f, 0.20f)
        val midFillAmt = ((if (isPureBlack) 0.065f else if (isDarkBg) 0.055f else 0.045f) * scale)
            .coerceIn(0f, 0.16f)
        val arcStrokeAmt = ((if (isPureBlack) 0.28f else if (isDarkBg) 0.23f else 0.19f) * scale)
            .coerceIn(0f, 0.48f)
        val gridStrokeAmt = ((if (isPureBlack) 0.20f else if (isDarkBg) 0.16f else 0.13f) * scale)
            .coerceIn(0f, 0.34f)

        val fillPalette = intArrayOf(
            bgColor,
            ColorUtils.blendARGB(bgColor, accentColor, primaryFillAmt),
            ColorUtils.blendARGB(bgColor, secondaryColor, secondaryFillAmt),
            ColorUtils.blendARGB(bgColor, blendedMid, midFillAmt),
        )
        val arcLineColor = ColorUtils.blendARGB(bgColor, contrastColor, arcStrokeAmt)
        val gridLineColor = ColorUtils.blendARGB(bgColor, contrastColor, gridStrokeAmt)

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        val arcStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.0f
            color = arcLineColor
        }
        val gridStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.0f
            color = gridLineColor
        }

        var rng = (0x3D6A91F5 xor seedMix).let { if (it == 0) 0x3D6A91F5 else it }
        fun nextRand(): Int {
            rng = nextXorShift(rng)
            return rng
        }

        val cellRect = RectF()
        fun drawCell(x: Float, y: Float, cellSize: Float, depth: Int) {
            val corner = (nextRand() ushr 4) and 3
            val cx = if (corner == 1 || corner == 2) x + cellSize else x
            val cy = if (corner == 2 || corner == 3) y + cellSize else y

            // Large 128px cells draw 3 concentric rings; smaller 64px cells draw 2 or 3.
            val ringCount = if (depth <= 1) 3 else 2 + ((nextRand() ushr 7) and 1)

            // Pick distinct tonal fills across the rings while keeping breathing room with bgColor.
            val startTone = ((nextRand() ushr 10) and 3)
            val stepTone = 1 + ((nextRand() ushr 12) and 1)

            canvas.save()
            cellRect.set(x, y, x + cellSize, y + cellSize)
            canvas.clipRect(cellRect)

            for (i in 0 until ringCount) {
                val frac = (ringCount - i).toFloat() / ringCount.toFloat()
                val radius = cellSize * frac
                fillPaint.color = fillPalette[(startTone + i * stepTone) and 3]
                canvas.drawCircle(cx, cy, radius, fillPaint)
                canvas.drawCircle(cx, cy, radius, arcStrokePaint)
            }
            canvas.restore()

            // Draw only top & left cell borders offset by +0.5px so repeated tiles never double seams.
            canvas.drawLine(x, y + 0.5f, x + cellSize, y + 0.5f, gridStrokePaint)
            canvas.drawLine(x + 0.5f, y, x + 0.5f, y + cellSize, gridStrokePaint)
        }

        // Subdivide the 256x256 tile into 2x2 quadrants (128px), then guarantee 1..3 quadrants
        // subdivide once more into 2x2 sub-cells (64px) for balanced Bauhaus mixed-scale rhythm.
        val half = size / 2f
        val quarter = size / 4f
        val splitFlags = BooleanArray(4)
        var splitCount = 0
        for (q in 0 until 4) {
            val split = (nextRand() and 1) == 1
            splitFlags[q] = split
            if (split) splitCount++
        }
        if (splitCount == 0) {
            splitFlags[(nextRand() ushr 2) and 3] = true
        } else if (splitCount == 4) {
            splitFlags[(nextRand() ushr 2) and 3] = false
        }

        for (q in 0 until 4) {
            val qx = (q and 1) * half
            val qy = (q ushr 1) * half
            if (splitFlags[q]) {
                for (sub in 0 until 4) {
                    val sx = qx + (sub and 1) * quarter
                    val sy = qy + (sub ushr 1) * quarter
                    drawCell(sx, sy, quarter, depth = 2)
                }
            } else {
                drawCell(qx, qy, half, depth = 1)
            }
        }

        return bitmap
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
