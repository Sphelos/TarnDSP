package me.timschneeberger.rootlessjamesdsp.utils.storage

import android.annotation.SuppressLint
import android.content.Context
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import org.w3c.dom.Element
import org.w3c.dom.Node
import timber.log.Timber
import java.io.File
import java.io.InputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Parses standard Android SharedPreferences XML (<map>) and writes entries through
 * [Context.getSharedPreferences] so Android's in-memory SharedPreferencesImpl cache
 * updates immediately (avoiding the stale-cache bug when overwriting XML files on disk).
 */
object SharedPrefsXmlImporter {

    fun parseXml(stream: InputStream): Map<String, Any> {
        val factory = DocumentBuilderFactory.newInstance().apply {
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
            isXIncludeAware = false
            isExpandEntityReferences = false
        }
        val doc = factory.newDocumentBuilder().parse(stream)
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

    @SuppressLint("ApplySharedPref")
    fun importXmlFile(context: Context, xmlFile: File, prefName: String = xmlFile.nameWithoutExtension): Boolean {
        if (!xmlFile.isFile || !prefName.startsWith("dsp_")) return false
        return try {
            val entries = xmlFile.inputStream().use { parseXml(it) }
            val prefs = context.getSharedPreferences(prefName, Context.MODE_PRIVATE)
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
            editor.commit()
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

    @SuppressLint("ApplySharedPref")
    fun clearDspPrefs(context: Context) {
        val prefsDir = File(context.applicationInfo.dataDir, "shared_prefs")
        val diskNames = prefsDir.listFiles { f -> f.isFile && f.name.startsWith("dsp_") && f.extension == "xml" }
            ?.map { it.nameWithoutExtension }
            .orEmpty()
        (knownDspNamespaces + diskNames).forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }
}
