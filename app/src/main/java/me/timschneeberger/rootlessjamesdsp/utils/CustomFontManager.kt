package me.timschneeberger.rootlessjamesdsp.utils

import android.app.Dialog
import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.annotation.StringRes
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Safely validates, stores, caches, and applies a user-imported `.ttf` / `.otf` / `.ttc` font.
 *
 * Security & stability guardrails:
 * 1. Magic-byte validation (rejects renamed images, archives, or junk).
 * 2. Hard 10 MB streaming size cap (cannot OOM).
 * 3. Atomic copy into private app storage (`filesDir/fonts/custom_font.ttf`).
 * 4. Core Latin/digit glyph sanity check via `Paint.hasGlyph(...)` before activation.
 * 5. In-memory cache + crash-proof startup fallback to System font on any error.
 */
object CustomFontManager {
    const val MAX_FONT_BYTES: Long = 10L * 1024L * 1024L
    const val FONTS_DIR_NAME = "fonts"
    const val CUSTOM_FONT_FILE_NAME = "custom_font.ttf"
    private const val STAGING_FONT_FILE_NAME = "custom_font_staging.ttf"
    private const val HEADER_SIZE = 4
    private const val COPY_BUFFER_SIZE = 8 * 1024
    private const val MAX_DISPLAY_NAME_LEN = 48

    // Reference ratios measured from standard Roboto sans-serif FontMetrics (top/textSize, bottom/textSize).
    const val DEFAULT_TOP_RATIO = 1.06f
    const val DEFAULT_BOTTOM_RATIO = 0.28f
    private const val MAX_EXTRA_PADDING_RATIO = 0.50f
    private const val METRIC_PROBE_SIZE_PX = 100f

    val REQUIRED_CORE_GLYPHS = listOf("A", "a", "e", "T", "0", "5", "9")

    private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    private const val APP_NS = "http://schemas.android.com/apk/res-auto"

    enum class FontHeaderFormat {
        TTF,
        OTF,
        TTC,
    }

    enum class FailureReason {
        TOO_SHORT,
        INVALID_HEADER,
        TOO_LARGE,
        MISSING_GLYPHS,
        IO_ERROR,
        LOAD_FAILED,
    }

    sealed class CopyResult {
        data class Success(val format: FontHeaderFormat, val bytesWritten: Long) : CopyResult()
        data class Failure(val reason: FailureReason) : CopyResult()
    }

    sealed class ImportResult {
        data class Success(val displayName: String, val format: FontHeaderFormat) : ImportResult()
        data class Error(@StringRes val messageRes: Int, val reason: FailureReason) : ImportResult()
    }

    data class FontMetricRatios(
        val topRatio: Float,
        val bottomRatio: Float,
    )

    data class FontMetricAdjustment(
        val extraTopPx: Int,
        val extraBottomPx: Int,
    ) {
        val hasAdjustment: Boolean get() = extraTopPx > 0 || extraBottomPx > 0
    }

    private val lock = Any()
    @Volatile
    private var cachedBase: Typeface? = null
    @Volatile
    private var cachedModifiedMs: Long = -1L
    @Volatile
    private var cachedFileLength: Long = -1L
    @Volatile
    private var cachedMetricRatios: FontMetricRatios = FontMetricRatios(DEFAULT_TOP_RATIO, DEFAULT_BOTTOM_RATIO)
    private var cachedVariants: Array<Typeface?> = arrayOfNulls(4)

