package me.timschneeberger.rootlessjamesdsp.fragment.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import androidx.preference.ListPreference
import androidx.preference.Preference
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.hippo.unifile.UniFile
import kotlinx.coroutines.launch
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.SettingsActivity
import me.timschneeberger.rootlessjamesdsp.backup.BackupCreatorJob
import me.timschneeberger.rootlessjamesdsp.backup.BackupManager
import me.timschneeberger.rootlessjamesdsp.backup.BackupRestoreService
import me.timschneeberger.rootlessjamesdsp.backup.LegacyImportManager
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.android.ext.android.inject
import timber.log.Timber

class SettingsBackupFragment : SettingsBaseFragment() {

    private val importOther by lazy { findPreference<Preference>(getString(R.string.key_backup_import_other)) }
    private val create by lazy { findPreference<Preference>(getString(R.string.key_backup_create)) }
    private val restore by lazy { findPreference<Preference>(getString(R.string.key_backup_restore)) }
    private val frequency by lazy { findPreference<ListPreference>(getString(R.string.key_backup_frequency)) }
    private val location by lazy { findPreference<Preference>(getString(R.string.key_backup_location)) }

    private val preferences: Preferences.App by inject()

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = Constants.PREF_APP
        setPreferencesFromResource(R.xml.app_backup_preferences, rootKey)

        if(!hasStoragePermissions()) {
            preferences.reset<String>(R.string.key_backup_location, false)
            resetFrequencyIfLocationUnset()
        }

        updateSummaries()
        updateDetectedInstallsSummary()

        importOther?.setOnPreferenceClickListener {
            showImportSourceMenu()
            true
        }

        create?.setOnPreferenceClickListener {
            if (!BackupCreatorJob.isManualJobRunning(requireContext())) {
                openSaveFileSelection()
            } else {
                requireContext().toast(R.string.backup_in_progress)
            }
            true
        }

        restore?.setOnPreferenceClickListener {
            openLoadFileSelection()
            true
        }

        frequency?.setOnPreferenceChangeListener { _, newValue ->
            val interval = (newValue as String).toInt()
            BackupCreatorJob.setupTask(requireContext(), interval)

            if(preferences.get<String>(R.string.key_backup_location).isBlank()
                && (newValue.toString().toIntOrNull() ?: 0) > 0) {
                openLocationSelection()
            }
            true
        }

