package me.timschneeberger.rootlessjamesdsp.utils.storage

import android.content.Context
import android.system.ErrnoException
import org.kamranzafar.jtar.TarEntry
import org.kamranzafar.jtar.TarInputStream
import org.kamranzafar.jtar.TarOutputStream
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

object Tar {
    private const val FILE_METADATA = "metadata"
    private const val MAX_ENTRIES = 5_000
    private const val MAX_TOTAL_BYTES = 512L * 1024L * 1024L
    private const val MAX_METADATA_BYTES = 64L * 1024L

    /**
     * Create tar composer
     * @throws FileNotFoundException if file already exists as a directory or cannot be created for other reasons
     * @throws SecurityException if write access is denied
     */
    class Composer: AutoCloseable, KoinComponent {
        private val customCacheDir: File?

        constructor(outputStream: OutputStream, cacheDir: File? = null) {
            stream = TarOutputStream(outputStream)
            customCacheDir = cacheDir
        }

        constructor(file: File, cacheDir: File? = null) {
            stream = TarOutputStream(file)
            customCacheDir = cacheDir
        }

        private val context: Context by inject()
        private val stream: TarOutputStream

        var metadata = mutableMapOf<String, String>()

        fun add(file: File, entryPath: String? = null): Boolean {
            if (!file.exists() || file.isDirectory) {
                Timber.e("addFile: ${file.absolutePath} is not valid")
                return false
            }

            stream.putNextEntry(TarEntry(file, (entryPath ?: file.name)))
            BufferedInputStream(FileInputStream(file)).use { origin ->
                var count: Int
                val data = ByteArray(2048)
                while (origin.read(data).also { count = it } != -1) {
                    stream.write(data, 0, count)
                }
                stream.flush()
            }
            return true
        }

        override fun close() {
            try {
                val tmpParent = customCacheDir ?: context.cacheDir
                if (!tmpParent.exists()) tmpParent.mkdirs()
                val metaFile = File.createTempFile("tar_meta_", ".tmp", tmpParent)
                try {
                    metaFile.writeText(
                        metadata
                            .map { "${it.key}=${it.value}" }
                            .joinToString("\n")
                    )
                    add(metaFile, FILE_METADATA)
                } finally {
                    metaFile.delete()
                }
            } finally {
                stream.close()
            }
        }
    }

    /**
     * Wraps [TarInputStream] to guard against jtar 2.3's infinite loop in `skipPad()`
     * when a corrupt, truncated, or non-tar stream ends mid-512-byte block.
     */
    private class SafeTarInputStream(inStream: InputStream) : TarInputStream(inStream) {
        override fun skipPad() {
            val offset = currentOffset
            if (offset <= 0L) return
            val extra = (offset % 512L).toInt()
            if (extra <= 0) return
            var numSkipped = 0L
            val needed = (512 - extra).toLong()
            while (numSkipped < needed) {
                val res = skip(needed - numSkipped)
                if (res <= 0L) {
                    throw IOException("Truncated tar archive: unexpected EOF while skipping padding")
                }
                numSkipped += res
            }
        }
    }

