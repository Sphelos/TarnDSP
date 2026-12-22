package me.timschneeberger.rootlessjamesdsp.utils

import me.timschneeberger.rootlessjamesdsp.model.api.AeqSearchResult
import org.junit.Assert.assertEquals
import org.junit.Test

class AutoEqResultSorterTest {
    @Test
    fun rigTierRanksKnownRigsInExpectedOrder() {
        assertEquals(0, AutoEqResultSorter.rigTier("Bruel & Kjaer 5128"))
        assertEquals(0, AutoEqResultSorter.rigTier("B&K 5128"))
        assertEquals(0, AutoEqResultSorter.rigTier("Headphones.com (5128)"))
        assertEquals(0, AutoEqResultSorter.rigTier("crinacle 5128"))
        assertEquals(1, AutoEqResultSorter.rigTier("GRAS 45BC"))
        assertEquals(1, AutoEqResultSorter.rigTier("GRAS 43AG-7"))
        assertEquals(1, AutoEqResultSorter.rigTier("KB5000"))
        assertEquals(1, AutoEqResultSorter.rigTier("oratory1990"))
        assertEquals(2, AutoEqResultSorter.rigTier("Rtings"))
        assertEquals(2, AutoEqResultSorter.rigTier("Crinacle"))
        assertEquals(3, AutoEqResultSorter.rigTier("SomeNewSource"))
        assertEquals(3, AutoEqResultSorter.rigTier(null))
        assertEquals(4, AutoEqResultSorter.rigTier("Innerfidelity"))
        assertEquals(4, AutoEqResultSorter.rigTier("HeadRoom"))
    }

    @Test
    fun bestRigSortOrdersTiersThenRankThenName() {
        val input = arrayOf(
            AeqSearchResult(name = "HD 600", source = "HeadRoom", rank = 1, id = 1),
            AeqSearchResult(name = "HD 600", source = "Innerfidelity", rank = 1, id = 2),
            AeqSearchResult(name = "HD 600", source = "Rtings", rank = 3, id = 3),
            AeqSearchResult(name = "HD 600", source = "Crinacle", rank = 2, id = 4),
            AeqSearchResult(name = "HD 600", source = "oratory1990", rank = 2, id = 5),
            AeqSearchResult(name = "HD 600", source = "GRAS 45CA", rank = 1, id = 6),
            AeqSearchResult(name = "HD 600", source = "B&K 5128", rank = 2, id = 7),
            AeqSearchResult(name = "HD 600", source = "Bruel & Kjaer 5128", rank = 1, id = 8),
            AeqSearchResult(name = "HD 600", source = "CustomLab", rank = 1, id = 9),
        )

        val sorted = AutoEqResultSorter.sort(input, AutoEqSortMode.BEST_RIG)
        assertEquals(
            listOf(8L, 7L, 6L, 5L, 4L, 3L, 9L, 1L, 2L),
            sorted.map { it.id }
        )
    }

    @Test
    fun bestRigSortTreatsNullRankAsLastWithinTier() {
        val input = arrayOf(
            AeqSearchResult(name = "Alpha", source = "Rtings", rank = null, id = 1),
            AeqSearchResult(name = "Zeta", source = "Rtings", rank = 2, id = 2),
            AeqSearchResult(name = "Beta", source = "Crinacle", rank = 1, id = 3),
        )

        val sorted = AutoEqResultSorter.sort(input, AutoEqSortMode.BEST_RIG)
        assertEquals(listOf(3L, 2L, 1L), sorted.map { it.id })
    }

    @Test
    fun alphabeticalSortOrdersByNameIgnoringCaseThenRig() {
        val input = arrayOf(
            AeqSearchResult(name = "sennheiser HD 650", source = "Innerfidelity", rank = 1, id = 1),
            AeqSearchResult(name = "Sennheiser HD 600", source = "Innerfidelity", rank = 1, id = 2),
            AeqSearchResult(name = "Sennheiser HD 600", source = "Bruel & Kjaer 5128", rank = 1, id = 3),
            AeqSearchResult(name = "AKG K371", source = "oratory1990", rank = 1, id = 4),
        )

        val sorted = AutoEqResultSorter.sort(input, AutoEqSortMode.ALPHABETICAL)
        assertEquals(listOf(4L, 3L, 2L, 1L), sorted.map { it.id })
    }

    @Test
    fun doesNotMistake5128InUnknownSubstringOrHeadphoneName() {
        assertEquals(3, AutoEqResultSorter.rigTier("Rig15128"))
        assertEquals(3, AutoEqResultSorter.rigTier("Rig51280"))
        val input = arrayOf(
            AeqSearchResult(name = "Model 5128", source = "HeadRoom", rank = 1, id = 1),
            AeqSearchResult(name = "Model A", source = "oratory1990", rank = 1, id = 2),
        )
        val sorted = AutoEqResultSorter.sort(input, AutoEqSortMode.BEST_RIG)
        assertEquals(listOf(2L, 1L), sorted.map { it.id })
    }
}
