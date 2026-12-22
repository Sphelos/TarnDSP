package me.timschneeberger.rootlessjamesdsp.delegates

import android.app.Activity
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.model.preference.AppTheme
import me.timschneeberger.rootlessjamesdsp.utils.CustomThemeEngine
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

interface ThemingDelegate {
    fun applyAppTheme(activity: Activity)

    companion object {
        fun getThemeResIds(
            appTheme: AppTheme,
            isAmoled: Boolean,
            isMonoFont: Boolean = false,
            isHighClarity: Boolean = false,
            isReykFont: Boolean = false,
        ): List<Int> {
            val resIds = mutableListOf<Int>()
            resIds += when (appTheme) {
                AppTheme.SAILOR_TANGERINE -> R.style.Theme_RootlessJamesDSP_SailorTangerine
                AppTheme.SUMMERWOOD_WREATH -> R.style.Theme_RootlessJamesDSP_SummerwoodWreath
                AppTheme.WOODLAND_SAGE -> R.style.Theme_RootlessJamesDSP_WoodlandSage
                AppTheme.RIVER_DELTA -> R.style.Theme_RootlessJamesDSP_RiverDelta
                AppTheme.AMETHYST -> R.style.Theme_RootlessJamesDSP_Amethyst
                AppTheme.HYDRANGEA -> R.style.Theme_RootlessJamesDSP_Hydrangea
                AppTheme.HARBOUR_LOTUS -> R.style.Theme_RootlessJamesDSP_HarbourLotus
                AppTheme.CUSTOM -> R.style.Theme_RootlessJamesDSP_Custom
            }

            if (isAmoled) {
                resIds += R.style.ThemeOverlay_RootlessJamesDSP_Amoled
            }

            if (isHighClarity) {
                resIds += R.style.ThemeOverlay_RootlessJamesDSP_HighClarity
            } else if (isReykFont) {
                resIds += R.style.ThemeOverlay_RootlessJamesDSP_ReykFont
            } else if (isMonoFont) {
                resIds += R.style.ThemeOverlay_RootlessJamesDSP_MonoFont
            }

            return resIds
        }
    }
}

class ThemingDelegateImpl : ThemingDelegate, KoinComponent {
    private val preferences: Preferences.App by inject()

    override fun applyAppTheme(activity: Activity) {
        val isAmoled = preferences.get<Boolean>(R.string.key_appearance_pure_black)
        val hasCustomFont = preferences.get<Boolean>(R.string.key_appearance_custom_font_enabled)
        val isMonoFont = !hasCustomFont && preferences.get<Boolean>(R.string.key_appearance_mono_font)
        val isHighClarity = !hasCustomFont && preferences.get<Boolean>(R.string.key_appearance_high_clarity)
        val isReykFont = !hasCustomFont && preferences.get<Boolean>(R.string.key_appearance_reyk_font)
        var appTheme = AppTheme.fromNameSafe(preferences.get<String>(R.string.key_appearance_app_theme))
        if (appTheme == AppTheme.CUSTOM && !CustomThemeEngine.isSupported) {
            appTheme = AppTheme.SAILOR_TANGERINE
        }
        if (appTheme == AppTheme.CUSTOM) {
            CustomThemeEngine.applyToActivity(activity, preferences, isAmoled)
        }
        ThemingDelegate.getThemeResIds(appTheme, isAmoled, isMonoFont, isHighClarity, isReykFont)
            .forEach { activity.setTheme(it) }
    }
}
