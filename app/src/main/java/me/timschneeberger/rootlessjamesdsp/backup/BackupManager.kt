package me.timschneeberger.rootlessjamesdsp.backup

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.hippo.unifile.UniFile
import kotlinx.coroutines.Job
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.model.preset.Preset
import me.timschneeberger.rootlessjamesdsp.preference.FileLibraryPreference
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.broadcastPresetLoadEvent
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import me.timschneeberger.rootlessjamesdsp.utils.storage.SharedPrefsXmlImporter
import me.timschneeberger.rootlessjamesdsp.utils.storage.Tar
import okio.buffer
import okio.gzip
import okio.sink
import okio.source
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BackupManager(private val context: Context): KoinComponent {
    private val preferences: Preferences.App by inject()
    var job: Job? = null

    /**
     * Create backup file from database
     *
     * @param uri path of Uri
     * @param isAutoBackup backup called from scheduled backup job
     */
    fun createBackup(uri: Uri, isAutoBackup: Boolean): String {
        Timber.d("Creating backup (auto=$isAutoBackup) to $uri")

        var file: UniFile? = null
        var stagedPrefsDir: File? = null
        try {
            file = (if (isAutoBackup) {
                        // Get dir of file and create
                        var dir = UniFile.fromUri(context, uri)
                        dir = dir.createDirectory("automatic")

                        // Delete older backups
                        val numberOfBackups = (preferences.get<String>(R.string.key_backup_maximum).toIntOrNull() ?: 2).coerceAtLeast(1)
                        val backupRegex = Regex("""jamesdsp_backup_\d+-\d+-\d+_\d+-\d+.tar.gz""")
                        dir.listFiles { _, filename -> backupRegex.matches(filename) }
                            .orEmpty()
                            .sortedByDescending { it.name }
                            .drop(numberOfBackups - 1)
                            .forEach { it.delete() }

                        // Create new file to place backup
                        dir.createFile(getBackupFilename())
                    } else {
                        UniFile.fromUri(context, uri)
                    })
                ?: throw Exception("Couldn't create backup file")

            if (!file.isFile) {
                throw IllegalStateException("Failed to get handle on file")
            }

            Tar.Composer(file.openOutputStream().sink().gzip().buffer().outputStream()).use { c ->
                c.metadata = mutableMapOf(
                    META_MIN_VERSION_CODE to BuildConfig.VERSION_CODE.toString(),
                    META_FLAVOR to BuildConfig.FLAVOR,
                    META_IS_BACKUP to true.toString(),
                    META_HAS_DEVICE_PROFILES to false.toString()
                )

                val prefsDir = Preset.createUniqueTempDir(context.cacheDir, "backup_save_")
                stagedPrefsDir = prefsDir
                SharedPrefsXmlImporter.writeDspPrefsToDir(context, prefsDir)
                    .forEach { c.add(it, "shared_prefs/${it.name}") }

                if(preferences.get<Boolean>(R.string.key_device_profiles_enable)) {
                    c.metadata[META_HAS_DEVICE_PROFILES] = true.toString()
                    File(context.applicationInfo.dataDir + "/files/profiles").let { root ->
                        root
                            .walkTopDown()
                            .filter { it.isFile }
                            .forEach { c.add(it, "profiles/${it.toRelativeString(root)}") }
                    }
                }

                FileLibraryPreference.types.entries.forEach { entry ->
                    File(context.getExternalFilesDir(null), "/${entry.key}")
                        .listFiles()
                        ?.filter { entry.value.any { ext -> it.absolutePath.endsWith(ext, ignoreCase = true) } }
                        ?.forEach { c.add(it, "${entry.key}/${it.name}") }
                }
            }


            return file.uri.toString()
        } catch (e: Exception) {
            Timber.e(e)
            file?.delete()
            throw e
        } finally {
            stagedPrefsDir?.deleteRecursively()
        }
    }

    fun restoreBackup(uri: Uri, dirty: Boolean) {
        Timber.d("Restoring backup from $uri")

        val rawInput = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Could not open selected backup file")

        rawInput.use { input ->
            input.source().gzip().buffer().inputStream().use { stream ->
                val targetFolder = Preset.createUniqueTempDir(context.cacheDir, "restore_")
                try {
                    val metadata = Tar.Reader(stream, ::isKnownFile).extract(targetFolder)
                        ?: throw UnsupportedOperationException(context.getString(R.string.backup_restore_error_format))

                    val isBackupFlag = metadata[META_IS_BACKUP]
                    if (isBackupFlag?.equals("false", ignoreCase = true) == true ||
                        (metadata.containsKey(Preset.META_VERSION) && isBackupFlag?.toBoolean() != true)
                    ) {
                        throw UnsupportedOperationException(context.getString(R.string.backup_restore_error_format))
                    }

                    if(BuildConfig.VERSION_CODE < (metadata[META_MIN_VERSION_CODE]?.toIntOrNull() ?: 0)) {
                        throw UnsupportedOperationException(context.getString(R.string.backup_restore_error_version_too_new))
                    }

                    // Guard against empty or wrong-format archives wiping existing user data on clean restore.
                    val extractedEntries = targetFolder.listFiles()
                    if (extractedEntries.isNullOrEmpty()) {
                        throw UnsupportedOperationException(context.getString(R.string.backup_restore_error_format))
                    }

                    // Parse all backup DSP XMLs before wiping or modifying any live data.
                    val sharedPrefsDir = File(targetFolder, "shared_prefs")
                    val dspXmlFiles = if (sharedPrefsDir.isDirectory) {
                        sharedPrefsDir.listFiles { f -> f.isFile && f.name.startsWith("dsp_") && f.extension == "xml" }
                            ?.toList()
                            .orEmpty()
                    } else {
                        emptyList()
                    }
                    val parsedPrefs = SharedPrefsXmlImporter.parseXmlFiles(dspXmlFiles)

                    // Apply DSP prefs transactionally first so commit failures roll back without wiping profiles/files.
                    if (!dirty || parsedPrefs.isNotEmpty()) {
                        SharedPrefsXmlImporter.replaceDspPrefsTransactionally(
                            context,
                            parsedPrefs,
                            clearMissingNamespaces = !dirty,
                        )
                    }

                    // Clean restore
                    if(!dirty) {
                        // Remove profiles
                        File(context.applicationInfo.dataDir + "/files/profiles").deleteRecursively()

                        // Remove external files
                        context.getExternalFilesDir(null)
                            ?.absoluteFile
                            ?.listFiles()
                            ?.forEach { it.deleteRecursively() }
                    }

                    var enableDeviceProfiles = false
                    extractedEntries.forEach { file ->
                        if(file.isDirectory && file.name == "profiles") {
                            enableDeviceProfiles = true
                            file.copyRecursively(
                                File(context.applicationInfo.dataDir + "/files/profiles"),
                                true
                            )
                        }
                        else if(file.isDirectory && FileLibraryPreference.types.containsKey(file.name)) {
                            file.copyRecursively(File(context.getExternalFilesDir(null)!!.absolutePath + "/" + file.name), true)
                        }
                    }

                    context.broadcastPresetLoadEvent()
                    context.sendLocalBroadcast(Intent(Constants.ACTION_BACKUP_RESTORED))

                    if(enableDeviceProfiles)
                        preferences.set(R.string.key_device_profiles_enable, true)
                } finally {
                    targetFolder.deleteRecursively()
                }
            }
        }
    }

    companion object {
        private const val META_MIN_VERSION_CODE = "min_version_code"
        private const val META_FLAVOR = "flavor"
        private const val META_HAS_DEVICE_PROFILES = "has_device_profiles"
        const val META_IS_BACKUP = "is_backup"

        internal fun isKnownFile(name: String): Boolean {
            if (name.contains("..") || name.startsWith("/") || name.startsWith("\\") || name.contains("\\")) {
                return false
            }
            return (name.startsWith("shared_prefs/dsp_") && name.endsWith(".xml")) ||
                    name.startsWith("profiles/") ||
                    FileLibraryPreference.types.any {
                        name.startsWith("${it.key}/") && it.value.any { ext -> name.endsWith(ext, ignoreCase = true) }
                    }
        }

        fun getBackupFilename(): String {
            val date = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.getDefault()).format(Date())
            return "jamesdsp_backup_$date.tar.gz"
        }
    }
}
