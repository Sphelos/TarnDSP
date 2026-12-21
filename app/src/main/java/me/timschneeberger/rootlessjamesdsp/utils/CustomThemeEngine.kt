package me.timschneeberger.rootlessjamesdsp.utils

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import com.google.android.material.color.ColorResourcesOverride
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * Derives a complete, accessible matte Material 3 palette from 3 user-chosen seed colors
 * (accent, secondary, canvas) and applies it at runtime via Material's ColorResourcesOverride
 * (Android 11+ ResourcesLoader). Also stores named user-saved custom palette presets.
 */
object CustomThemeEngine {
    const val DEFAULT_ACCENT = "#D9945E"
    const val DEFAULT_SECONDARY = "#7BA8A0"
    const val DEFAULT_CANVAS = "#16191C"

    /** ColorResourcesOverride uses Android 11+ (API 30) ResourcesLoader. */
    val isSupported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    data class CustomPalette(
        val name: String,
        val accentHex: String,
        val secondaryHex: String,
        val canvasHex: String,
    )

    val CURATED_PRESETS: List<CustomPalette> = listOf(
        CustomPalette("Studio Amber", "#D9945E", "#88A89A", "#101214"),
        CustomPalette("Warm Paper", "#B86B35", "#5B7A6F", "#F4EFE6"),
        CustomPalette("High-Contrast Slate", "#60A5FA", "#94A3B8", "#0D1117"),
        CustomPalette("Calm Sage", "#7FA88E", "#A89B7F", "#141917"),
    )

    fun curatedPreset(id: String): CustomPalette? {
        val index = when (id.trim().lowercase(java.util.Locale.ROOT)) {
            "studio_amber" -> 0
            "warm_paper" -> 1
            "high_contrast_slate" -> 2
            "calm_sage" -> 3
            else -> return null
        }
        return CURATED_PRESETS[index]
    }

    fun parseHexSafe(hex: String?, @ColorInt fallback: Int): Int {
        if (hex.isNullOrBlank()) return fallback
        val clean = hex.trim().let { if (it.startsWith("#")) it else "#$it" }
        return try {
            Color.parseColor(clean) or (0xFF shl 24)
        } catch (_: Exception) {
            fallback
        }
    }

    fun formatHex(@ColorInt color: Int): String =
        String.format("#%06X", color and 0xFFFFFF)

    fun currentPalette(prefs: Preferences.App): CustomPalette {
        val accent = prefs.get<String>(R.string.key_custom_theme_accent).ifBlank { DEFAULT_ACCENT }
        val secondary = prefs.get<String>(R.string.key_custom_theme_secondary).ifBlank { DEFAULT_SECONDARY }
        val canvas = prefs.get<String>(R.string.key_custom_theme_canvas).ifBlank { DEFAULT_CANVAS }
        return CustomPalette("Active", accent, secondary, canvas)
    }

    fun saveActivePalette(prefs: Preferences.App, accentHex: String, secondaryHex: String, canvasHex: String) {
        prefs.set(R.string.key_custom_theme_accent, accentHex)
        prefs.set(R.string.key_custom_theme_secondary, secondaryHex)
        prefs.set(R.string.key_custom_theme_canvas, canvasHex)
    }

