package com.yilian.orchestra

import java.time.Duration
import java.time.Instant
import java.time.ZoneId

internal enum class CoverageStatus { OBSERVED, UNAVAILABLE, REVOKED }

internal data class ObservationCoverage(
    val source: LifeSource,
    val start: Instant,
    val end: Instant,
    val status: CoverageStatus,
    val checkedAt: Instant,
)

internal data class ObservationInterval(val start: Instant, val end: Instant)

internal data class CoverageQuality(
    val observedDays: Int,
    val theoreticalDays: Int,
    val observed: List<ObservationInterval>,
    val missing: List<ObservationInterval>,
    val completeness: Double?,
) {
    val reliability get() = when {
        completeness == null -> "unknown"
        completeness >= 0.8 && observedDays >= 12 -> "high"
        completeness >= 0.5 -> "partial"
        else -> "limited"
    }
}

internal fun mergeObservationIntervals(rows: List<ObservationInterval>): List<ObservationInterval> {
    val result = mutableListOf<ObservationInterval>()
    for (interval in rows.filter { it.end > it.start }.sortedBy(ObservationInterval::start)) {
        val previous = result.lastOrNull()
        if (previous != null && interval.start <= previous.end) {
            result[result.lastIndex] = previous.copy(end = maxOf(previous.end, interval.end))
        } else result.add(interval)
    }
    return result
}

internal fun coverageQuality(
    coverage: List<ObservationCoverage>,
    from: Instant,
    until: Instant,
    zone: ZoneId,
): CoverageQuality {
    require(until > from)
    val first = from.atZone(zone).toLocalDate()
    val last = until.minusNanos(1).atZone(zone).toLocalDate()
    val days = generateSequence(first) { it.plusDays(1) }.takeWhile { it <= last }.toList()
    val relevant = coverage.filter { it.checkedAt <= until && it.start < until && it.end > from }
    val captured = mergeObservationIntervals(relevant.filter { it.status == CoverageStatus.OBSERVED }.map {
        ObservationInterval(maxOf(from, it.start), minOf(until, it.end))
    })
    var cursor = from
    val missing = buildList {
        for (interval in captured) {
            if (interval.start > cursor) add(ObservationInterval(cursor, interval.start))
            cursor = interval.end
        }
        if (cursor < until) add(ObservationInterval(cursor, until))
    }
    val observedDays = days.count { date ->
        val start = date.atStartOfDay(zone).toInstant()
        val end = date.plusDays(1).atStartOfDay(zone).toInstant()
        captured.any { it.start < end && it.end > start }
    }
    val fraction = if (relevant.isEmpty()) null else
        captured.sumOf { Duration.between(it.start, it.end).toMillis() }.toDouble() / Duration.between(from, until).toMillis().coerceAtLeast(1)
    return CoverageQuality(observedDays, days.size, captured, missing, fraction)
}

internal data class DailyFeature(
    val day: java.time.LocalDate,
    val events: List<LifeEvent>,
    val weight: Double,
)

internal fun independentDays(events: List<LifeEvent>): List<DailyFeature> = events
    .groupBy { it.occurredAt.atZone(it.timezone).toLocalDate() }.map { (day, rows) ->
        DailyFeature(day, rows, rows.maxOf(LifeEvent::weight))
    }
