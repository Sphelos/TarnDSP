package me.timschneeberger.rootlessjamesdsp.utils.storage

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.Os
import me.timschneeberger.rootlessjamesdsp.utils.extensions.CompatExtensions.getPackageInfoCompat
import timber.log.Timber
import java.io.File
import java.util.*
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

// Based on https://github.com/Iamlooker/Droid-ify/blob/main/core/common/src/main/java/com/looker/core/common/cache/Cache.kt

object Cache {

    private const val RELEASE_DIR = "releases"
    private const val TEMP_DIR = "temporary"

    private fun ensureCacheDir(context: Context, name: String): File {
        return File(
            context.cacheDir,
            name
        ).apply { isDirectory || mkdirs() }
    }

    private fun subPath(dir: File, file: File): String {
        val dirPath = "${dir.path}/"
        val filePath = file.path
        filePath.startsWith(dirPath) || throw RuntimeException()
        return filePath.substring(dirPath.length)
    }

    fun getReleaseFile(context: Context, cacheFileName: String): File {
        val releaseDir = ensureCacheDir(context, RELEASE_DIR).canonicalFile
        val target = File(releaseDir, cacheFileName).canonicalFile
        if (!target.path.startsWith(releaseDir.path + File.separator)) {
            throw SecurityException("Invalid release cache file name")
        }
        return target
    }

    fun getReleaseUri(context: Context, cacheFileName: String): Uri {
        val file = getReleaseFile(context, cacheFileName)
        val packageInfo =
            try {
                context.packageManager.getPackageInfoCompat(
                    context.packageName,
                    PackageManager.GET_PROVIDERS
                )
            } catch (e: Exception) {
                null
            }
        val authority =
            packageInfo?.providers?.find { it.name == Provider::class.java.name }!!.authority
        return Uri.Builder()
            .scheme("content")
            .authority(authority)
            .appendPath(RELEASE_DIR)
            .appendPath(file.name)
            .build()
    }

    fun getTemporaryFile(context: Context): File {
        return File(ensureCacheDir(context, TEMP_DIR), UUID.randomUUID().toString())
    }

    fun cleanupNow(context: Context) {
        runOffMainThread {
            cleanup(
                context,
                Pair(RELEASE_DIR, Duration.ZERO),
                Pair(TEMP_DIR, Duration.ZERO)
            )
        }
    }

    fun cleanup(context: Context) {
        runOffMainThread {
            cleanup(
                context,
                Pair(RELEASE_DIR, 24.hours),
                Pair(TEMP_DIR, 1.hours)
            )
        }
    }

    private fun runOffMainThread(block: () -> Unit) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            block()
        } else {
            thread { block() }
        }
    }

    private fun cleanup(context: Context, vararg dirHours: Pair<String, Duration>) {
        Timber.i("cleaning up")

        val knownNames = dirHours.asSequence().map { it.first }.toSet()
        val files = context.cacheDir.listFiles().orEmpty()
        files.asSequence().filter { it.name !in knownNames }.forEach {
            if (it.isDirectory) {
                cleanupDir(it, Duration.ZERO)
                it.delete()
            } else {
                it.delete()
            }
        }
        dirHours.forEach { (name, duration) ->
            val file = File(context.cacheDir, name)
            if (file.exists()) {
                if (file.isDirectory) {
                    cleanupDir(file, duration)
                } else {
                    file.delete()
                }
            }
        }
    }

    private fun cleanupDir(dir: File, duration: Duration) {
        dir.listFiles()?.forEach {
            val older = duration <= Duration.ZERO || run {
                val olderThan = System.currentTimeMillis() / 1000L - duration.inWholeSeconds
                try {
                    val stat = Os.lstat(it.path)
                    stat.st_atime < olderThan
                } catch (e: Exception) {
                    false
                }
            }
            if (older) {
                if (it.isDirectory) {
                    cleanupDir(it, duration)
                    if (it.isDirectory) {
                        it.delete()
                    }
                } else {
                    it.delete()
                }
            }
        }
    }

    class Provider : ContentProvider() {
        companion object {
            private val defaultColumns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        }

        private fun getFileAndTypeForUri(uri: Uri): Pair<File, String> {
            val segments = uri.pathSegments
            if (segments.isNullOrEmpty() || segments.first() != RELEASE_DIR) {
                throw SecurityException("Disallowed cache URI")
            }
            val ctx = context ?: throw SecurityException("Missing provider context")
            val releaseDir = File(ctx.cacheDir, RELEASE_DIR).canonicalFile
            val relPath = uri.path?.removePrefix("/$RELEASE_DIR/")
                ?.takeIf { it.isNotBlank() && !it.startsWith("/") }
                ?: throw SecurityException("Invalid cache path")
            val target = File(releaseDir, relPath).canonicalFile
            if (!target.path.startsWith(releaseDir.path + File.separator)) {
                throw SecurityException("Path traversal blocked")
            }
            return Pair(target, "application/vnd.android.package-archive")
        }

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri, projection: Array<String>?,
            selection: String?, selectionArgs: Array<out String>?, sortOrder: String?,
        ): Cursor {
            val file = getFileAndTypeForUri(uri).first
            val columns = (projection ?: defaultColumns).mapNotNull {
                when (it) {
                    OpenableColumns.DISPLAY_NAME -> Pair(it, file.name)
                    OpenableColumns.SIZE -> Pair(it, file.length())
                    else -> null
                }
            }.unzip()
            return MatrixCursor(columns.first.toTypedArray()).apply { addRow(columns.second.toTypedArray()) }
        }

        override fun getType(uri: Uri): String = getFileAndTypeForUri(uri).second

        private val unsupported: Nothing
            get() = throw UnsupportedOperationException()

        override fun insert(uri: Uri, contentValues: ContentValues?): Uri = unsupported
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            unsupported

        override fun update(
            uri: Uri, contentValues: ContentValues?,
            selection: String?, selectionArgs: Array<out String>?,
        ): Int = unsupported

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
            if (mode != "r") {
                throw SecurityException("Read-only cache provider")
            }
            val file = getFileAndTypeForUri(uri).first
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
    }
}

