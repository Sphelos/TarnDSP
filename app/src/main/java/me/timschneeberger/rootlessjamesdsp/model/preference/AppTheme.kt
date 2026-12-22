package me.timschneeberger.rootlessjamesdsp.model.preference

import me.timschneeberger.rootlessjamesdsp.R

enum class AppTheme(val titleResId: Int) {
    SAILOR_TANGERINE(R.string.theme_sailor_tangerine),
    SUMMERWOOD_WREATH(R.string.theme_summerwood_wreath),
    WOODLAND_SAGE(R.string.theme_woodland_sage),
    RIVER_DELTA(R.string.theme_river_delta),
    AMETHYST(R.string.theme_amethyst),
    HYDRANGEA(R.string.theme_hydrangea),
    HARBOUR_LOTUS(R.string.theme_harbour_lotus),
    CUSTOM(R.string.theme_custom);

    companion object {
        fun fromInt(titleResId: Int) = values().firstOrNull { it.titleResId == titleResId } ?: SAILOR_TANGERINE
        fun fromNameSafe(name: String?): AppTheme =
            runCatching { valueOf(name ?: "") }.getOrDefault(SAILOR_TANGERINE)
    }
}