    /**
     * Converts raw [Paint.FontMetrics] measurements taken at [probeSizePx] into
     * normalized positive ascender (`top`) and descender (`bottom`) ratios.
     */
    fun computeMetricRatios(
        top: Float,
        ascent: Float,
        descent: Float,
        bottom: Float,
        probeSizePx: Float,
    ): FontMetricRatios {
        if (probeSizePx <= 0f || !top.isFinite() || !ascent.isFinite() || !descent.isFinite() || !bottom.isFinite()) {
            return FontMetricRatios(DEFAULT_TOP_RATIO, DEFAULT_BOTTOM_RATIO)
        }
        val safeTop = max(-top, -ascent).coerceAtLeast(0f)
        val safeBottom = max(bottom, descent).coerceAtLeast(0f)
        return FontMetricRatios(
            topRatio = safeTop / probeSizePx,
            bottomRatio = safeBottom / probeSizePx,
        )
    }

    /**
     * Computes safe extra top/bottom pixel breathing room for a [TextView] at [textSizePx]
     * when a custom font has taller ascenders or deeper descenders than standard sans-serif.
     */
    fun computeMetricAdjustment(
        ratios: FontMetricRatios,
        textSizePx: Float,
        referenceTopRatio: Float = DEFAULT_TOP_RATIO,
        referenceBottomRatio: Float = DEFAULT_BOTTOM_RATIO,
    ): FontMetricAdjustment {
        if (textSizePx <= 0f || !textSizePx.isFinite()) {
            return FontMetricAdjustment(0, 0)
        }
        val maxExtra = (textSizePx * MAX_EXTRA_PADDING_RATIO).roundToInt().coerceAtLeast(0)
        val topOverflow = (ratios.topRatio - referenceTopRatio).coerceAtLeast(0f) * textSizePx
        val bottomOverflow = (ratios.bottomRatio - referenceBottomRatio).coerceAtLeast(0f) * textSizePx
        val extraTop = if (topOverflow > 1e-4f) ceil(topOverflow - 1e-4f).toInt().coerceIn(0, maxExtra) else 0
        val extraBottom = if (bottomOverflow > 1e-4f) ceil(bottomOverflow - 1e-4f).toInt().coerceIn(0, maxExtra) else 0
        return FontMetricAdjustment(extraTop, extraBottom)
    }

    private fun measureMetricRatios(typeface: Typeface): FontMetricRatios {
        return try {
            val paint = Paint().apply {
                this.typeface = typeface
                textSize = METRIC_PROBE_SIZE_PX
            }
            val fm = paint.fontMetrics
            computeMetricRatios(fm.top, fm.ascent, fm.descent, fm.bottom, METRIC_PROBE_SIZE_PX)
        } catch (_: Throwable) {
            FontMetricRatios(DEFAULT_TOP_RATIO, DEFAULT_BOTTOM_RATIO)
        }
    }

    /**
     * Pure header check for TrueType / OpenType / TrueType Collection magic bytes.
     */
    fun detectFontFormat(header: ByteArray): FontHeaderFormat? {
        if (header.size < HEADER_SIZE) return null
        val b0 = header[0].toInt() and 0xFF
        val b1 = header[1].toInt() and 0xFF
        val b2 = header[2].toInt() and 0xFF
        val b3 = header[3].toInt() and 0xFF

        return when {
            // 0x00010000: TrueType
            b0 == 0x00 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00 -> FontHeaderFormat.TTF
            // 'OTTO': OpenType CFF
            b0 == 'O'.code && b1 == 'T'.code && b2 == 'T'.code && b3 == 'O'.code -> FontHeaderFormat.OTF
            // 'true': Apple/TrueType SFNT
            b0 == 't'.code && b1 == 'r'.code && b2 == 'u'.code && b3 == 'e'.code -> FontHeaderFormat.TTF
            // 'ttcf': TrueType Collection
            b0 == 't'.code && b1 == 't'.code && b2 == 'c'.code && b3 == 'f'.code -> FontHeaderFormat.TTC
            else -> null
        }
    }

