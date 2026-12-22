package me.timschneeberger.rootlessjamesdsp.backup

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.IBinder
import android.os.Parcel
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.model.preset.Preset
import me.timschneeberger.rootlessjamesdsp.preference.FileLibraryPreference
import me.timschneeberger.rootlessjamesdsp.service.ShizukuSubmixUserService
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.broadcastPresetLoadEvent
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import me.timschneeberger.rootlessjamesdsp.utils.storage.SharedPrefsXmlImporter
import me.timschneeberger.rootlessjamesdsp.utils.storage.StorageUtils
import me.timschneeberger.rootlessjamesdsp.utils.storage.Tar
import okio.buffer
import okio.gzip
import okio.source
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import rikka.shizuku.Shizuku
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Detects sibling JamesDSP / RootlessJamesDSP installs and imports user presets,
 * Convolver IRs, DDCs, Liveprog scripts, or selective items from .tar.gz backups.
 */
object LegacyImportManager : KoinComponent {

    data class DetectedInstall(
        val packageName: String,
        val label: String,
    )

    data class SelectableImportItem(
        val key: String,
        val displayLabel: String,
        val defaultChecked: Boolean = true,
    )

    data class InspectedBackup(
        val tempDir: File,
        val items: List<SelectableImportItem>,
    )

    private const val MAX_SINGLE_PRESET_BYTES = 50L * 1024L * 1024L

    private val KNOWN_PACKAGES = listOf(
        "me.timschneeberger.rootlessjamesdsp" to "RootlessJamesDSP",
        "me.timschneeberger.rootlessjamesdsp.turbo" to "RootlessJamesDSP Turbo",
        "me.timschneeberger.rootlessjamesdsp.debug" to "RootlessJamesDSP Debug",
        "james.dsp" to "JamesDSP (Root)",
        "com.sphelos.tarndsp.test" to "TarnDSP Test",
    )

    fun detectOtherInstalls(context: Context): List<DetectedInstall> {
        val pm = context.packageManager
        val self = context.packageName
        val found = mutableListOf<DetectedInstall>()
        for ((pkg, fallbackLabel) in KNOWN_PACKAGES) {
            if (pkg == self) continue
            try {
                val info = pm.getApplicationInfo(pkg, 0)
                val label = pm.getApplicationLabel(info)?.toString()?.takeIf { it.isNotBlank() } ?: fallbackLabel
                found.add(DetectedInstall(pkg, label))
            } catch (_: PackageManager.NameNotFoundException) {
                // Not installed
            } catch (_: Throwable) {
                // Ignore query errors
            }
        }
        return found
    }

    fun isShizukuReady(): Boolean {
        return try {
            Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    private fun getBuiltInAssets(context: Context): Set<String> {
        val builtIn = mutableSetOf<String>()
        for (cat in listOf("Convolver", "DDC", "Liveprog")) {
            try {
                context.assets.list(cat)?.forEach { name ->
                    builtIn.add("$cat/$name".lowercase())
                }
            } catch (_: Throwable) {
            }
        }
        // Also ignore legacy Church.wav that upstream ships
        builtIn.add("convolver/church.wav")
        return builtIn
    }

    private fun <T> withShizukuService(context: Context, block: (IBinder) -> T): T {
        val args = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuSubmixUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("submix")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

        val latch = CountDownLatch(1)
        var boundBinder: IBinder? = null
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                boundBinder = service
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                boundBinder = null
            }
        }

        Shizuku.bindUserService(args, conn)
        try {
            if (!latch.await(4, TimeUnit.SECONDS) || boundBinder == null) {
                throw IllegalStateException("Could not connect to Shizuku helper")
            }
            return block(boundBinder!!)
        } finally {
            try {
                Shizuku.unbindUserService(args, conn, false)
            } catch (_: Throwable) {
            }
        }
    }

