package me.timschneeberger.rootlessjamesdsp.utils

import me.timschneeberger.rootlessjamesdsp.model.api.AeqSearchResult
import java.util.Locale

enum class AutoEqSortMode {
    BEST_RIG,
    ALPHABETICAL,
}

object AutoEqResultSorter {
    private val BK_5128_REGEX = Regex("""(?:^|\D)5128(?:\D|$)""")
    private val MODERN_GRAS_REGEX = Regex("""\bgras[\s-]*4[35]\w*|\bkb50\w*""")

    /**
     * Lower tier = newer / preferred measurement rig:
     * 0: Brüel & Kjær 5128 (and any B&K 5128 / 5128 variant)
     * 1: Modern GRAS 45 / GRAS 43 / KB50xx & oratory1990
     * 2: Rtings / Crinacle (ordered by API rank)
     * 3: Other sources
     * 4: Legacy Innerfidelity / HeadRoom
     */
    fun rigTier(source: String?): Int {
        val s = source?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (s.isEmpty()) return 3
        if (BK_5128_REGEX.containsMatchIn(s)) return 0
        if (s.contains("oratory1990") || s.contains("oratory 1990") || MODERN_GRAS_REGEX.containsMatchIn(s)) return 1
        if (s.contains("rtings") || s.contains("crinacle")) return 2
        if (s.contains("innerfidelity") || s.contains("headroom")) return 4
        return 3
    }

    val bestRigComparator: Comparator<AeqSearchResult> = compareBy<AeqSearchResult>(
        { rigTier(it.source) },
        { it.rank ?: Int.MAX_VALUE },
        { it.name.orEmpty().lowercase(Locale.ROOT) },
        { it.source.orEmpty().lowercase(Locale.ROOT) },
    )

    val alphabeticalComparator: Comparator<AeqSearchResult> = compareBy<AeqSearchResult>(
        { it.name.orEmpty().lowercase(Locale.ROOT) },
        { rigTier(it.source) },
        { it.rank ?: Int.MAX_VALUE },
        { it.source.orEmpty().lowercase(Locale.ROOT) },
    )

    fun sort(results: Array<AeqSearchResult>, mode: AutoEqSortMode): Array<AeqSearchResult> {
        val comparator = when (mode) {
            AutoEqSortMode.BEST_RIG -> bestRigComparator
            AutoEqSortMode.ALPHABETICAL -> alphabeticalComparator
        }
        return results.sortedWith(comparator).toTypedArray()
    }
}
