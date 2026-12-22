package me.timschneeberger.rootlessjamesdsp.fragment.settings

import android.content.SharedPreferences
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.TwoStatePreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.model.preference.AppTheme
import me.timschneeberger.rootlessjamesdsp.model.preference.ThemeMode
import me.timschneeberger.rootlessjamesdsp.preference.TexturesPreference
import me.timschneeberger.rootlessjamesdsp.preference.ThemesPreference
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.CustomFontManager
import me.timschneeberger.rootlessjamesdsp.utils.CustomThemeDialog
import me.timschneeberger.rootlessjamesdsp.utils.CustomThemeEngine
import me.timschneeberger.rootlessjamesdsp.utils.SurfaceTextureEngine
import me.timschneeberger.rootlessjamesdsp.utils.TextureSeedDialog
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast

class SettingsAppearanceFragment : SettingsBaseFragment(),
    SharedPreferences.OnSharedPreferenceChangeListener {

    private val themeMode by lazy { findPreference<ListPreference>(getString(R.string.key_appearance_theme_mode)) }
    private val amoledMode by lazy { findPreference<Preference>(getString(R.string.key_appearance_pure_black)) }
    private val appTheme by lazy { findPreference<ThemesPreference>(getString(R.string.key_appearance_app_theme)) }
    private val highClarity by lazy { findPreference<Preference>(getString(R.string.key_appearance_high_clarity)) }
    private val reykFont by lazy { findPreference<Preference>(getString(R.string.key_appearance_reyk_font)) }
    private val monoFont by lazy { findPreference<Preference>(getString(R.string.key_appearance_mono_font)) }
    private val customFontImport by lazy { findPreference<Preference>(getString(R.string.key_appearance_custom_font_import)) }
    private val customFontReset by lazy { findPreference<Preference>(getString(R.string.key_appearance_custom_font_reset)) }
    private val customEdit by lazy { findPreference<Preference>(getString(R.string.key_appearance_custom_edit)) }
    private val bgTexture by lazy { findPreference<TexturesPreference>(getString(R.string.key_appearance_bg_texture)) }
    private val bgTextureIntensity by lazy { findPreference<ListPreference>(getString(R.string.key_appearance_bg_texture_intensity)) }
    private val bgTextureSeedAction by lazy { findPreference<Preference>(getString(R.string.key_appearance_bg_texture_seed_action)) }
    private val bgTextureRandomizeOpen by lazy { findPreference<Preference>(getString(R.string.key_appearance_bg_texture_randomize_on_open)) }

    private val customFontPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val ctx = context?.applicationContext ?: return@registerForActivityResult
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                CustomFontManager.importFromUri(ctx, prefsApp, uri)
            }
            if (!isAdded) return@launch
            when (result) {
                is CustomFontManager.ImportResult.Success -> {
                    ctx.toast(getString(R.string.custom_font_imported_toast, result.displayName), false)
                    updateCustomFontUi()
                }
                is CustomFontManager.ImportResult.Error -> {
                    ctx.toast(result.messageRes, false)
                }
            }
        }
    }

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
        if (key == getString(R.string.key_appearance_high_clarity) &&
            prefsApp.get<Boolean>(R.string.key_appearance_high_clarity)
        ) {
            if (prefsApp.get<Boolean>(R.string.key_appearance_reyk_font)) {
                prefsApp.set(R.string.key_appearance_reyk_font, false)
            }
            if (prefsApp.get<Boolean>(R.string.key_appearance_mono_font)) {
                prefsApp.set(R.string.key_appearance_mono_font, false)
            }
            if (prefsApp.get<Boolean>(R.string.key_appearance_custom_font_enabled)) {
                CustomFontManager.clearCustomFont(requireContext(), prefsApp)
            }
            (reykFont as? TwoStatePreference)?.let { if (it.isChecked) it.isChecked = false }
            (monoFont as? TwoStatePreference)?.let { if (it.isChecked) it.isChecked = false }
            updateCustomFontUi()
        } else if (key == getString(R.string.key_appearance_reyk_font) &&
            prefsApp.get<Boolean>(R.string.key_appearance_reyk_font)
        ) {
            if (prefsApp.get<Boolean>(R.string.key_appearance_high_clarity)) {
                prefsApp.set(R.string.key_appearance_high_clarity, false)
            }
            if (prefsApp.get<Boolean>(R.string.key_appearance_mono_font)) {
                prefsApp.set(R.string.key_appearance_mono_font, false)
            }
            if (prefsApp.get<Boolean>(R.string.key_appearance_custom_font_enabled)) {
                CustomFontManager.clearCustomFont(requireContext(), prefsApp)
            }
            (highClarity as? TwoStatePreference)?.let { if (it.isChecked) it.isChecked = false }
            (monoFont as? TwoStatePreference)?.let { if (it.isChecked) it.isChecked = false }
            updateCustomFontUi()
        } else if (key == getString(R.string.key_appearance_mono_font) &&
            prefsApp.get<Boolean>(R.string.key_appearance_mono_font)
        ) {
            if (prefsApp.get<Boolean>(R.string.key_appearance_high_clarity)) {
                prefsApp.set(R.string.key_appearance_high_clarity, false)
            }
            if (prefsApp.get<Boolean>(R.string.key_appearance_reyk_font)) {
                prefsApp.set(R.string.key_appearance_reyk_font, false)
            }
            if (prefsApp.get<Boolean>(R.string.key_appearance_custom_font_enabled)) {
                CustomFontManager.clearCustomFont(requireContext(), prefsApp)
            }
            (highClarity as? TwoStatePreference)?.let { if (it.isChecked) it.isChecked = false }
            (reykFont as? TwoStatePreference)?.let { if (it.isChecked) it.isChecked = false }
            updateCustomFontUi()
        } else if (key == getString(R.string.key_appearance_custom_font_enabled) ||
            key == getString(R.string.key_appearance_custom_font_name)
        ) {
            if (prefsApp.get<Boolean>(R.string.key_appearance_custom_font_enabled)) {
                (highClarity as? TwoStatePreference)?.let { if (it.isChecked) it.isChecked = false }
                (reykFont as? TwoStatePreference)?.let { if (it.isChecked) it.isChecked = false }
                (monoFont as? TwoStatePreference)?.let { if (it.isChecked) it.isChecked = false }
            }
            updateCustomFontUi()
        }
        if (key == getString(R.string.key_custom_theme_saved_presets) ||
            key == getString(R.string.key_custom_theme_accent) ||
            key == getString(R.string.key_custom_theme_secondary) ||
            key == getString(R.string.key_custom_theme_canvas)
        ) {
            updateCustomPaletteSummary()
        }
        if (key == getString(R.string.key_appearance_bg_texture) ||
            key == getString(R.string.key_appearance_bg_texture_intensity) ||
            key == getString(R.string.key_appearance_bg_texture_seed) ||
            key == getString(R.string.key_appearance_bg_texture_saved_seeds)
        ) {
            updateTextureIntensityVisibility(prefsApp.get<String>(R.string.key_appearance_bg_texture))
            updateTextureSeedSummary()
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
        bgTextureSeedAction?.setOnPreferenceClickListener {
            TextureSeedDialog.show(requireContext(), prefsApp) {
                updateTextureSeedSummary()
                bgTexture?.refreshPreviews()
            }
            true
        }
        highClarity?.setOnPreferenceChangeListener { _, newValue ->
            if (newValue == true) {
                prefsApp.set(R.string.key_appearance_reyk_font, false)
                prefsApp.set(R.string.key_appearance_mono_font, false)
                if (prefsApp.get<Boolean>(R.string.key_appearance_custom_font_enabled)) {
                    CustomFontManager.clearCustomFont(requireContext(), prefsApp)
                }
            }
            true
        }
        reykFont?.setOnPreferenceChangeListener { _, newValue ->
            if (newValue == true) {
                prefsApp.set(R.string.key_appearance_high_clarity, false)
                prefsApp.set(R.string.key_appearance_mono_font, false)
                if (prefsApp.get<Boolean>(R.string.key_appearance_custom_font_enabled)) {
                    CustomFontManager.clearCustomFont(requireContext(), prefsApp)
                }
            }
            true
        }
        monoFont?.setOnPreferenceChangeListener { _, newValue ->
            if (newValue == true) {
                prefsApp.set(R.string.key_appearance_high_clarity, false)
                prefsApp.set(R.string.key_appearance_reyk_font, false)
                if (prefsApp.get<Boolean>(R.string.key_appearance_custom_font_enabled)) {
                    CustomFontManager.clearCustomFont(requireContext(), prefsApp)
                }
            }
            true
        }
        customFontImport?.setOnPreferenceClickListener {
            customFontPickerLauncher.launch(arrayOf("*/*"))
            true
        }
        customFontReset?.setOnPreferenceClickListener {
            CustomFontManager.clearCustomFont(requireContext(), prefsApp)
            prefsApp.set(R.string.key_appearance_high_clarity, false)
            prefsApp.set(R.string.key_appearance_reyk_font, false)
            prefsApp.set(R.string.key_appearance_mono_font, false)
            (highClarity as? TwoStatePreference)?.isChecked = false
            (reykFont as? TwoStatePreference)?.isChecked = false
            (monoFont as? TwoStatePreference)?.isChecked = false
            updateCustomFontUi()
            context?.toast(R.string.custom_font_reset_toast, false)
            true
        }

        updateViewStates()
        updateCustomFontUi()
        updateCustomPaletteSummary()
        updateTextureIntensityVisibility(bgTexture?.value)
        updateTextureSeedSummary()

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

    private fun updateCustomFontUi() {
        val ctx = context ?: return
        val active = CustomFontManager.hasActiveCustomFont(ctx, prefsApp)
        if (active) {
            val name = CustomFontManager.getDisplayName(prefsApp).ifBlank { getString(R.string.appearance_custom_font_active_fallback) }
            customFontImport?.summary = getString(R.string.appearance_custom_font_summary_active, name)
        } else {
            customFontImport?.summary = getString(R.string.appearance_custom_font_summary_idle)
        }
        customFontReset?.isVisible = active
    }

    private fun updateTextureIntensityVisibility(styleVal: String?) {
        val visible = SurfaceTextureEngine.Style.fromPref(styleVal) != SurfaceTextureEngine.Style.NONE
        bgTextureIntensity?.isVisible = visible
        bgTextureSeedAction?.isVisible = visible
        bgTextureRandomizeOpen?.isVisible = visible
    }

    private fun updateTextureSeedSummary() {
        val seed = SurfaceTextureEngine.currentSeed(prefsApp)
        val savedCount = SurfaceTextureEngine.loadSavedSeeds(prefsApp).size
        val seedLabel = if (seed == 0) getString(R.string.bg_texture_seed_default_label) else "#$seed"
        val extra = if (savedCount > 0) " • $savedCount saved" else ""
        bgTextureSeedAction?.summary = "$seedLabel$extra"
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
