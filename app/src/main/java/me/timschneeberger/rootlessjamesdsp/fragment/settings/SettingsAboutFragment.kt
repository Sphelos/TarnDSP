package me.timschneeberger.rootlessjamesdsp.fragment.settings

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.flavor.UpdateManager
import me.timschneeberger.rootlessjamesdsp.model.Translator
import me.timschneeberger.rootlessjamesdsp.utils.FeedbackManager
import me.timschneeberger.rootlessjamesdsp.utils.Result
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import org.koin.android.ext.android.inject
import java.util.Locale


class SettingsAboutFragment : SettingsBaseFragment() {

    private val updateManager: UpdateManager by inject()

    private val version by lazy { findPreference<Preference>(getString(R.string.key_credits_version)) }
    private val buildInfo by lazy { findPreference<Preference>(getString(R.string.key_credits_build_info)) }
    private val selfCheckUpdates by lazy { findPreference<Preference>(getString(R.string.key_credits_check_update)) }
    private val translatorsGroup by lazy { findPreference<PreferenceGroup>(getString(R.string.key_translators)) }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.app_about_preferences, rootKey)

        version?.summary = BuildConfig.VERSION_NAME
        buildInfo?.isVisible = BuildConfig.DEBUG || BuildConfig.PREVIEW
        val type = if(BuildConfig.PREVIEW)
            "Preview"
        else if(BuildConfig.DEBUG)
            "Debug"
        else
            "Release"

        buildInfo?.summary = "$type build (${BuildConfig.FLAVOR_dependencies}) @${BuildConfig.COMMIT_SHA} (compiled at ${BuildConfig.BUILD_TIME})"

        val hasGithubUpdater = isRootless() && BuildConfig.GITHUB_UPDATE_REPO.isNotBlank()
        selfCheckUpdates?.isVisible = isRootless()
        if (hasGithubUpdater) {
            selfCheckUpdates?.title = getString(R.string.credits_project_updates_and_changelog)
            selfCheckUpdates?.summary = getString(
                R.string.credits_project_updates_and_changelog_summary,
                BuildConfig.GITHUB_UPDATE_REPO
            )
            selfCheckUpdates?.setOnPreferenceClickListener {
                updateManager.showChangelogDialog(requireActivity())
                true
            }
        } else {
            selfCheckUpdates?.summary = getString(R.string.credits_project_check_update_summary)
            selfCheckUpdates?.setOnPreferenceClickListener {
                checkForUpdates()
                true
            }
        }

        findPreference<Preference>(getString(R.string.key_credits_feedback))?.setOnPreferenceClickListener {
            FeedbackManager.showFeedbackDialog(requireActivity())
            true
        }

        Translator.readLanguageMap(requireContext()).forEach { (cc, tls) ->
            translatorsGroup?.addPreference(Preference(requireContext()).apply {
                val language = Locale.forLanguageTag(cc).getDisplayLanguage(requireContext().resources.configuration.locales[0])
                val region = Locale.forLanguageTag(cc).getDisplayCountry(requireContext().resources.configuration.locales[0])

                isIconSpaceReserved = false
                title = if(region.isNullOrBlank()) language else "$language ($region)"
                summary = tls.joinToString(", ") { it.name }

                setOnPreferenceClickListener {
                    if(tls.size == 1)
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://crowdin.com/profile/${tls[0].username}")))
                    else {
                        this@SettingsAboutFragment.context?.let { ctx ->
                            MaterialAlertDialogBuilder(ctx)
                                .setItems(tls.map { it.name }.toTypedArray()) { dialogInterface, i ->
                                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://crowdin.com/profile/${tls[i].username}")))
                                    dialogInterface.dismiss()
                                }
                                .setTitle(title)
                                .setNegativeButton(getString(android.R.string.cancel)){ _, _ -> }
                                .create()
                                .show()
                        }
                    }
                    true
                }
            })
        }
    }

    private fun checkForUpdates() {
        if (!isRootless())
            return

        if (BuildConfig.GITHUB_UPDATE_REPO.isBlank()) {
            context?.toast(getString(R.string.self_update_repo_not_configured))
            return
        }

        if (view == null) return
        context?.toast(getString(R.string.self_update_checking), false)
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            updateManager.isUpdateAvailable().collect {
                when (it) {
                    is Result.Success -> {
                        withContext(Dispatchers.Main) {
                            if (!isAdded) return@withContext
                            if (it.data)
                                updateManager.installUpdate(requireActivity())
                            else
                                context?.toast(getString(R.string.self_update_no_updates))
                        }
                    }
                    is Result.Error -> {
                        withContext(Dispatchers.Main) {
                            if (!isAdded) return@withContext
                            context?.toast(
                                getString(
                                    R.string.self_update_check_failed,
                                    it.exception?.localizedMessage ?: getString(R.string.unknown_error)
                                )
                            )
                        }
                    }
                    else -> {}
                }
            }
        }
    }

    companion object {
        fun newInstance(): SettingsAboutFragment {
            return SettingsAboutFragment()
        }
    }
}