    suspend fun listDirectImportItems(
        context: Context,
        sourcePkg: String,
    ): List<SelectableImportItem> = withContext(Dispatchers.IO) {
        val builtIn = getBuiltInAssets(context)
        val rawPaths = withShizukuService(context) { binder ->
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(ShizukuSubmixUserService.DESCRIPTOR)
                data.writeString(sourcePkg)
                binder.transact(ShizukuSubmixUserService.TX_LIST_EXTERNAL_FILES, data, reply, 0)
                reply.readException()
                reply.createStringArray() ?: emptyArray()
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        rawPaths
            .filter { rel -> !builtIn.contains(rel.lowercase()) }
            .map { rel ->
                val cat = rel.substringBefore('/')
                val name = rel.substringAfter('/')
                val pretty = when (cat) {
                    "Presets" -> "Preset: ${name.removeSuffix(".tar")}"
                    "Convolver" -> "Convolver IR: $name"
                    "DDC" -> "DDC: $name"
                    "Liveprog" -> "Liveprog: $name"
                    else -> rel
                }
                SelectableImportItem(key = rel, displayLabel = pretty, defaultChecked = true)
            }
    }

    suspend fun copyDirectImportItems(
        context: Context,
        sourcePkg: String,
        relativePaths: List<String>,
    ): Int = withContext(Dispatchers.IO) {
        if (relativePaths.isEmpty()) return@withContext 0
        val extRoot = context.getExternalFilesDir(null)
            ?: throw IllegalStateException("External files directory unavailable")
        extRoot.mkdirs()
        val extRootCanonical = extRoot.canonicalFile
        val extRootPrefix = extRootCanonical.path + File.separator

        // Read each file via read-only ParcelFileDescriptor from Shizuku (uid=2000),
        // then write using TarnDSP's own UID so Android 14-16 FUSE never creates shell-owned dirs (EACCES).
        val copied = withShizukuService(context) { binder ->
            var count = 0
            for (rel in relativePaths) {
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                try {
                    val dst = File(extRootCanonical, rel).canonicalFile
                    if (!dst.path.startsWith(extRootPrefix)) {
                        Timber.w("Blocked out-of-bounds direct import path: $rel")
                        continue
                    }
                    data.writeInterfaceToken(ShizukuSubmixUserService.DESCRIPTOR)
                    data.writeString(sourcePkg)
                    data.writeString(rel)
                    binder.transact(ShizukuSubmixUserService.TX_OPEN_EXTERNAL_FILE, data, reply, 0)
                    reply.readException()
                    if (reply.readInt() == 1) {
                        val pfd = android.os.ParcelFileDescriptor.CREATOR.createFromParcel(reply)
                        pfd.use { fd ->
                            dst.parentFile?.mkdirs()
                            android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                                dst.outputStream().use { output -> input.copyTo(output) }
                            }
                            count++
                        }
                    }
                } catch (ex: Throwable) {
                    Timber.w(ex, "Failed importing $rel from $sourcePkg")
                } finally {
                    data.recycle()
                    reply.recycle()
                }
            }
            count
        }

        if (copied > 0) {
            context.broadcastPresetLoadEvent()
            context.sendLocalBroadcast(Intent(Constants.ACTION_BACKUP_RESTORED))
        }
        copied
    }

    suspend fun inspectBackupArchive(context: Context, uri: Uri): InspectedBackup =
        withContext(Dispatchers.IO) {
            val builtIn = getBuiltInAssets(context)
            val targetFolder = File(context.cacheDir, "selective_import_${System.currentTimeMillis()}")
            targetFolder.mkdirs()
            var keepTempDir = false
            try {
                val rawInput = context.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Could not open selected file")

                rawInput.use { input ->
                    input.source().gzip().buffer().inputStream().use { stream ->
                        val metadata = Tar.Reader(stream) { name ->
                            if (name.contains("..") || name.startsWith("/") || name.startsWith("\\") || name.contains("\\")) {
                                return@Reader false
                            }
                            (name.startsWith("shared_prefs/dsp_") && name.endsWith(".xml")) ||
                                name.startsWith("profiles/") ||
                                FileLibraryPreference.types.any {
                                    name.contains(it.key) && it.value.any { ext -> name.endsWith(ext) }
                                }
                        }.extract(targetFolder)

                        if (metadata == null) {
                            throw UnsupportedOperationException(
                                context.getString(R.string.backup_restore_error_format)
                            )
                        }
                    }
                }

                val items = mutableListOf<SelectableImportItem>()

                // Active DSP settings
                val sharedPrefs = File(targetFolder, "shared_prefs").listFiles()
                    ?.filter { it.isFile && it.name.startsWith("dsp_") && it.extension == "xml" }
                    .orEmpty()
                if (sharedPrefs.isNotEmpty()) {
                    items.add(
                        SelectableImportItem(
                            key = "SECTION:shared_prefs",
                            displayLabel = "Active DSP settings (${sharedPrefs.size} modules)",
                            defaultChecked = true,
                        )
                    )
                }

                // Device profiles
                val profilesDir = File(targetFolder, "profiles")
                if (profilesDir.exists() && profilesDir.walkTopDown().any { it.isFile }) {
                    items.add(
                        SelectableImportItem(
                            key = "SECTION:profiles",
                            displayLabel = "Bluetooth / device auto-profiles",
                            defaultChecked = true,
                        )
                    )
                }

                // Individual custom files (Presets, Convolver, DDC, Liveprog)
                for (cat in listOf("Presets", "Convolver", "DDC", "Liveprog")) {
                    File(targetFolder, cat).listFiles()
                        ?.filter { it.isFile && !builtIn.contains("$cat/${it.name}".lowercase()) }
                        ?.sortedBy { it.name.lowercase() }
                        ?.forEach { f ->
                            val pretty = when (cat) {
                                "Presets" -> "Preset: ${f.name.removeSuffix(".tar")}"
                                "Convolver" -> "Convolver IR: ${f.name}"
                                "DDC" -> "DDC: ${f.name}"
                                "Liveprog" -> "Liveprog: ${f.name}"
                                else -> "$cat/${f.name}"
                            }
                            items.add(
                                SelectableImportItem(
                                    key = "FILE:$cat/${f.name}",
                                    displayLabel = pretty,
                                    defaultChecked = true,
                                )
                            )
                        }
                }

                keepTempDir = true
                InspectedBackup(targetFolder, items)
            } finally {
                if (!keepTempDir) {
                    targetFolder.deleteRecursively()
                }
            }
        }

