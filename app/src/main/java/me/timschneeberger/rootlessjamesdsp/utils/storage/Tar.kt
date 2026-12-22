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
        constructor(outputStream: OutputStream) {
            stream = TarOutputStream(outputStream)
        }

        constructor(file: File) {
            stream = TarOutputStream(file)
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
            add(
                File(context.cacheDir, FILE_METADATA).apply {
                    writeText(
                        metadata
                            .map { "${it.key}=${it.value}" }
                            .joinToString("\n")
                    )
                }
            )
            stream.close()
        }
    }

    /** Create tar reader */
    class Reader(
        private val inStream: InputStream,
        private val shouldExtract: ((entryName: String) -> Boolean) = { true }
    ) {
        private fun process(onNextEntry: (tis: TarInputStream, entryName: String) -> Unit) {
            TarInputStream(BufferedInputStream(inStream)).use { tis ->
                var entry: TarEntry?
                var entryCount = 0
                while (tis.nextEntry.also { entry = it } != null) {
                    entryCount++
                    if (entryCount > MAX_ENTRIES) {
                        throw IOException("Archive exceeds maximum entry limit ($MAX_ENTRIES)")
                    }
                    val entryName = entry?.name
                    entryName ?: break

                    if (!shouldExtract(entryName) && entryName != FILE_METADATA) {
                        Timber.w("Entry name ignored: $entryName")
                        continue
                    }

                    onNextEntry(tis, entryName)
                }
            }
        }

        fun validate(): Boolean {
            Timber.d("Validating preset")

            var knownCount = 0
            try {
                process { _, _ -> knownCount++ }
            }
            catch(ex: Exception) {
                Timber.e("Validation failed due to exception")
                Timber.w(ex)
                return false
            }

            if (knownCount < 1) {
                Timber.e("Archive did not contain any useful data")
                return false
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
                process { stream, name ->
                    var count: Int
                    val data = ByteArray(2048)
                    val outFile = File(baseDir, name).canonicalFile
                    if (!outFile.path.startsWith(basePrefix)) {
                        throw IOException("Blocked path traversal entry in archive: $name")
                    }
                    if (name == FILE_METADATA) {
                        var metaSize = 0L
                        while (stream.read(data).also { count = it } != -1) {
                            metaSize += count
                            totalBytes += count
                            if (metaSize > MAX_METADATA_BYTES) {
                                throw IOException("Archive metadata exceeds maximum size ($MAX_METADATA_BYTES bytes)")
                            }
                            if (totalBytes > MAX_TOTAL_BYTES) {
                                throw IOException("Archive exceeds maximum extracted size ($MAX_TOTAL_BYTES bytes)")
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
                            if (totalBytes > MAX_TOTAL_BYTES) {
                                throw IOException("Archive exceeds maximum extracted size ($MAX_TOTAL_BYTES bytes)")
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

            return mutableMapOf<String, String>().apply {
                metadataBytes.toString().lines().forEach {
                    val args = it.split("=")
                    if(args.size < 2)
                        return@forEach

                    this[args[0]] = args[1].trim()
                }
            }
        }
    }

}