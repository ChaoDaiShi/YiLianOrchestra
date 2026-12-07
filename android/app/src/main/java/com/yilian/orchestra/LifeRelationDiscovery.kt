package com.yilian.orchestra

import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

internal enum class LifeRelationKind { REPEATED_SEQUENCE, DURATION_VARIATION }

internal enum class LifeRelationStatus { PROPOSED, CONFIRMED, REJECTED, REVOKED }

internal data class LifeRelationCandidate(
    val id: String,
    val kind: LifeRelationKind,
    val fromDomain: LifeDomain,
    val toDomain: LifeDomain,
    val fromType: String,
    val toType: String,
    val evidenceIds: List<String>,
    val discoveredAt: Instant,
    val validUntil: Instant,
    val confidence: Double,
    val observations: Int,
    val explanation: String,
    val status: LifeRelationStatus = LifeRelationStatus.PROPOSED,
    val version: Int = 1,
)

internal object LifeRelationDiscovery {
    private const val historyDays = 30L
    private const val minimumDays = 3
    private val sequenceGap = Duration.ofMinutes(90)

    fun discover(events: List<LifeEvent>, now: Instant): List<LifeRelationCandidate> {
        val cutoff = now.minus(historyDays, ChronoUnit.DAYS)
        val observed = events.filter { event ->
            event.weight > 0 && event.occurredAt > cutoff && event.observedAt <= now &&
                observedEnd(event) <= now && (event.retentionUntil == null || event.retentionUntil > now)
        }.sortedWith(compareBy(LifeEvent::occurredAt, LifeEvent::observedAt, LifeEvent::eventId))
            .distinctBy { Triple(it.sourceType, it.sourceReference, it.occurredAt) }
        return (discoverSequences(observed, now) + discoverDurationVariation(observed, now)).sortedBy { it.id }
    }

    private data class Signal(val domain: LifeDomain, val type: String, val category: String?)

    private fun signal(event: LifeEvent) = Signal(event.domain, event.eventType, event.category)

    private fun day(event: LifeEvent) = event.occurredAt.atZone(event.timezone).toLocalDate()

    private fun observedEnd(event: LifeEvent): Instant = event.endedAt
        ?: event.durationMinutes?.let { event.occurredAt.plusMillis((it * 60_000).toLong()) }
        ?: event.occurredAt

    private fun discoverSequences(events: List<LifeEvent>, now: Instant): List<LifeRelationCandidate> {
        val opportunities = events.groupBy(::signal).mapValues { (_, rows) -> rows.map(::day).distinct().size }
        return events.zipWithNext().filter { (first, second) ->
            val gap = Duration.between(observedEnd(first), second.occurredAt)
            signal(first) != signal(second) && first.occurredAt < second.occurredAt &&
                !gap.isNegative && gap <= sequenceGap
        }.groupBy { (first, second) -> signal(first) to signal(second) }
            .mapNotNull { (signals, observations) ->
                val (from, to) = signals
                val independent = observations.distinctBy { (first, _) -> day(first) }
                val support = independent.size.toDouble() / opportunities.getValue(from)
                if (independent.size < minimumDays || support < 0.6) return@mapNotNull null
                val evidence = independent.flatMap { (first, second) -> listOf(first, second) }
                candidate(LifeRelationKind.REPEATED_SEQUENCE, from, to, evidence, now, independent.size,
                    confidence = support * evidence.map(LifeEvent::weight).average(),
                    explanation = "最近 $historyDays 天内，有 ${independent.size} 个不同日期记录到" +
                        "「${from.category ?: from.domain.label}」结束后 90 分钟内接续「${to.category ?: to.domain.label}」。")
            }
    }

    private fun discoverDurationVariation(events: List<LifeEvent>, now: Instant): List<LifeRelationCandidate> = events
        .filter { it.domain in setOf(LifeDomain.TRAVEL, LifeDomain.LEARNING, LifeDomain.WORK) &&
            it.durationMinutes?.let { duration -> duration > 0 } == true }
        .groupBy { signal(it) to it.occurredAt.atZone(it.timezone).hour / 4 }
        .mapNotNull { (group, rows) ->
            val independent = rows.groupBy(::day).values.map { dayRows -> dayRows.maxBy(LifeEvent::weight) }
            if (independent.size < minimumDays) return@mapNotNull null
            val durations = independent.map { it.durationMinutes!! }.sorted()
            val middleRange = percentile(durations, 0.75) - percentile(durations, 0.25)
            if (middleRange < maxOf(15.0, 0.25 * percentile(durations, 0.5))) return@mapNotNull null
            val (activity, band) = group
            candidate(LifeRelationKind.DURATION_VARIATION, activity, activity, independent, now, independent.size,
                confidence = independent.map(LifeEvent::weight).average(),
                explanation = "「${activity.category ?: activity.domain.label}」在本地 ${band * 4} 至 ${(band + 1) * 4} 时" +
                    "有 ${independent.size} 天的用时记录，中间一半的用时跨度约 ${middleRange.toInt()} 分钟。", band = band)
        }

    private fun percentile(sorted: List<Double>, fraction: Double): Double {
        val index = (sorted.lastIndex * fraction)
        val from = index.toInt()
        return sorted[from] + (sorted[from + 1] - sorted[from]) * (index - from)
    }

    private fun candidate(
        kind: LifeRelationKind,
        from: Signal,
        to: Signal,
        evidence: List<LifeEvent>,
        now: Instant,
        observations: Int,
        confidence: Double,
        explanation: String,
        band: Int? = null,
    ): LifeRelationCandidate {
        val identity = listOf(kind.name, from.domain.code, from.type, from.category, to.domain.code, to.type, to.category,
            band?.toString()).joinToString("|") { part -> part?.let { "${it.length}:$it" } ?: "-" }
        val expiry = evidence.minOf(LifeEvent::occurredAt).plus(historyDays, ChronoUnit.DAYS)
        return LifeRelationCandidate(
            UUID.nameUUIDFromBytes(identity.toByteArray(Charsets.UTF_8)).toString(), kind,
            from.domain, to.domain, from.type, to.type, evidence.map(LifeEvent::eventId).distinct(), now,
            minOf(expiry, evidence.mapNotNull(LifeEvent::retentionUntil).minOrNull() ?: expiry),
            confidence, observations, explanation,
        )
    }
}