    suspend fun applySelectiveBackup(
        context: Context,
        tempDir: File,
        selectedKeys: Set<String>,
    ): Int = withContext(Dispatchers.IO) {
        val preferences: Preferences.App by inject()
        var imported = 0
        try {
            if ("SECTION:shared_prefs" in selectedKeys) {
                val src = File(tempDir, "shared_prefs")
                if (src.exists()) {
                    src.listFiles { f -> f.isFile && f.name.startsWith("dsp_") && f.extension == "xml" }
                        ?.forEach { xml -> SharedPrefsXmlImporter.importXmlFile(context, xml) }
                    imported++
                }
            }
            if ("SECTION:profiles" in selectedKeys) {
                val src = File(tempDir, "profiles")
                val dst = File(context.applicationInfo.dataDir + "/files/profiles")
                if (src.exists()) {
                    src.copyRecursively(dst, overwrite = true)
                    preferences.set(R.string.key_device_profiles_enable, true)
                    imported++
                }
            }

            val extRoot = context.getExternalFilesDir(null)
            if (extRoot != null) {
                val tempCanonical = tempDir.canonicalFile
                val tempPrefix = tempCanonical.path + File.separator
                val extCanonical = extRoot.canonicalFile
                val extPrefix = extCanonical.path + File.separator
                selectedKeys
                    .filter { it.startsWith("FILE:") }
                    .forEach { key ->
                        val rel = key.removePrefix("FILE:")
                        val src = File(tempCanonical, rel).canonicalFile
                        val dst = File(extCanonical, rel).canonicalFile
                        if (!src.path.startsWith(tempPrefix) || !dst.path.startsWith(extPrefix)) {
                            Timber.w("Blocked out-of-bounds selective import entry: $rel")
                            return@forEach
                        }
                        if (src.exists() && src.isFile) {
                            dst.parentFile?.mkdirs()
                            src.copyTo(dst, overwrite = true)
                            imported++
                        }
                    }
            }

            if (imported > 0) {
                context.broadcastPresetLoadEvent()
                context.sendLocalBroadcast(Intent(Constants.ACTION_BACKUP_RESTORED))
            }
        } finally {
            tempDir.deleteRecursively()
        }
        imported
    }

    suspend fun importSinglePreset(context: Context, uri: Uri): String =
        withContext(Dispatchers.IO) {
            var fileName = "ImportedPreset.tar"
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        cursor.getString(0)?.takeIf { it.isNotBlank() }?.let { fileName = it }
                    }
                }
            val sanitized = StorageUtils.sanitizeFileName(fileName) ?: "ImportedPreset.tar"
            val safeName = if (sanitized.endsWith(".tar", ignoreCase = true)) sanitized else "$sanitized.tar"
            val presetsDir = File(context.getExternalFilesDir(null), "Presets").apply { mkdirs() }
            val dst = File(presetsDir, safeName).canonicalFile
            if (dst.parentFile != presetsDir.canonicalFile) {
                throw SecurityException("Blocked invalid preset filename: $safeName")
            }

            val tmpFile = File.createTempFile("preset_import_", ".tar", context.cacheDir)
            val metaDir = File(context.cacheDir, "preset_meta_${System.currentTimeMillis()}")
            try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    tmpFile.outputStream().use { output ->
                        val buf = ByteArray(8192)
                        var total = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n == -1) break
                            total += n
                            if (total > MAX_SINGLE_PRESET_BYTES) {
                                throw IOException("Preset file exceeds maximum allowed size (50 MB)")
                            }
                            output.write(buf, 0, n)
                        }
                        output.flush()
                    }
                } ?: throw IllegalStateException("Could not read selected preset file")

                val valid = FileInputStream(tmpFile).use { Preset.validate(it) }
                if (!valid) {
                    throw UnsupportedOperationException(context.getString(R.string.filelibrary_corrupted))
                }

                val metadata = FileInputStream(tmpFile).use { stream ->
                    Tar.Reader(stream) { false }.extract(metaDir)
                } ?: throw UnsupportedOperationException(context.getString(R.string.filelibrary_corrupted))
                if (metadata[BackupManager.META_IS_BACKUP]?.toBoolean() == true) {
                    throw UnsupportedOperationException(context.getString(R.string.filelibrary_is_backup_not_preset))
                }

                tmpFile.copyTo(dst, overwrite = true)
            } finally {
                tmpFile.delete()
                metaDir.deleteRecursively()
            }

            context.broadcastPresetLoadEvent()
            context.sendLocalBroadcast(Intent(Constants.ACTION_BACKUP_RESTORED))
            Timber.i("Imported single preset: ${dst.name}")
            dst.name.removeSuffix(".tar")
        }
}
