package com.yilian.orchestra

import java.math.BigDecimal
import java.time.LocalDate

internal enum class CinemaPreference(val label: String) {
    Price("省钱"),
    Screen("画幅"),
    Sound("声音");

    fun matches(id: String): Boolean = when (this) {
        Price -> true
        Screen -> id == "imax"
        Sound -> id == "dolby_cinema" || id == "dolby_atmos"
    }
}

internal sealed interface CinemaDecision {
    data object NoQuote : CinemaDecision
    data object OverBudget : CinemaDecision
    data class Recommended(val id: String, val matchesPreference: Boolean) : CinemaDecision
}

private val cinemaAmountPattern = Regex("""\d+(\.\d{1,2})?""")

internal fun cinemaAmount(input: String): BigDecimal? =
    input.trim().takeIf(cinemaAmountPattern::matches)?.toBigDecimalOrNull()

internal fun cinemaClaimCurrent(reviewDue: String, today: LocalDate): Boolean =
    !LocalDate.parse(reviewDue).isBefore(today)

internal fun recommendCinema(
    prices: Map<String, BigDecimal>,
    budget: BigDecimal?,
    preference: CinemaPreference,
): CinemaDecision {
    if (prices.isEmpty()) return CinemaDecision.NoQuote
    val eligible = prices.entries.filter { budget == null || it.value <= budget }
    val cheapest = eligible.minByOrNull { it.value } ?: return CinemaDecision.OverBudget
    val preferred = eligible.filter { preference.matches(it.key) }.minByOrNull { it.value }
    return CinemaDecision.Recommended((preferred ?: cheapest).key, preferred != null)
}
