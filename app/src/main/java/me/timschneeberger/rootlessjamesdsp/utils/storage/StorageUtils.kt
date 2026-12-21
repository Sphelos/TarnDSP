package me.timschneeberger.rootlessjamesdsp.utils.storage

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream


object StorageUtils {

    fun importFile(context: Context, targetDir: String, uri: Uri): File? {
        val name = queryName(context, uri)
        if(name == null) {
            Timber.e("importFile: name is null")
            return null
        }

        val targetRoot = File(targetDir).canonicalFile
        val destinationFile = File(targetRoot, name).canonicalFile
        if (destinationFile.parentFile != targetRoot) {
            Timber.e("importFile: resolved path escapes target directory")
            return null
        }
        try {
            val ins = context.contentResolver.openInputStream(uri) ?: return null
            ins.use {
                if (!createFileFromStream(it, destinationFile))
                    return null
            }
        } catch (ex: Exception) {
            Timber.e(ex.message)
            ex.printStackTrace()
            return null
        }
        return destinationFile
    }

    fun openInputStreamSafe(context: Context, uri: Uri): InputStream? {
        return try {
            context.contentResolver.openInputStream(uri)
        } catch (ex: Exception) {
            Timber.e(ex.message)
            ex.printStackTrace()
            null
        }
    }

    private fun createFileFromStream(ins: InputStream, destination: File?): Boolean {
        try {
            FileOutputStream(destination).use { os ->
                val buffer = ByteArray(4096)
                var length: Int
                while (ins.read(buffer).also { length = it } > 0) {
                    os.write(buffer, 0, length)
                }
                os.flush()
            }
        } catch (ex: Exception) {
            Timber.e(ex.message)
            ex.printStackTrace()
            return false
        }
        return true
    }

    fun sanitizeFileName(raw: String?): String? {
        if (raw == null) return null
        val noControl = buildString(raw.length) {
            for (ch in raw) {
                if (ch >= ' ' && ch != '\u007F') append(ch)
            }
        }
        val base = noControl
            .substringAfterLast('/')
            .substringAfterLast('\\')
        var cleaned = base
            .replace("/", "")
            .replace("\\", "")
        while (cleaned.contains("..")) {
            cleaned = cleaned.replace("..", "")
        }
        cleaned = cleaned.trimStart { it == '.' || it.isWhitespace() }.trimEnd { it.isWhitespace() }
        return cleaned.takeIf { it.isNotEmpty() }
    }

    fun queryName(context: Context, uri: Uri): String? {
        val returnCursor = context.contentResolver.query(uri, null, null, null, null)
            ?: return null
        return returnCursor.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nameIndex < 0 || !cursor.moveToFirst()) return@use null
            sanitizeFileName(cursor.getString(nameIndex))
        }
    }
}