package me.timschneeberger.rootlessjamesdsp.utils

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.BaseActivity
import me.timschneeberger.rootlessjamesdsp.activity.MainActivity
import me.timschneeberger.rootlessjamesdsp.activity.SettingsActivity
import me.timschneeberger.rootlessjamesdsp.model.preference.AppTheme
import me.timschneeberger.rootlessjamesdsp.model.preference.ThemeMode
import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityAdvisor.OutputRouteType
import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityAdvisor.StabilitySampleReport
import me.timschneeberger.rootlessjamesdsp.utils.AudioStabilityAdvisor.UsageScenario
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import java.util.Locale

object UiLabBridge {
    const val ACTION_RELOAD = "com.sphelos.tarndsp.UI_LAB_RELOAD"

    fun register(activity: BaseActivity, preferences: Preferences.App): BroadcastReceiver? {
        if (!BuildConfig.UI_LAB) return null

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (!BuildConfig.UI_LAB || intent?.action != ACTION_RELOAD) return
                applyChanges(activity, preferences, intent)
            }
        }
        ContextCompat.registerReceiver(
            activity,
            receiver,
            IntentFilter(ACTION_RELOAD),
            ContextCompat.RECEIVER_EXPORTED,
        )
        return receiver
    }

    fun unregister(activity: BaseActivity, receiver: BroadcastReceiver) {
        if (!BuildConfig.UI_LAB) return
        runCatching { activity.unregisterReceiver(receiver) }
    }

    private fun applyChanges(activity: BaseActivity, preferences: Preferences.App, intent: Intent) {
        if (!BuildConfig.UI_LAB) return

        intent.getStringExtra("theme")?.let { name ->
            runCatching { AppTheme.valueOf(name.trim().uppercase(Locale.ROOT)) }
                .getOrNull()
                ?.let { preferences.set(R.string.key_appearance_app_theme, it.name) }
        }

        val requestedPreset = intent.getStringExtra("preset")
            ?.let(CustomThemeEngine::curatedPreset)
        if (requestedPreset != null) {
            CustomThemeEngine.saveActivePalette(
                preferences,
                requestedPreset.accentHex,
                requestedPreset.secondaryHex,
                requestedPreset.canvasHex,
            )
            preferences.set(R.string.key_appearance_app_theme, AppTheme.CUSTOM.name)
            if (requestedPreset.name == "Warm Paper" && !intent.hasExtra("mode")) {
                setThemeMode(preferences, ThemeMode.Light)
            }
        }

        val accent = intent.getStringExtra("accent")
        val secondary = intent.getStringExtra("secondary")
        val canvas = intent.getStringExtra("canvas")
        if (accent != null || secondary != null || canvas != null) {
            val current = CustomThemeEngine.currentPalette(preferences)
            CustomThemeEngine.saveActivePalette(
                preferences,
                normalizeHexOrKeep(accent, current.accentHex),
                normalizeHexOrKeep(secondary, current.secondaryHex),
                normalizeHexOrKeep(canvas, current.canvasHex),
            )
            preferences.set(R.string.key_appearance_app_theme, AppTheme.CUSTOM.name)
        }

        intent.getStringExtra("mode")?.let { modeName ->
            val mode = when (modeName.trim().lowercase(Locale.ROOT)) {
                "dark" -> ThemeMode.Dark
                "light" -> ThemeMode.Light
                "system" -> ThemeMode.FollowSystem
                else -> null
            }
            if (mode != null) setThemeMode(preferences, mode)
        }

        intent.booleanExtraOrNull("amoled")?.let {
            preferences.set(R.string.key_appearance_pure_black, it)
        }
        intent.booleanExtraOrNull("active_first")?.let {
            preferences.set(R.string.key_appearance_active_first_sort, it)
        }
        val highClarity = intent.booleanExtraOrNull("high_clarity")
        val monoFont = intent.booleanExtraOrNull("mono_font")
        if (highClarity != null) {
            preferences.set(R.string.key_appearance_high_clarity, highClarity)
            if (highClarity) preferences.set(R.string.key_appearance_mono_font, false)
        }
        if (monoFont != null && !(highClarity == true && monoFont)) {
            preferences.set(R.string.key_appearance_mono_font, monoFont)
            if (monoFont) preferences.set(R.string.key_appearance_high_clarity, false)
        }
        intent.getStringExtra("texture")?.let {
            preferences.set(R.string.key_appearance_bg_texture, it)
        }

        intent.getStringExtra("preview_verdict")?.let { name ->
            previewVerdict(activity, name)
        }
        intent.getStringExtra("open_screen")?.let { screen ->
            openScreen(activity, screen)
        }
    }

    private fun setThemeMode(preferences: Preferences.App, mode: ThemeMode) {
        preferences.set(R.string.key_appearance_theme_mode, mode.value.toString())
        AppCompatDelegate.setDefaultNightMode(
            when (mode) {
                ThemeMode.Light -> AppCompatDelegate.MODE_NIGHT_NO
                ThemeMode.Dark -> AppCompatDelegate.MODE_NIGHT_YES
                ThemeMode.FollowSystem -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        )
    }

    private fun normalizeHexOrKeep(value: String?, fallback: String): String {
        if (value == null) return fallback
        return runCatching {
            CustomThemeEngine.formatHex(android.graphics.Color.parseColor(
                value.trim().let { if (it.startsWith("#")) it else "#$it" }
            ))
        }.getOrDefault(fallback)
    }

    private fun Intent.booleanExtraOrNull(name: String): Boolean? =
        if (hasExtra(name)) getBooleanExtra(name, false) else null

    private fun openScreen(activity: BaseActivity, requested: String) {
        if (!BuildConfig.UI_LAB) return
        val screen = requested.trim().lowercase(Locale.ROOT)
        when (screen) {
            "main" -> activity.startActivity(
                Intent(activity, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
            "settings", "appearance", "audio_format", "about" -> {
                if (activity is SettingsActivity) {
                    activity.openUiLabScreen(screen)
                } else {
                    activity.startActivity(
                        Intent(activity, SettingsActivity::class.java)
                            .putExtra(SettingsActivity.EXTRA_UI_LAB_SCREEN, screen)
                            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    )
                }
            }
        }
    }

    private fun previewVerdict(activity: BaseActivity, requested: String) {
        if (!BuildConfig.UI_LAB || activity.isFinishing || activity.isDestroyed) return
        val report = previewReport(requested.trim().lowercase(Locale.ROOT)) ?: return
        val verdict = AudioStabilityAdvisor.evaluate(report)
        val message = buildString {
            append(verdict.body)
            verdict.tip?.takeIf { it.isNotBlank() }?.let {
                append("\n\n")
                append(it)
            }
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(verdict.headline)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun previewReport(name: String): StabilitySampleReport? {
        val defaults = StabilitySampleReport(
            scenario = UsageScenario.EVERYDAY_SCROLLING,
            route = OutputRouteType.WIRED_OR_USB,
            currentBufferSamples = 1024,
            sampleRate = 48000,
            durationSec = 30,
            activeBlocks = 9_600,
            silentBlocks = 200,
            underrunDelta = 0,
            p50LoadPct = 14f,
            p99LoadPct = 24f,
            maxLoadPct = 42f,
            convolverActive = false,
        )
        return when (name) {
            "insufficient" -> defaults.copy(activeBlocks = 4, silentBlocks = 9_796)
            "dropouts_gaming" -> defaults.copy(
                scenario = UsageScenario.GAMING_HEAVY,
                currentBufferSamples = 1024,
                underrunDelta = 3,
                p50LoadPct = 32f,
                p99LoadPct = 71f,
                maxLoadPct = 96f,
                convolverActive = true,
            )
            "dropouts_scroll" -> defaults.copy(
                currentBufferSamples = 512,
                underrunDelta = 1,
                p50LoadPct = 29f,
                p99LoadPct = 59f,
                maxLoadPct = 83f,
            )
            "tight_headroom" -> defaults.copy(
                p50LoadPct = 38f,
                p99LoadPct = 67f,
                maxLoadPct = 91f,
            )
            "bt_honest" -> defaults.copy(
                route = OutputRouteType.BLUETOOTH,
                p50LoadPct = 8f,
                p99LoadPct = 16f,
                maxLoadPct = 29f,
            )
            "wired_step_down" -> defaults.copy(
                currentBufferSamples = 4096,
                p50LoadPct = 7f,
                p99LoadPct = 14f,
                maxLoadPct = 28f,
            )
            "sweet_spot" -> defaults.copy(
                route = OutputRouteType.BLUETOOTH,
                currentBufferSamples = 2048,
                p50LoadPct = 9f,
                p99LoadPct = 17f,
                maxLoadPct = 31f,
            )
            else -> null
        }
    }
}
