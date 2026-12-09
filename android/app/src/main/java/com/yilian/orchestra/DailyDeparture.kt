package com.yilian.orchestra

import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.json.JSONObject

internal data class DailyRoute(
    val mode: String, val minutes: Long, val meters: Long, val fetchedAt: Instant,
    val navigation: String, val fare: Double?,
    val receivedAt: Instant? = null,
) {
    companion object {
        fun from(row: JSONObject) = DailyRoute(row.getString("mode"), row.getLong("minutes"), row.getLong("distance_meters"),
            Instant.parse(row.getString("fetched_at")), row.getString("navigation"),
            if (row.isNull("fare_cny")) null else row.getDouble("fare_cny"), receivedAt = Instant.now())
    }
}

internal data class DepartureDecision(val prepareAt: OffsetDateTime, val leaveAt: OffsetDateTime)

internal fun evaluateDeparture(arrive: OffsetDateTime, routeMinutes: Long, buffer: Long, preparation: Long, entryWalk: Long): DepartureDecision {
    require(routeMinutes in 1..1_440 && buffer in 0..360 && preparation in 0..360 && entryWalk in 0..360) {
        "请核对路程、缓冲、步行和准备时间。"
    }
    val leave = arrive.minusMinutes(routeMinutes + buffer + entryWalk)
    return DepartureDecision(leave.minusMinutes(preparation), leave)
}

private const val PREPARATION_EVENT = "daily_preparation_minutes"

internal suspend fun preparationBaseline(store: LifeTwinStore, category: String, now: Instant = Instant.now()): RoutineBaseline? =
    TemporalFeatureEngine.analyze(store.snapshot(now).events.filter { it.eventType == PREPARATION_EVENT && it.category == category }, now)
        .maxByOrNull { it.observedDays }

internal suspend fun recordPreparation(store: LifeTwinStore, entryId: String, category: String, minutes: Long,
    now: Instant = Instant.now()): Boolean {
    require(minutes in 1..360) { "请填写实际准备时间，范围为 1–360 分钟。" }
    if (obligationLearningPaused(store.snapshot(now))) return false
    val reference = "daily-preparation:$entryId"
    return store.record(LifeEvent(lifeStableId(reference), LifeDomain.HABIT, PREPARATION_EVENT, now, now, ZoneId.systemDefault(),
        LifeSource.MANUAL, reference, LifeEvidence.USER_REPORTED, value = minutes.toDouble(), unit = "minutes",
        category = category, label = "本人登记准备时间", retentionUntil = now.plus(180, ChronoUnit.DAYS)))
}

internal suspend fun forgetPreparation(store: LifeTwinStore, category: String) {
    store.snapshot().events.filter { it.eventType == PREPARATION_EVENT && it.category == category }.forEach { store.deleteEvent(it.eventId) }
}
