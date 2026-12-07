package me.timschneeberger.rootlessjamesdsp.fragment.settings

import android.content.SharedPreferences
import android.os.Bundle
import androidx.preference.ListPreference
import androidx.preference.Preference
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.model.preference.AppTheme
import me.timschneeberger.rootlessjamesdsp.model.preference.ThemeMode
import me.timschneeberger.rootlessjamesdsp.preference.TexturesPreference
import me.timschneeberger.rootlessjamesdsp.preference.ThemesPreference
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.CustomThemeDialog
import me.timschneeberger.rootlessjamesdsp.utils.CustomThemeEngine
import me.timschneeberger.rootlessjamesdsp.utils.SurfaceTextureEngine

class SettingsAppearanceFragment : SettingsBaseFragment(),
    SharedPreferences.OnSharedPreferenceChangeListener {

    private val themeMode by lazy { findPreference<ListPreference>(getString(R.string.key_appearance_theme_mode)) }
    private val amoledMode by lazy { findPreference<Preference>(getString(R.string.key_appearance_pure_black)) }
    private val appTheme by lazy { findPreference<ThemesPreference>(getString(R.string.key_appearance_app_theme)) }
    private val customEdit by lazy { findPreference<Preference>(getString(R.string.key_appearance_custom_edit)) }
    private val bgTexture by lazy { findPreference<TexturesPreference>(getString(R.string.key_appearance_bg_texture)) }
    private val bgTextureIntensity by lazy { findPreference<ListPreference>(getString(R.string.key_appearance_bg_texture_intensity)) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefsApp.registerOnSharedPreferenceChangeListener(this)
    }

    override fun onDestroy() {
        prefsApp.unregisterOnSharedPreferenceChangeListener(this)
        super.onDestroy()
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (!isAdded) return
        if (key == getString(R.string.key_appearance_bg_texture) ||
            key == getString(R.string.key_appearance_bg_texture_intensity)
        ) {
            updateTextureIntensityVisibility(prefsApp.get<String>(R.string.key_appearance_bg_texture))
            bgTexture?.refreshPreviews()
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = Constants.PREF_APP
        setPreferencesFromResource(R.xml.app_appearance_preferences, rootKey)

        appTheme?.entries = AppTheme.values().filter {
            it != AppTheme.CUSTOM || CustomThemeEngine.isSupported
        }
        bgTexture?.styles = SurfaceTextureEngine.Style.values().toList()
        customEdit?.isVisible = CustomThemeEngine.isSupported

        customEdit?.setOnPreferenceClickListener {
            CustomThemeDialog.show(requireContext(), prefsApp) {
                updateCustomPaletteSummary()
                bgTexture?.refreshPreviews()
            }
            true
        }

        themeMode?.setOnPreferenceChangeListener { _, _ ->
            updateViewStates()
            true
        }
        bgTexture?.setOnPreferenceChangeListener { _, newValue ->
            updateTextureIntensityVisibility(newValue as? String)
            true
        }
        bgTextureIntensity?.setOnPreferenceChangeListener { _, _ ->
            view?.post { bgTexture?.refreshPreviews() }
            true
        }

        updateViewStates()
        updateCustomPaletteSummary()
        updateTextureIntensityVisibility(bgTexture?.value)

        savedInstanceState?.let {
            appTheme?.lastScrollPosition = it.getInt(STATE_THEMES_SCROLL_POSITION, 0)
            bgTexture?.lastScrollPosition = it.getInt(STATE_TEXTURES_SCROLL_POSITION, 0)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        appTheme?.let {
            outState.putInt(STATE_THEMES_SCROLL_POSITION, it.lastScrollPosition ?: 0)
        }
        bgTexture?.let {
            outState.putInt(STATE_TEXTURES_SCROLL_POSITION, it.lastScrollPosition ?: 0)
        }
        super.onSaveInstanceState(outState)
    }

    private fun updateViewStates() {
        amoledMode?.isVisible = themeMode?.value?.toIntOrNull()?.let { ThemeMode.fromInt(it) } != ThemeMode.Light
    }

    private fun updateTextureIntensityVisibility(styleVal: String?) {
        bgTextureIntensity?.isVisible = SurfaceTextureEngine.Style.fromPref(styleVal) != SurfaceTextureEngine.Style.NONE
    }

    private fun updateCustomPaletteSummary() {
        val p = CustomThemeEngine.currentPalette(prefsApp)
        val savedCount = CustomThemeEngine.loadSavedPresets(prefsApp).size
        val extra = if (savedCount > 0) " • $savedCount saved" else ""
        customEdit?.summary = "${p.accentHex} · ${p.secondaryHex} · ${p.canvasHex}$extra"
    }

    companion object {
        private const val STATE_THEMES_SCROLL_POSITION = "stateThemesScrollPosition"
        private const val STATE_TEXTURES_SCROLL_POSITION = "stateTexturesScrollPosition"

        fun newInstance(): SettingsAppearanceFragment {
            return SettingsAppearanceFragment()
        }
    }
}
