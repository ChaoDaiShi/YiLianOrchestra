package com.yilian.orchestra

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CinemaDecisionTest {
    @Test fun separatesMissingQuotesFromOverBudget() {
        val budget = "70".toBigDecimal()
        assertEquals(CinemaDecision.NoQuote, recommendCinema(emptyMap(), budget, CinemaPreference.Price))
        val prices = mapOf("standard" to "70.01".toBigDecimal())
        assertEquals(CinemaDecision.OverBudget, recommendCinema(prices, budget, CinemaPreference.Screen))
    }

    @Test fun choosesTheCheapestOptionThatMatchesThePreferenceAndBudget() {
        val prices = mapOf(
            "standard" to "30".toBigDecimal(),
            "imax" to "50".toBigDecimal(),
            "dolby_cinema" to "55".toBigDecimal(),
            "dolby_atmos" to "45".toBigDecimal(),
        )
        val budget = "50".toBigDecimal()
        assertEquals(CinemaDecision.Recommended("standard", true), recommendCinema(prices, budget, CinemaPreference.Price))
        assertEquals(CinemaDecision.Recommended("imax", true), recommendCinema(prices, budget, CinemaPreference.Screen))
        assertEquals(CinemaDecision.Recommended("dolby_atmos", true), recommendCinema(prices, budget, CinemaPreference.Sound))
        assertEquals(CinemaDecision.Recommended("standard", false), recommendCinema(prices, "40".toBigDecimal(), CinemaPreference.Sound))
    }

    @Test fun acceptsEnteredPricesInYuanAndKeepsBlankPricesUnknown() {
        assertEquals("0".toBigDecimal(), cinemaAmount("0"))
        assertEquals("12.30".toBigDecimal(), cinemaAmount("12.30"))
        assertNull(cinemaAmount(""))
        assertNull(cinemaAmount("-10"))
        assertNull(cinemaAmount("1.234"))
    }

    @Test fun reviewDateIncludesTheDayItself() {
        val today = LocalDate.parse("2026-12-06")
        assertTrue(cinemaClaimCurrent("2026-12-06", today))
        assertFalse(cinemaClaimCurrent("2026-12-05", today))
    }
}