    /**
     * Streams [input] into [destFile] atomically while enforcing magic bytes and [maxBytes].
     */
    fun copyValidatedFontStream(
        input: InputStream,
        destFile: File,
        maxBytes: Long = MAX_FONT_BYTES,
    ): CopyResult {
        if (maxBytes < HEADER_SIZE) {
            return CopyResult.Failure(FailureReason.TOO_LARGE)
        }

        val header = ByteArray(HEADER_SIZE)
        var headerRead = 0
        try {
            while (headerRead < HEADER_SIZE) {
                val n = input.read(header, headerRead, HEADER_SIZE - headerRead)
                if (n <= 0) break
                headerRead += n
            }
        } catch (_: Throwable) {
            return CopyResult.Failure(FailureReason.IO_ERROR)
        }

        if (headerRead < HEADER_SIZE) {
            return CopyResult.Failure(FailureReason.TOO_SHORT)
        }

        val format = detectFontFormat(header)
            ?: return CopyResult.Failure(FailureReason.INVALID_HEADER)

        val parent = destFile.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return CopyResult.Failure(FailureReason.IO_ERROR)
        }
        val tmpFile = File(parent ?: destFile.absoluteFile.parentFile, "${destFile.name}.tmp")
        var totalBytes = headerRead.toLong()
        var committed = false