        location?.setOnPreferenceClickListener {
            openLocationSelection()
            true
        }
    }

    private fun openLocationSelection() {
        try {
            requireContext().toast(getString(R.string.backup_select_location), true)
            (requireActivity() as SettingsActivity).backupLocationSelectLauncher.launch(null)
        }
        catch(ex: ActivityNotFoundException) {
            requireContext().toast(getString(R.string.no_activity_found))
        }
    }

    private fun openSaveFileSelection() {
        try {
            (requireActivity() as SettingsActivity).backupSaveFileSelectLauncher.launch(BackupManager.getBackupFilename())
        }
        catch(ex: ActivityNotFoundException) {
            requireContext().toast(getString(R.string.no_activity_found))
        }
    }

    private fun openLoadFileSelection() {
        try {
            (requireActivity() as SettingsActivity).backupLoadFileSelectLauncher.launch(
                arrayOf("application/tar+gzip", "application/gzip", "application/x-gzip", "application/octet-stream", "*/*")
            )
        }
        catch(ex: ActivityNotFoundException) {
            requireContext().toast(getString(R.string.no_activity_found))
        }
    }

    fun resetFrequencyIfLocationUnset() {
        if(preferences.get<String>(R.string.key_backup_location).isBlank()) {
            preferences.reset<String>(R.string.key_backup_frequency)
            frequency?.value = preferences.getDefault<String>(R.string.key_backup_frequency)
        }
    }

    private fun hasStoragePermissions(): Boolean {
        requireContext().contentResolver.persistedUriPermissions.forEach {
            if(it.uri == preferences.get<String>(R.string.key_backup_location).toUri() && it.isWritePermission)
                return true
        }

        return false
    }

    fun startManualBackup(uri: Uri) {
        requireContext().contentResolver.takePersistableUriPermission(uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        BackupCreatorJob.startNow(requireActivity(), uri)
    }

    fun startManualRestore(uri: Uri) {
        MaterialAlertDialogBuilder(requireContext())
            .setItems(
                arrayOf(
                    getString(R.string.backup_restore_mode_clean),
                    getString(R.string.backup_restore_mode_dirty)
                )
            ) { dialogInterface, i ->
                BackupRestoreService.start(requireActivity(), uri, i == 1)
                dialogInterface.dismiss()
            }
            .setTitle(R.string.backup_restore_mode_title)
            .setNegativeButton(getString(android.R.string.cancel)){ _, _ -> }
            .create()
            .show()
    }

    private fun updateDetectedInstallsSummary() {
        val detected = LegacyImportManager.detectOtherInstalls(requireContext())
        importOther?.summary = if (detected.isNotEmpty()) {
            getString(
                R.string.backup_import_other_summary_detected,
                detected.joinToString(", ") { it.label }
            )
        } else {
            getString(R.string.backup_import_other_summary_none)
        }
    }

    private fun showImportSourceMenu() {
        val ctx = requireContext()
        val detected = LegacyImportManager.detectOtherInstalls(ctx)
        val shizukuReady = LegacyImportManager.isShizukuReady()

        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        for (install in detected) {
            val label = if (shizukuReady) {
                getString(R.string.backup_import_direct_option, install.label)
            } else {
                getString(R.string.backup_import_direct_no_shizuku, install.label)
            }
            labels.add(label)
            actions.add {
                if (!LegacyImportManager.isShizukuReady()) {
                    ctx.showAlert(R.string.backup_import_other, R.string.backup_import_shizuku_needed)
                } else {
                    startDirectShizukuImport(install)
                }
            }
        }

        labels.add(getString(R.string.backup_import_backup_selective))
        actions.add {
            try {
                (requireActivity() as SettingsActivity).selectiveBackupImportLauncher.launch(
                    arrayOf("application/tar+gzip", "application/gzip", "application/octet-stream", "*/*")
                )
            } catch (_: ActivityNotFoundException) {
                ctx.toast(getString(R.string.no_activity_found))
            }
        }

        labels.add(getString(R.string.backup_import_single_preset))
        actions.add {
            try {
                (requireActivity() as SettingsActivity).singlePresetImportLauncher.launch(
                    arrayOf("application/x-tar", "application/octet-stream", "*/*")
                )
            } catch (_: ActivityNotFoundException) {
                ctx.toast(getString(R.string.no_activity_found))
            }
        }

        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.backup_import_choose_source)
            .setItems(labels.toTypedArray()) { dialog, which ->
                dialog.dismiss()
                actions.getOrNull(which)?.invoke()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun startDirectShizukuImport(install: LegacyImportManager.DetectedInstall) {
        val ctx = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val items = LegacyImportManager.listDirectImportItems(ctx, install.packageName)
                if (items.isEmpty()) {
                    ctx.toast(R.string.backup_import_empty)
                    return@launch
                }
                showMultiSelectImportDialog(
                    title = "${install.label} — ${getString(R.string.backup_import_pick_items)}",
                    items = items,
                    onConfirm = { selected ->
                        viewLifecycleOwner.lifecycleScope.launch {
                            try {
                                val count = LegacyImportManager.copyDirectImportItems(
                                    ctx,
                                    install.packageName,
                                    selected.map { it.key }
                                )
                                ctx.toast(getString(R.string.backup_import_done, count))
                            } catch (ex: Exception) {
                                Timber.e(ex, "Direct Shizuku import failed")
                                ctx.toast(ex.message ?: getString(R.string.backup_restore_error))
                            }
                        }
                    }
                )
            } catch (ex: Exception) {
                Timber.e(ex, "Direct Shizuku scan failed")
                ctx.toast(ex.message ?: getString(R.string.backup_restore_error))
            }
        }
    }

    fun startSelectiveBackupImport(uri: Uri) {
        val ctx = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val inspected = LegacyImportManager.inspectBackupArchive(ctx, uri)
                if (inspected.items.isEmpty()) {
                    inspected.tempDir.deleteRecursively()
                    ctx.toast(R.string.backup_import_empty)
                    return@launch
                }
                showMultiSelectImportDialog(
                    title = getString(R.string.backup_import_pick_items),
                    items = inspected.items,
                    onCancel = { inspected.tempDir.deleteRecursively() },
                    onConfirm = { selected ->
                        viewLifecycleOwner.lifecycleScope.launch {
                            try {
                                val count = LegacyImportManager.applySelectiveBackup(
                                    ctx,
                                    inspected.tempDir,
                                    selected.map { it.key }.toSet()
                                )
                                ctx.toast(getString(R.string.backup_import_done, count))
                            } catch (ex: Exception) {
                                Timber.e(ex, "Selective backup import failed")
                                ctx.toast(ex.message ?: getString(R.string.backup_restore_error))
                            }
                        }
                    }
                )
            } catch (ex: Exception) {
                Timber.e(ex, "Backup inspection failed")
                ctx.toast(ex.message ?: getString(R.string.backup_restore_error))
            }
        }
    }

    fun startSinglePresetImport(uri: Uri) {
        val ctx = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val presetName = LegacyImportManager.importSinglePreset(ctx, uri)
                ctx.toast(getString(R.string.intent_import_success, presetName))
            } catch (ex: Exception) {
                Timber.e(ex, "Single preset import failed")
                ctx.toast(ex.message ?: getString(R.string.backup_restore_error))
            }
        }
    }

    private fun showMultiSelectImportDialog(
        title: String,
        items: List<LegacyImportManager.SelectableImportItem>,
        onCancel: (() -> Unit)? = null,
        onConfirm: (List<LegacyImportManager.SelectableImportItem>) -> Unit,
    ) {
        val labels = items.map { it.displayLabel }.toTypedArray()
        val checked = items.map { it.defaultChecked }.toBooleanArray()

        MaterialAlertDialogBuilder(requireContext())
            .setTitle(title)
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton(R.string.backup_import_button) { dialog, _ ->
                dialog.dismiss()
                val selected = items.filterIndexed { idx, _ -> checked[idx] }
                if (selected.isEmpty()) {
                    onCancel?.invoke()
                } else {
                    onConfirm(selected)
                }
            }
            .setNegativeButton(android.R.string.cancel) { dialog, _ ->
                dialog.dismiss()
                onCancel?.invoke()
            }
            .setOnCancelListener {
                onCancel?.invoke()
            }
            .show()
    }

    fun updateSummaries() {
        val current = preferences.get<String>(R.string.key_backup_location)
        location?.summary = if(current.isBlank()) getString(R.string.value_not_set)
            else UniFile.fromUri(context, current.toUri()).filePath + "/automatic"
    }

    companion object {
        fun newInstance(): SettingsBackupFragment {
            return SettingsBackupFragment()
        }
    }
}