    fun loadSavedPresets(prefs: Preferences.App): MutableList<CustomPalette> {
        val raw = prefs.get<String>(R.string.key_custom_theme_saved_presets)
        val out = mutableListOf<CustomPalette>()
        if (raw.isBlank()) return out
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("n")
                if (name.isBlank()) continue
                out += CustomPalette(
                    name = name,
                    accentHex = obj.optString("a", DEFAULT_ACCENT),
                    secondaryHex = obj.optString("s", DEFAULT_SECONDARY),
                    canvasHex = obj.optString("c", DEFAULT_CANVAS),
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun saveNamedPreset(prefs: Preferences.App, preset: CustomPalette) {
        val list = loadSavedPresets(prefs)
        list.removeAll { it.name.equals(preset.name, ignoreCase = true) }
        list.add(0, preset)
        persistPresets(prefs, list)
    }

    fun deleteNamedPreset(prefs: Preferences.App, name: String) {
        val list = loadSavedPresets(prefs)
        list.removeAll { it.name.equals(name, ignoreCase = true) }
        persistPresets(prefs, list)
    }

    private fun persistPresets(prefs: Preferences.App, list: List<CustomPalette>) {
        val arr = JSONArray()
        list.take(12).forEach { p ->
            arr.put(
                JSONObject()
                    .put("n", p.name)
                    .put("a", p.accentHex)
                    .put("s", p.secondaryHex)
                    .put("c", p.canvasHex)
            )
        }
        prefs.set(R.string.key_custom_theme_saved_presets, arr.toString())
    }

    fun isDarkMode(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    fun buildColorMap(context: Context, prefs: Preferences.App, isAmoled: Boolean): Map<Int, Int> {
        val dark = isDarkMode(context)
        val p = currentPalette(prefs)
        return buildColorMapFromSeeds(
            accentSeed = parseHexSafe(p.accentHex, Color.parseColor(DEFAULT_ACCENT)),
            secondarySeed = parseHexSafe(p.secondaryHex, Color.parseColor(DEFAULT_SECONDARY)),
            canvasSeed = parseHexSafe(p.canvasHex, Color.parseColor(DEFAULT_CANVAS)),
            isDark = dark,
            isAmoled = isAmoled,
        )
    }

    fun buildColorMapFromSeeds(
        @ColorInt accentSeed: Int,
        @ColorInt secondarySeed: Int,
        @ColorInt canvasSeed: Int,
        isDark: Boolean,
        isAmoled: Boolean,
    ): Map<Int, Int> {
        val canvasHsl = FloatArray(3)
        ColorUtils.colorToHSL(canvasSeed, canvasHsl)
        // Gently clamp saturation so the canvas always stays matte and readable
        val matteSat = canvasHsl[1].coerceAtMost(0.32f)

        val bg: Int
        val surface: Int
        val surfaceVariant: Int
        val surfaceHigh: Int
        val onSurface: Int
        val onSurfaceVariant: Int
        val outline: Int
        val outlineVariant: Int
        val primary: Int
        val secondary: Int
        val primaryContainer: Int
        val secondaryContainer: Int

        if (isDark) {
            val baseL = if (isAmoled) 0f else canvasHsl[2].coerceIn(0.05f, 0.14f)
            bg = if (isAmoled) Color.BLACK else hsl(canvasHsl[0], matteSat, baseL)
            surface = if (isAmoled) hsl(canvasHsl[0], matteSat * 0.6f, 0.055f) else hsl(canvasHsl[0], matteSat, (baseL + 0.045f).coerceAtMost(0.20f))
            surfaceVariant = hsl(canvasHsl[0], matteSat, (baseL + 0.085f).coerceAtMost(0.25f))
            surfaceHigh = hsl(canvasHsl[0], matteSat, (baseL + 0.075f).coerceAtMost(0.24f))
            onSurface = ColorUtils.blendARGB(0xFFEEECE7.toInt(), accentSeed, 0.04f)
            onSurfaceVariant = ColorUtils.blendARGB(0xFFA7B0B5.toInt(), canvasSeed, 0.15f)
            outline = hsl(canvasHsl[0], matteSat * 0.8f, 0.40f)
            outlineVariant = hsl(canvasHsl[0], matteSat * 0.85f, (baseL + 0.12f).coerceAtMost(0.28f))

            primary = ensureMinLuminance(accentSeed, 0.56f, 0.82f)
            secondary = ensureMinLuminance(secondarySeed, 0.52f, 0.80f)
            primaryContainer = ColorUtils.blendARGB(surface, primary, 0.24f)
            secondaryContainer = ColorUtils.blendARGB(surface, secondary, 0.22f)
        } else {
            val baseL = (1f - canvasHsl[2]).coerceIn(0.90f, 0.96f)
            bg = hsl(canvasHsl[0], matteSat * 0.55f, baseL)
            surface = hsl(canvasHsl[0], matteSat * 0.55f, (baseL - 0.035f).coerceAtLeast(0.86f))
            surfaceVariant = hsl(canvasHsl[0], matteSat * 0.60f, (baseL - 0.075f).coerceAtLeast(0.81f))
            surfaceHigh = hsl(canvasHsl[0], matteSat * 0.55f, (baseL - 0.055f).coerceAtLeast(0.83f))
            onSurface = hsl(canvasHsl[0], matteSat * 0.7f, 0.13f)
            onSurfaceVariant = hsl(canvasHsl[0], matteSat * 0.6f, 0.34f)
            outline = hsl(canvasHsl[0], matteSat * 0.5f, 0.52f)
            outlineVariant = hsl(canvasHsl[0], matteSat * 0.55f, 0.76f)

            primary = ensureMaxLuminance(accentSeed, 0.22f, 0.42f)
            secondary = ensureMaxLuminance(secondarySeed, 0.26f, 0.46f)
            primaryContainer = ColorUtils.blendARGB(bg, primary, 0.20f)
            secondaryContainer = ColorUtils.blendARGB(bg, secondary, 0.20f)
        }

        val tertiary = ColorUtils.blendARGB(primary, secondary, 0.5f)
        val tertiaryContainer = ColorUtils.blendARGB(surface, tertiary, 0.20f)

        val onPrimary = contrastingInk(primary)
        val onSecondary = contrastingInk(secondary)
        val onTertiary = contrastingInk(tertiary)
        val onPrimaryContainer = contrastingInk(primaryContainer)
        val onSecondaryContainer = contrastingInk(secondaryContainer)
        val onTertiaryContainer = contrastingInk(tertiaryContainer)

        val invSurface = if (isDark) 0xFFEEECE7.toInt() else 0xFF191D20.toInt()
        val invOnSurface = if (isDark) 0xFF191D20.toInt() else 0xFFEEECE7.toInt()

        return mapOf(
            R.color.custom_primary to primary,
            R.color.custom_onPrimary to onPrimary,
            R.color.custom_primaryContainer to primaryContainer,
            R.color.custom_onPrimaryContainer to onPrimaryContainer,
            R.color.custom_secondary to secondary,
            R.color.custom_onSecondary to onSecondary,
            R.color.custom_secondaryContainer to secondaryContainer,
            R.color.custom_onSecondaryContainer to onSecondaryContainer,
            R.color.custom_tertiary to tertiary,
            R.color.custom_onTertiary to onTertiary,
            R.color.custom_tertiaryContainer to tertiaryContainer,
            R.color.custom_onTertiaryContainer to onTertiaryContainer,
            R.color.custom_background to bg,
            R.color.custom_onBackground to onSurface,
            R.color.custom_surface to surface,
            R.color.custom_onSurface to onSurface,
            R.color.custom_surfaceVariant to surfaceVariant,
            R.color.custom_onSurfaceVariant to onSurfaceVariant,
            R.color.custom_surfaceContainerHigh to surfaceHigh,
            R.color.custom_outline to outline,
            R.color.custom_outlineVariant to outlineVariant,
            R.color.custom_inverseOnSurface to invOnSurface,
            R.color.custom_inverseSurface to invSurface,
            R.color.custom_primaryInverse to if (isDark) ensureMaxLuminance(accentSeed, 0.24f, 0.40f) else ensureMinLuminance(accentSeed, 0.62f, 0.80f),
            R.color.custom_elevationOverlay to primary,
        )
    }

    @SuppressLint("RestrictedApi")
    fun applyToActivity(context: Context, prefs: Preferences.App, isAmoled: Boolean) {
        if (!isSupported) return
        val override = ColorResourcesOverride.getInstance() ?: return
        override.applyIfPossible(context, buildColorMap(context, prefs, isAmoled))
    }

    @SuppressLint("RestrictedApi")
    fun wrapPreviewContext(context: Context, prefs: Preferences.App, isAmoled: Boolean): Context {
        if (!isSupported) return context
        val override = ColorResourcesOverride.getInstance() ?: return context
        return override.wrapContextIfPossible(context, buildColorMap(context, prefs, isAmoled))
    }

    private fun hsl(h: Float, s: Float, l: Float): Int =
        ColorUtils.HSLToColor(floatArrayOf(h, s.coerceIn(0f, 1f), l.coerceIn(0f, 1f)))

    private fun ensureMinLuminance(@ColorInt color: Int, minL: Float, maxL: Float): Int {
        val arr = FloatArray(3)
        ColorUtils.colorToHSL(color, arr)
        arr[1] = arr[1].coerceAtMost(0.72f)
        arr[2] = arr[2].coerceIn(minL, maxL)
        return ColorUtils.HSLToColor(arr)
    }

    private fun ensureMaxLuminance(@ColorInt color: Int, minL: Float, maxL: Float): Int {
        val arr = FloatArray(3)
        ColorUtils.colorToHSL(color, arr)
        arr[1] = arr[1].coerceAtMost(0.68f)
        arr[2] = arr[2].coerceIn(minL, maxL)
        return ColorUtils.HSLToColor(arr)
    }

    private fun contrastingInk(@ColorInt bg: Int): Int {
        val lum = ColorUtils.calculateLuminance(bg)
        return if (lum > 0.36) 0xFF141819.toInt() else 0xFFF5F3EE.toInt()
    }
}