    /** Create tar reader */
    class Reader(
        private val inStream: InputStream,
        private val shouldExtract: ((entryName: String) -> Boolean) = { true },
    ) {
        internal var maxEntries: Int = MAX_ENTRIES
        internal var maxTotalBytes: Long = MAX_TOTAL_BYTES
        internal var maxMetadataBytes: Long = MAX_METADATA_BYTES

        private fun process(onNextEntry: (tis: TarInputStream, entryName: String, isDirectory: Boolean) -> Unit) {
            SafeTarInputStream(BufferedInputStream(inStream)).use { tis ->
                var entry: TarEntry?
                var entryCount = 0
                while (tis.nextEntry.also { entry = it } != null) {
                    entryCount++
                    if (entryCount > maxEntries) {
                        throw IOException("Archive exceeds maximum entry limit ($maxEntries)")
                    }
                    val current = entry ?: break
                    if (current.size < 0L) {
                        throw IOException("Invalid negative tar entry size: ${current.size}")
                    }
                    val entryName = current.name ?: break

                    if (!shouldExtract(entryName) && entryName != FILE_METADATA) {
                        Timber.w("Entry name ignored: $entryName")
                        continue
                    }

                    onNextEntry(tis, entryName, current.isDirectory)
                }
            }
        }

        fun validate(metadataValidator: ((Map<String, String>) -> Boolean)? = null): Boolean {
            Timber.d("Validating preset")

            var contentCount = 0
            val metadataBytes = ByteArrayOutputStream()
            try {
                val data = ByteArray(2048)
                process { stream, name, isDirectory ->
                    if (name == FILE_METADATA && !isDirectory) {
                        var metaSize = 0L
                        var count: Int
                        while (stream.read(data).also { count = it } != -1) {
                            metaSize += count
                            if (metaSize > maxMetadataBytes) {
                                throw IOException("Archive metadata exceeds maximum size ($maxMetadataBytes bytes)")
                            }
                            metadataBytes.write(data, 0, count)
                        }
                        return@process
                    }
                    if (!isDirectory) {
                        contentCount++
                    }
                }
                metadataBytes.flush()
            }
            catch(ex: Exception) {
                Timber.e("Validation failed due to exception")
                Timber.w(ex)
                return false
            }

            if (contentCount < 1) {
                Timber.e("Archive did not contain any useful data")
                return false
            }

            if (metadataValidator != null) {
                val parsedMeta = parseMetadata(metadataBytes)
                if (!metadataValidator(parsedMeta)) {
                    Timber.e("Archive metadata rejected by validator")
                    return false
                }
            }

            return true
        }

        fun extract(targetFolder: File) : Map<String, String>? {
            if(targetFolder.exists())
                targetFolder.deleteRecursively()
            targetFolder.mkdirs()

            val baseDir = targetFolder.canonicalFile
            val basePrefix = baseDir.path + File.separator
            val metadataBytes = ByteArrayOutputStream()
            var totalBytes = 0L
            try {
                process { stream, name, isDirectory ->
                    var count: Int
                    val data = ByteArray(2048)
                    val outFile = File(baseDir, name).canonicalFile
                    if (!outFile.path.startsWith(basePrefix)) {
                        throw IOException("Blocked path traversal entry in archive: $name")
                    }
                    if (isDirectory) {
                        return@process
                    }
                    if (name == FILE_METADATA) {
                        var metaSize = 0L
                        while (stream.read(data).also { count = it } != -1) {
                            metaSize += count
                            totalBytes += count
                            if (metaSize > maxMetadataBytes) {
                                throw IOException("Archive metadata exceeds maximum size ($maxMetadataBytes bytes)")
                            }
                            if (totalBytes > maxTotalBytes) {
                                throw IOException("Archive exceeds maximum extracted size ($maxTotalBytes bytes)")
                            }
                            metadataBytes.write(data, 0, count)
                        }
                        return@process
                    }
                    // create subdirectories in archive entry name
                    outFile.parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(outFile)).use { dest ->
                        while (stream.read(data).also { count = it } != -1) {
                            totalBytes += count
                            if (totalBytes > maxTotalBytes) {
                                throw IOException("Archive exceeds maximum extracted size ($maxTotalBytes bytes)")
                            }
                            dest.write(data, 0, count)
                        }
                        dest.flush()
                    }
                }
                metadataBytes.flush()
            }
            catch(ex: ErrnoException) {
                Timber.e("Extraction failed; errno=${ex.errno}")
                Timber.w(ex)
                targetFolder.deleteRecursively()
                return null
            }
            catch(ex: IOException) {
                Timber.e("Extraction failed")
                Timber.w(ex)
                targetFolder.deleteRecursively()
                return null
            }
            catch(ex: RuntimeException) {
                Timber.e("Extraction failed due to runtime error")
                Timber.w(ex)
                targetFolder.deleteRecursively()
                return null
            }

            return parseMetadata(metadataBytes)
        }

        private fun parseMetadata(metadataBytes: ByteArrayOutputStream): Map<String, String> {
            return mutableMapOf<String, String>().apply {
                metadataBytes.toString(Charsets.UTF_8.name()).lines().forEach {
                    val args = it.split("=", limit = 2)
                    if (args.size < 2)
                        return@forEach

                    this[args[0].trim()] = args[1].trim()
                }
            }
        }
    }

}