        try {
            FileOutputStream(tmpFile).use { out ->
                out.write(header, 0, headerRead)
                val buf = ByteArray(COPY_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    totalBytes += read
                    if (totalBytes > maxBytes) {
                        return CopyResult.Failure(FailureReason.TOO_LARGE)
                    }
                    out.write(buf, 0, read)
                }
                out.flush()
            }

            if (!moveFileAtomically(tmpFile, destFile)) {
                return CopyResult.Failure(FailureReason.IO_ERROR)
            }
            committed = true
            return CopyResult.Success(format, totalBytes)
        } catch (_: Throwable) {
            return CopyResult.Failure(FailureReason.IO_ERROR)
        } finally {
            if (!committed && tmpFile.exists()) {
                tmpFile.delete()
            }
        }
    }

    /**
     * Checks that all required core Latin letters and digits exist in the font.
     */
    fun hasRequiredCoreGlyphs(hasGlyphFn: (String) -> Boolean): Boolean {
        return REQUIRED_CORE_GLYPHS.all { glyph ->
            try {
                hasGlyphFn(glyph)
            } catch (_: Throwable) {
                false
            }
        }
    }

    /**
     * Runs [loader] with crash-proof fallback semantics (returns null on any failure).
     */
    fun <T> loadSafely(loader: () -> T, onError: (Throwable) -> Unit = {}): T? {
        return try {
            loader()
        } catch (ex: Throwable) {
            onError(ex)
            null
        }
    }

    fun sanitizeDisplayName(raw: String?): String {
        val cleaned = raw
            ?.replace(Regex("""[\r\n\t]+"""), " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "Custom font"
        return if (cleaned.length > MAX_DISPLAY_NAME_LEN) {
            cleaned.take(MAX_DISPLAY_NAME_LEN - 1).trimEnd() + "…"
        } else {
            cleaned
        }
    }

    fun getCustomFontFile(context: Context): File {
        val dir = File(context.applicationContext.filesDir, FONTS_DIR_NAME)
        return File(dir, CUSTOM_FONT_FILE_NAME)
    }

    fun hasActiveCustomFont(context: Context, prefs: Preferences.App): Boolean {
        return prefs.get<Boolean>(R.string.key_appearance_custom_font_enabled) &&
            getCustomFontFile(context).isFile
    }

    fun getDisplayName(prefs: Preferences.App): String {
        return prefs.get<String>(R.string.key_appearance_custom_font_name).trim()
    }

    fun importFromUri(
        context: Context,
        prefs: Preferences.App,
        uri: Uri,
        displayNameHint: String? = null,
    ): ImportResult {
        val appCtx = context.applicationContext
        val destFile = getCustomFontFile(appCtx)
        val dir = destFile.parentFile ?: File(appCtx.filesDir, FONTS_DIR_NAME)
        if (!dir.exists() && !dir.mkdirs()) {
            return ImportResult.Error(R.string.custom_font_error_io, FailureReason.IO_ERROR)
        }
        val stagingFile = try {
            File.createTempFile("custom_font_", ".tmp", dir)
        } catch (ex: Throwable) {
            Timber.w(ex, "CustomFontManager: failed creating temp staging file")
            return ImportResult.Error(R.string.custom_font_error_io, FailureReason.IO_ERROR)
        }

        try {
            val copyResult = try {
                appCtx.contentResolver.openInputStream(uri)?.use { stream ->
                    copyValidatedFontStream(stream, stagingFile, MAX_FONT_BYTES)
                } ?: CopyResult.Failure(FailureReason.IO_ERROR)
            } catch (ex: Throwable) {
                Timber.w(ex, "CustomFontManager: failed reading URI")
                CopyResult.Failure(FailureReason.IO_ERROR)
            }

            val format = when (copyResult) {
                is CopyResult.Success -> copyResult.format
                is CopyResult.Failure -> {
                    return ImportResult.Error(messageForFailure(copyResult.reason), copyResult.reason)
                }
            }

            val loaded = loadSafely(
                loader = { Typeface.createFromFile(stagingFile) },
                onError = { Timber.w(it, "CustomFontManager: Typeface.createFromFile failed during import") }
            ) ?: return ImportResult.Error(R.string.custom_font_error_corrupt, FailureReason.LOAD_FAILED)

            val paint = Paint().apply { typeface = loaded }
            if (!hasRequiredCoreGlyphs { ch -> paint.hasGlyph(ch) }) {
                return ImportResult.Error(R.string.custom_font_error_missing_glyphs, FailureReason.MISSING_GLYPHS)
            }

            val resolvedName = sanitizeDisplayName(
                displayNameHint ?: queryDisplayName(appCtx, uri) ?: uri.lastPathSegment
            )
            val measuredRatios = measureMetricRatios(loaded)

            synchronized(lock) {
                if (!moveFileAtomically(stagingFile, destFile)) {
                    return ImportResult.Error(R.string.custom_font_error_io, FailureReason.IO_ERROR)
                }
                cachedBase = loaded
                cachedModifiedMs = destFile.lastModified()
                cachedFileLength = destFile.length()
                cachedMetricRatios = measuredRatios
                cachedVariants = arrayOfNulls(4)
                cachedVariants[Typeface.NORMAL] = loaded
            }

            prefs.set(R.string.key_appearance_high_clarity, false)
            prefs.set(R.string.key_appearance_reyk_font, false)
            prefs.set(R.string.key_appearance_mono_font, false)
            prefs.set(R.string.key_appearance_custom_font_name, resolvedName)
            prefs.set(R.string.key_appearance_custom_font_enabled, true)

            return ImportResult.Success(resolvedName, format)
        } finally {
            if (stagingFile.exists()) {
                runCatching { stagingFile.delete() }
            }
        }
    }

    /**
     * Returns the cached custom [Typeface], or null if inactive or failed.
     * Automatically clears the custom font preference on load failure to avoid crash loops.
     */
    fun getTypeface(context: Context, prefs: Preferences.App): Typeface? {
        if (!prefs.get<Boolean>(R.string.key_appearance_custom_font_enabled)) {
            return null
        }
        if (prefs.get<Boolean>(R.string.key_appearance_high_clarity) ||
            prefs.get<Boolean>(R.string.key_appearance_reyk_font) ||
            prefs.get<Boolean>(R.string.key_appearance_mono_font)
        ) {
            return null
        }

        // Zero main-thread disk stat() calls on cache hit; import/clear update cachedBase atomically.
        cachedBase?.let { return it }

        val file = getCustomFontFile(context)
        if (!file.isFile || file.length() < HEADER_SIZE || file.length() > MAX_FONT_BYTES) {
            Timber.w("CustomFontManager: custom font missing or invalid size, resetting to System")
            clearCustomFont(context, prefs)
            return null
        }

        val modMs = file.lastModified()
        val len = file.length()

        synchronized(lock) {
            cachedBase?.let { return it }

            val loaded = loadSafely(
                loader = {
                    val tf = Typeface.createFromFile(file)
                    val paint = Paint().apply { typeface = tf }
                    if (!hasRequiredCoreGlyphs { ch -> paint.hasGlyph(ch) }) {
                        throw IllegalStateException("Custom font missing core Latin/digit glyphs")
                    }
                    tf
                },
                onError = { ex ->
                    Timber.e(ex, "CustomFontManager: failed loading custom font on startup, falling back to System")
                }
            )
            if (loaded == null) {
                clearCacheLocked()
                try {
                    file.delete()
                } catch (_: Throwable) {
                }
                prefs.set(R.string.key_appearance_custom_font_enabled, false)
                prefs.set(R.string.key_appearance_custom_font_name, "")
                return null
            }

            cachedBase = loaded
            cachedModifiedMs = modMs
            cachedFileLength = len
            cachedMetricRatios = measureMetricRatios(loaded)
            cachedVariants = arrayOfNulls(4)
            cachedVariants[Typeface.NORMAL] = loaded
            return loaded
        }
    }

    fun clearCustomFont(context: Context, prefs: Preferences.App) {
        synchronized(lock) {
            clearCacheLocked()
        }
        val file = getCustomFontFile(context)
        val dir = file.parentFile
        runCatching { file.delete() }
        runCatching { dir?.let { File(it, STAGING_FONT_FILE_NAME).delete() } }
        runCatching { dir?.let { File(it, "$CUSTOM_FONT_FILE_NAME.tmp").delete() } }
        prefs.set(R.string.key_appearance_custom_font_enabled, false)
        prefs.set(R.string.key_appearance_custom_font_name, "")
    }

    fun getStyledTypeface(base: Typeface, style: Int): Typeface {
        val masked = style and Typeface.BOLD_ITALIC
        synchronized(lock) {
            if (cachedBase !== base) {
                return if (masked == Typeface.NORMAL) base else Typeface.create(base, masked)
            }
            val existing = cachedVariants[masked]
            if (existing != null) return existing
            val created = if (masked == Typeface.NORMAL) base else Typeface.create(base, masked)
            cachedVariants[masked] = created
            return created
        }
    }

    /**
     * Checks XML attributes during inflation to protect `@font/turbo_mono`, `@font/jetbrainsmono`,
     * and `tnum` live telemetry readouts from being overwritten by a custom reading font.
     */
    fun shouldProtectFromAttrs(attrs: AttributeSet): Boolean {
        val androidFontRes = attrs.getAttributeResourceValue(ANDROID_NS, "fontFamily", 0)
        val appFontRes = attrs.getAttributeResourceValue(APP_NS, "fontFamily", 0)
        if (isProtectedFontRes(androidFontRes) || isProtectedFontRes(appFontRes)) {
            return true
        }
        val featureSettings = attrs.getAttributeValue(ANDROID_NS, "fontFeatureSettings")
        if (!featureSettings.isNullOrEmpty() && featureSettings.contains("tnum")) {
            return true
        }
        val fontName = attrs.getAttributeValue(ANDROID_NS, "fontFamily")
            ?: attrs.getAttributeValue(APP_NS, "fontFamily")
        if (fontName == "monospace") {
            return true
        }
        return false
    }

    private fun isProtectedFontRes(resId: Int): Boolean {
        return resId == R.font.turbo_mono || resId == R.font.jetbrainsmono
    }

    fun applyToInflatedView(view: View, baseTypeface: Typeface, attrs: AttributeSet?) {
        if (view !is TextView) return
        if (attrs != null && shouldProtectFromAttrs(attrs)) {
            view.setTag(R.id.tag_custom_font_protected, true)
            return
        }
        applyToTextView(view, baseTypeface)
    }

    fun applyToDialog(dialog: Dialog, prefs: Preferences.App) {
        val tf = getTypeface(dialog.context, prefs) ?: return
        applyToViewTree(dialog.window?.decorView, tf)
    }

    fun applyToViewTree(root: View?, baseTypeface: Typeface?) {
        if (root == null || baseTypeface == null) return
        if (root is TextView) {
            applyToTextView(root, baseTypeface)
        } else if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                applyToViewTree(root.getChildAt(i), baseTypeface)
            }
        }
    }

    private fun applyToTextView(view: TextView, baseTypeface: Typeface) {
        if (view.getTag(R.id.tag_custom_font_protected) == true) return
        if (view.getTag(R.id.tag_custom_font_applied) === baseTypeface) return

        // Protect Liveprog code editor, tabular numeric telemetry readouts, and explicit monospace views
        if (view.javaClass.name.contains("CodeView", ignoreCase = false)) {
            view.setTag(R.id.tag_custom_font_protected, true)
            return
        }
        if (view.fontFeatureSettings?.contains("tnum") == true) {
            view.setTag(R.id.tag_custom_font_protected, true)
            return
        }
        if (view.typeface === Typeface.MONOSPACE) {
            view.setTag(R.id.tag_custom_font_protected, true)
            return
        }

        val currentStyle = view.typeface?.style ?: Typeface.NORMAL
        view.typeface = getStyledTypeface(baseTypeface, currentStyle)
        // Always retain font padding for custom fonts so tall ascenders and deep descenders (g/y/p/q) are never clipped
        if (!view.includeFontPadding) {
            view.includeFontPadding = true
        }
        val adj = computeMetricAdjustment(cachedMetricRatios, view.textSize)
        if (adj.hasAdjustment) {
            val origPad = (view.getTag(R.id.tag_custom_font_orig_padding) as? IntArray)
                ?: intArrayOf(view.paddingTop, view.paddingBottom).also {
                    view.setTag(R.id.tag_custom_font_orig_padding, it)
                }
            val newTop = origPad[0] + adj.extraTopPx
            val newBottom = origPad[1] + adj.extraBottomPx
            if (view.paddingTop != newTop || view.paddingBottom != newBottom) {
                view.setPadding(view.paddingLeft, newTop, view.paddingRight, newBottom)
            }
        }
        view.setTag(R.id.tag_custom_font_applied, baseTypeface)
    }

    private fun clearCacheLocked() {
        cachedBase = null
        cachedModifiedMs = -1L
        cachedFileLength = -1L
        cachedMetricRatios = FontMetricRatios(DEFAULT_TOP_RATIO, DEFAULT_BOTTOM_RATIO)
        cachedVariants = arrayOfNulls(4)
    }

    private fun moveFileAtomically(src: File, dest: File): Boolean {
        if (src.renameTo(dest)) return true
        if (dest.exists()) {
            val backup = File(dest.parentFile, "${dest.name}.bak")
            if (backup.exists()) backup.delete()
            if (dest.renameTo(backup)) {
                return if (src.renameTo(dest)) {
                    backup.delete()
                    true
                } else {
                    backup.renameTo(dest)
                    false
                }
            }
        }
        return false
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    @StringRes
    private fun messageForFailure(reason: FailureReason): Int = when (reason) {
        FailureReason.TOO_SHORT,
        FailureReason.INVALID_HEADER -> R.string.custom_font_error_invalid
        FailureReason.TOO_LARGE -> R.string.custom_font_error_too_large
        FailureReason.MISSING_GLYPHS -> R.string.custom_font_error_missing_glyphs
        FailureReason.LOAD_FAILED -> R.string.custom_font_error_corrupt
        FailureReason.IO_ERROR -> R.string.custom_font_error_io
    }
}
