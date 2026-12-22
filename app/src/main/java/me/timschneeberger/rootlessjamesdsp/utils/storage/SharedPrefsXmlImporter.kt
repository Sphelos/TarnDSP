package me.timschneeberger.rootlessjamesdsp.utils.storage

import android.annotation.SuppressLint
import android.content.Context
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.SAXException
import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Parses and serializes standard Android SharedPreferences XML (<map>) and writes entries through
 * [Context.getSharedPreferences] so Android's in-memory SharedPreferencesImpl cache
 * updates immediately (avoiding the stale-cache bug when overwriting XML files on disk).
 */
object SharedPrefsXmlImporter {

    private val FORBIDDEN_DECLARATION_REGEX =
        Regex("""<!\s*(DOCTYPE|ENTITY)(?![A-Za-z0-9_-])""", RegexOption.IGNORE_CASE)
    private val XML_ENCODING_REGEX =
        Regex("""<\?xml[^>]*encoding\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)

    internal interface DspPrefsBackend {
        fun knownNamespaces(): Set<String>
        fun readAll(namespace: String): Map<String, Any>
        fun replaceAll(namespace: String, entries: Map<String, Any>): Boolean
    }

    private class AndroidDspPrefsBackend(private val context: Context) : DspPrefsBackend {
        override fun knownNamespaces(): Set<String> {
            val prefsDir = File(context.applicationInfo.dataDir, "shared_prefs")
            val diskNames = prefsDir.listFiles { f ->
                f.isFile && f.name.startsWith("dsp_") && f.extension == "xml"
            }?.map { it.nameWithoutExtension }.orEmpty()
            return knownDspNamespaces + diskNames
        }

        override fun readAll(namespace: String): Map<String, Any> {
            val prefs = context.getSharedPreferences(namespace, Context.MODE_PRIVATE)
            val copy = linkedMapOf<String, Any>()
            for ((key, value) in prefs.all) {
                if (value == null) continue
                copy[key] = when (value) {
                    is Set<*> -> value.filterIsInstance<String>().toSet()
                    else -> value
                }
            }
            return copy
        }

        @SuppressLint("ApplySharedPref")
        override fun replaceAll(namespace: String, entries: Map<String, Any>): Boolean {
            val prefs = context.getSharedPreferences(namespace, Context.MODE_PRIVATE)
            val editor = prefs.edit().clear()
            for ((key, value) in entries) {
                when (value) {
                    is Boolean -> editor.putBoolean(key, value)
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                    is String -> editor.putString(key, value)
                    is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                }
            }
            return editor.commit()
        }
    }

    internal fun newSafeDocumentBuilderFactory(): DocumentBuilderFactory {
        return DocumentBuilderFactory.newInstance().apply {
            try {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            } catch (_: Exception) {}
            try {
                setFeature("http://xml.org/sax/features/external-general-entities", false)
            } catch (_: Exception) {}
            try {
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            } catch (_: Exception) {}
            try {
                setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            } catch (_: Exception) {}
            // Android's Harmony DocumentBuilderFactoryImpl throws UnsupportedOperationException
            // on setXIncludeAware(false) even though OpenJDK's Xerces supports it.
            try {
                isXIncludeAware = false
            } catch (_: UnsupportedOperationException) {
            } catch (_: Exception) {}
            try {
                isExpandEntityReferences = false
            } catch (_: UnsupportedOperationException) {
            } catch (_: Exception) {}
        }
    }

    private fun detectXmlCharset(bytes: ByteArray): Charset {
        if (bytes.size >= 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            when {
                b0 == 0x00 && b1 == 0x00 && b2 == 0xFE && b3 == 0xFF -> return Charset.forName("UTF-32BE")
                b0 == 0xFF && b1 == 0xFE && b2 == 0x00 && b3 == 0x00 -> return Charset.forName("UTF-32LE")
                b0 == 0x00 && b1 == 0x00 && b2 == 0x00 && b3 == 0x3C -> return Charset.forName("UTF-32BE")
                b0 == 0x3C && b1 == 0x00 && b2 == 0x00 && b3 == 0x00 -> return Charset.forName("UTF-32LE")
            }
        }
        if (bytes.size >= 3) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            if (b0 == 0xEF && b1 == 0xBB && b2 == 0xBF) return Charsets.UTF_8
        }
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFE && b1 == 0xFF) return Charsets.UTF_16BE
            if (b0 == 0xFF && b1 == 0xFE) return Charsets.UTF_16LE
        }
        if (bytes.size >= 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            if (b0 == 0x00 && b2 == 0x00 && b1 != 0x00) return Charsets.UTF_16BE
            if (b1 == 0x00 && b3 == 0x00 && b0 != 0x00) return Charsets.UTF_16LE
        }
        val headerLen = minOf(bytes.size, 256)
        val asciiHeader = String(bytes, 0, headerLen, Charsets.ISO_8859_1)
        val enc = XML_ENCODING_REGEX.find(asciiHeader)?.groupValues?.get(1)
        if (!enc.isNullOrBlank()) {
            runCatching { Charset.forName(enc) }.getOrNull()?.let { return it }
        }
        return Charsets.UTF_8
    }

    private fun rejectDoctypeOrEntity(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val decoded = String(bytes, detectXmlCharset(bytes))
        if (FORBIDDEN_DECLARATION_REGEX.containsMatchIn(decoded)) {
            throw IOException("DOCTYPE and ENTITY declarations are not allowed in SharedPreferences XML")
        }
    }

    fun parseXml(stream: InputStream): Map<String, Any> {
        val bytes = stream.readBytes()
        rejectDoctypeOrEntity(bytes)

        val factory = newSafeDocumentBuilderFactory()
        val builder = factory.newDocumentBuilder().apply {
            setEntityResolver { _, _ ->
                throw SAXException("External entities are not allowed in SharedPreferences XML")
            }
        }
        val doc = builder.parse(ByteArrayInputStream(bytes))
        if (doc.doctype != null) {
            throw IOException("DOCTYPE declarations are not allowed in SharedPreferences XML")
        }
        val root = doc.documentElement ?: return emptyMap()
        if (root.tagName != "map") return emptyMap()

        val result = linkedMapOf<String, Any>()
        val children = root.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType != Node.ELEMENT_NODE) continue
            val elem = node as Element
            val key = elem.getAttribute("name")
            if (key.isNullOrEmpty()) continue

            when (elem.tagName) {
                "boolean" -> elem.getAttribute("value").toBooleanStrictOrNull()?.let { result[key] = it }
                "int" -> elem.getAttribute("value").toIntOrNull()?.let { result[key] = it }
                "long" -> elem.getAttribute("value").toLongOrNull()?.let { result[key] = it }
                "float" -> elem.getAttribute("value").toFloatOrNull()?.takeIf { it.isFinite() }?.let { result[key] = it }
                "string" -> result[key] = elem.textContent ?: ""
                "set" -> {
                    val items = linkedSetOf<String>()
                    val setKids = elem.childNodes
                    for (j in 0 until setKids.length) {
                        val sub = setKids.item(j)
                        if (sub.nodeType == Node.ELEMENT_NODE && (sub as Element).tagName == "string") {
                            items.add(sub.textContent ?: "")
                        }
                    }
                    result[key] = items
                }
            }
        }
        return result
    }

    /**
     * Parses all [files] into memory before touching any live preference.
     * Throws [IOException] if any file is invalid, unreadable, or fails XML/XXE checks.
     */
    fun parseXmlFiles(files: List<File>): Map<String, Map<String, Any>> {
        val parsed = linkedMapOf<String, Map<String, Any>>()
        for (file in files) {
            val prefName = file.nameWithoutExtension
            if (!file.isFile || !prefName.startsWith("dsp_") || file.extension != "xml") {
                throw IOException("Invalid DSP preference XML file: '${file.name}'")
            }
            try {
                parsed[prefName] = file.inputStream().use { parseXml(it) }
            } catch (ex: IOException) {
                throw ex
            } catch (ex: Exception) {
                throw IOException("Failed to parse SharedPreferences XML '${file.name}': ${ex.message}", ex)
            }
        }
        return parsed
    }

    internal fun snapshotDspPrefs(backend: DspPrefsBackend): Map<String, Map<String, Any>> {
        val snapshot = linkedMapOf<String, Map<String, Any>>()
        for (name in backend.knownNamespaces()) {
            snapshot[name] = backend.readAll(name)
        }
        return snapshot
    }

    /**
     * Captures all current known and on-disk `dsp_*` preference namespaces from memory.
     */
    fun snapshotDspPrefs(context: Context): Map<String, Map<String, Any>> =
        snapshotDspPrefs(AndroidDspPrefsBackend(context))

    internal fun replaceDspPrefsTransactionally(
        backend: DspPrefsBackend,
        parsedPrefs: Map<String, Map<String, Any>>,
        clearMissingNamespaces: Boolean = true,
    ) {
        for (ns in parsedPrefs.keys) {
            if (!ns.startsWith("dsp_")) {
                throw IOException("Invalid DSP preference namespace: '$ns'")
            }
        }

        val rollbackSnapshot = snapshotDspPrefs(backend)
        val namespacesToClear = if (clearMissingNamespaces) {
            (rollbackSnapshot.keys - parsedPrefs.keys)
        } else {
            emptySet()
        }

        val touchedNamespaces = linkedSetOf<String>()
        var failureCause: Exception? = null
        var failedNamespace: String? = null

        try {
            for ((ns, entries) in parsedPrefs) {
                touchedNamespaces.add(ns)
                if (!backend.replaceAll(ns, entries)) {
                    failedNamespace = ns
                    break
                }
            }
            if (failedNamespace == null) {
                for (ns in namespacesToClear) {
                    touchedNamespaces.add(ns)
                    if (!backend.replaceAll(ns, emptyMap())) {
                        failedNamespace = ns
                        break
                    }
                }
            }
        } catch (ex: Exception) {
            failureCause = ex
            failedNamespace = touchedNamespaces.lastOrNull()
        }

        if (failedNamespace != null || failureCause != null) {
            for (ns in touchedNamespaces) {
                val previous = rollbackSnapshot[ns] ?: emptyMap()
                try {
                    if (!backend.replaceAll(ns, previous)) {
                        Timber.e("Rollback commit returned false for namespace '$ns'")
                    }
                } catch (rbEx: Exception) {
                    Timber.e(rbEx, "Rollback failed for namespace '$ns'")
                }
            }
            throw IOException(
                "Failed to apply DSP preferences for '${failedNamespace ?: "unknown"}'; rolled back previous state",
                failureCause
            )
        }
    }

    /**
     * Snapshots current `dsp_*` preferences, replaces them with [parsedPrefs] (clearing missing
     * namespaces when [clearMissingNamespaces] is true) using synchronous `.commit()`, and rolls
     * back every touched namespace if any commit fails or throws.
     */
    fun replaceDspPrefsTransactionally(
        context: Context,
        parsedPrefs: Map<String, Map<String, Any>>,
        clearMissingNamespaces: Boolean = true,
    ) {
        replaceDspPrefsTransactionally(AndroidDspPrefsBackend(context), parsedPrefs, clearMissingNamespaces)
    }

    private fun escapeXmlText(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                '\r' -> append("&#13;")
                else -> append(ch)
            }
        }
    }

    private fun escapeXmlAttr(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                '\n' -> append("&#10;")
                '\r' -> append("&#13;")
                '\t' -> append("&#9;")
                else -> append(ch)
            }
        }
    }

    internal fun serializeXml(entries: Map<String, Any>): String = buildString {
        append("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n")
        if (entries.isEmpty()) {
            append("<map />\n")
            return@buildString
        }
        append("<map>\n")
        for ((key, value) in entries) {
            val k = escapeXmlAttr(key)
            when (value) {
                is Boolean -> append("    <boolean name=\"").append(k).append("\" value=\"").append(value).append("\" />\n")
                is Int -> append("    <int name=\"").append(k).append("\" value=\"").append(value).append("\" />\n")
                is Long -> append("    <long name=\"").append(k).append("\" value=\"").append(value).append("\" />\n")
                is Float -> if (value.isFinite()) {
                    append("    <float name=\"").append(k).append("\" value=\"").append(value).append("\" />\n")
                }
                is String -> append("    <string name=\"").append(k).append("\">")
                    .append(escapeXmlText(value)).append("</string>\n")
                is Set<*> -> {
                    val strings = value.filterIsInstance<String>()
                    if (strings.isEmpty()) {
                        append("    <set name=\"").append(k).append("\" />\n")
                    } else {
                        append("    <set name=\"").append(k).append("\">\n")
                        for (item in strings) {
                            append("        <string>").append(escapeXmlText(item)).append("</string>\n")
                        }
                        append("    </set>\n")
                    }
                }
            }
        }
        append("</map>\n")
    }

    /**
     * Writes live in-memory `dsp_*` preferences into XML files under [targetDir] so callers
     * (`Preset.save()`, `BackupManager.createBackup()`) always capture pending `.apply()` edits.
     */
    internal fun writeDspPrefsToDir(context: Context, targetDir: File): List<File> {
        if (!targetDir.exists()) {
            targetDir.mkdirs()
        }
        val backend = AndroidDspPrefsBackend(context)
        val prefsDir = File(context.applicationInfo.dataDir, "shared_prefs")
        val written = mutableListOf<File>()
        for (ns in backend.knownNamespaces().sorted()) {
            val entries = backend.readAll(ns)
            val diskFile = File(prefsDir, "$ns.xml")
            if (entries.isEmpty() && !diskFile.isFile) continue
            val outFile = File(targetDir, "$ns.xml")
            outFile.writeText(serializeXml(entries), Charsets.UTF_8)
            written.add(outFile)
        }
        return written
    }

    fun importXmlFile(context: Context, xmlFile: File, prefName: String = xmlFile.nameWithoutExtension): Boolean {
        if (!xmlFile.isFile || !prefName.startsWith("dsp_")) return false
        return try {
            val entries = xmlFile.inputStream().use { parseXml(it) }
            AndroidDspPrefsBackend(context).replaceAll(prefName, entries)
        } catch (ex: Exception) {
            Timber.e(ex, "Failed to import SharedPreferences XML: ${xmlFile.name}")
            false
        }
    }

    private val knownDspNamespaces = setOf(
        Constants.PREF_BASS,
        Constants.PREF_COMPANDER,
        Constants.PREF_CONVOLVER,
        Constants.PREF_CROSSFEED,
        Constants.PREF_DDC,
        Constants.PREF_EQ,
        Constants.PREF_GEQ,
        Constants.PREF_PEQ,
        Constants.PREF_LIVEPROG,
        Constants.PREF_LOUDNESS,
        Constants.PREF_EAR_SAFETY,
        Constants.PREF_OUTPUT,
        Constants.PREF_REVERB,
        Constants.PREF_STEREOWIDE,
        Constants.PREF_TUBE,
    )

    fun clearDspPrefs(context: Context) {
        val backend = AndroidDspPrefsBackend(context)
        backend.knownNamespaces().forEach { name ->
            backend.replaceAll(name, emptyMap())
        }
    }
}
