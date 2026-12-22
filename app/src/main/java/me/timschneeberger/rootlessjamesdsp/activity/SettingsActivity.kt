package me.timschneeberger.rootlessjamesdsp.activity

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.FragmentManager
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.databinding.ActivitySettingsBinding
import me.timschneeberger.rootlessjamesdsp.fragment.settings.SettingsAboutFragment
import me.timschneeberger.rootlessjamesdsp.fragment.settings.SettingsAppearanceFragment
import me.timschneeberger.rootlessjamesdsp.fragment.settings.SettingsAudioFormatFragment
import me.timschneeberger.rootlessjamesdsp.fragment.settings.SettingsBackupFragment
import me.timschneeberger.rootlessjamesdsp.fragment.settings.SettingsFragment

class SettingsActivity : BaseActivity(),
    PreferenceFragmentCompat.OnPreferenceStartFragmentCallback {

    lateinit var backupLocationSelectLauncher: ActivityResultLauncher<Uri?>
    lateinit var backupSaveFileSelectLauncher: ActivityResultLauncher<String>
    lateinit var backupLoadFileSelectLauncher: ActivityResultLauncher<Array<String>>
    lateinit var selectiveBackupImportLauncher: ActivityResultLauncher<Array<String>>
    lateinit var singlePresetImportLauncher: ActivityResultLauncher<Array<String>>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val binding = ActivitySettingsBinding.inflate(layoutInflater)

        setContentView(binding.root)
        setSupportActionBar(binding.settingsToolbar)

        if (savedInstanceState == null) {
            val requestedScreen = intent.getStringExtra(EXTRA_UI_LAB_SCREEN)
            if (BuildConfig.UI_LAB && requestedScreen != null) {
                openUiLabScreen(requestedScreen)
            } else {
                val fragment = SettingsFragment.newInstance()
                @Suppress("DEPRECATION")
                fragment.setTargetFragment(null, 0)

                supportFragmentManager
                    .beginTransaction()
                    .replace(R.id.settings, fragment)
                    .commit()
            }
        }
        else {
            supportActionBar?.title = savedInstanceState.getString(PERSIST_TITLE)
        }

        supportFragmentManager.addOnBackStackChangedListener {
            if (supportFragmentManager.backStackEntryCount == 0) {
                supportActionBar?.title = getString(R.string.title_activity_settings)
            }
            else {
                supportActionBar?.title = supportFragmentManager.getBackStackEntryAt(supportFragmentManager.backStackEntryCount - 1).name
            }
        }

        backupLocationSelectLauncher = registerForActivityResult(
            ActivityResultContracts.OpenDocumentTree(),
            ::onBackupLocationSet
        )

        backupSaveFileSelectLauncher = registerForActivityResult(
            ActivityResultContracts.CreateDocument("application/*")
        ) {
            it ?: return@registerForActivityResult
            accessFragment<SettingsBackupFragment> {
                startManualBackup(it)
            }
        }

        backupLoadFileSelectLauncher = registerForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) {
            it ?: return@registerForActivityResult
            accessFragment<SettingsBackupFragment> {
                startManualRestore(it)
            }
        }

        selectiveBackupImportLauncher = registerForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) {
            it ?: return@registerForActivityResult
            accessFragment<SettingsBackupFragment> {
                startSelectiveBackupImport(it)
            }
        }

        singlePresetImportLauncher = registerForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) {
            it ?: return@registerForActivityResult
            accessFragment<SettingsBackupFragment> {
                startSinglePresetImport(it)
            }
        }

        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.settingsToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (BuildConfig.UI_LAB) {
            intent.getStringExtra(EXTRA_UI_LAB_SCREEN)?.let(::openUiLabScreen)
        }
    }

    fun openUiLabScreen(screen: String) {
        if (!BuildConfig.UI_LAB) return
        val destination = when (screen) {
            "appearance" -> SettingsAppearanceFragment() to getString(R.string.appearance_title)
            "audio_format" -> SettingsAudioFormatFragment() to getString(R.string.audio_format_header)
            "about" -> SettingsAboutFragment() to ""
            else -> SettingsFragment.newInstance() to getString(R.string.title_activity_settings)
        }
        supportFragmentManager.popBackStackImmediate(null, FragmentManager.POP_BACK_STACK_INCLUSIVE)
        supportFragmentManager.beginTransaction()
            .replace(R.id.settings, destination.first)
            .commitAllowingStateLoss()
        supportActionBar?.title = destination.second
    }

    private inline fun<reified T> accessFragment(onAccess: T.() -> Unit) {
        val fragment = supportFragmentManager.findFragmentById(R.id.settings)
        if(fragment is T)
            onAccess(fragment)
    }

    private fun onBackupLocationSet(uri: Uri?) {
        accessFragment<SettingsBackupFragment> {
            if (uri != null) {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                prefsApp.set(R.string.key_backup_location, uri.toString())
                updateSummaries()
            } else {
                resetFrequencyIfLocationUnset()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(PERSIST_TITLE, supportActionBar?.title.toString())
        super.onSaveInstanceState(outState)
    }

     override fun onPreferenceStartFragment(caller: PreferenceFragmentCompat, pref: Preference): Boolean {
        // Instantiate the new Fragment
        val args = pref.extras
        val fragment = pref.fragment?.let {
            supportFragmentManager.fragmentFactory.instantiate(
                classLoader,
                it)
        }
        fragment ?: return false

        fragment.arguments = args
        @Suppress("DEPRECATION")
        fragment.setTargetFragment(caller, 0)

        // Set the action bar title; the about page doesn't need one
        val title = if(fragment is SettingsAboutFragment)
            ""
        else
            pref.title.toString()

        // Replace the existing Fragment with the new Fragment
        supportFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .replace(R.id.settings, fragment)
            .addToBackStack(title)
            .commit()
        return true
    }

    companion object {
        const val EXTRA_UI_LAB_SCREEN = "ui_lab_screen"
        private const val PERSIST_TITLE = "title"
    }
}

