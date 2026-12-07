package com.yilian.orchestra

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class LifeTwinTest {
    private val utc = ZoneId.of("UTC")
    private val now = Instant.parse("2026-12-01T18:00:00Z")

    @Test
    fun sparseHistoryDoesNotClaimAWeeklyRoutine() {
        val first = event("first", "2026-11-18T23:00:00Z")
        val second = event("second", "2026-11-25T23:45:00Z")
        val baselines = TemporalFeatureEngine.analyze(listOf(first, second, second.copy(eventId = "duplicate")), now)
        val overall = baselines.first { it.group == "all" }
        assertEquals(2, overall.sampleCount)
        assertEquals(LifeMaturity.EARLY_OBSERVATION, overall.maturity)
        assertTrue(baselines.none { it.maturity == LifeMaturity.VERIFIED_ROUTINE })
    }

    @Test
    fun midnightStartsUseAContinuousClockAndPlannedRecordsStayOut() {
        val starts = listOf("2026-11-18T23:55:00Z", "2026-11-20T00:05:00Z", "2026-11-20T23:58:00Z", "2026-11-22T00:02:00Z")
        val events = starts.mapIndexed { index, time -> event(index.toString(), time) }
        val planned = event("planned", "2026-11-18T12:00:00Z").copy(evidenceKind = LifeEvidence.PLANNED)
        val overall = TemporalFeatureEngine.analyze(events + planned, now).first { it.group == "all" }
        assertEquals(4, overall.sampleCount)
        assertTrue(overall.typicalMinute!!.mad < 10)
        assertEquals(30.0, overall.durationMinutes!!.median, 0.01)
    }

    @Test
    fun budgetUsesOnlyMatchingObservedExpensesInTheLocalMonth() {
        val zone = ZoneId.of("Asia/Shanghai")
        val budget = expense("budget", "2026-11-30T00:00:00Z", 100.0).copy(
            eventType = LifeEventTypes.MONTHLY_BUDGET, shape = LifeEventShape.STATE_CHANGE, timezone = zone,
        )
        val boundary = expense("boundary", "2026-11-30T16:00:00Z", 105.0)
        val previous = expense("previous", "2026-11-30T15:59:00Z", 1000.0)
        val planned = expense("planned", "2026-12-01T10:00:00Z", 1000.0).copy(evidenceKind = LifeEvidence.PLANNED)
        val otherCategory = expense("other", "2026-12-01T10:00:00Z", 1000.0).copy(category = "交通")
        val prediction = LifeForecastEngine.evaluate(LifeSnapshot(events = listOf(budget, boundary, previous, planned, otherCategory)), now, zone).single()
        assertEquals(LifeFindingKind.GOAL_CONFLICT, prediction.kind)
        assertEquals(setOf("budget", "boundary"), prediction.evidenceIds.toSet())
        assertTrue(prediction.explanation.contains("105"))
    }

    @Test
    fun commuteChangesOnlyTheExplicitlyLinkedAgendaArrivalWindow() {
        val course = event("course", "2026-12-02T09:00:00Z").copy(
            domain = LifeDomain.SCHEDULE, eventType = LifeEventTypes.AGENDA, evidenceKind = LifeEvidence.PLANNED,
        )
        val task = event("task", "2026-12-02T08:20:00Z").copy(
            domain = LifeDomain.LEARNING, eventType = LifeEventTypes.TASK, evidenceKind = LifeEvidence.PLANNED,
        )
        val trip = expense("trip", "2026-11-25T09:00:00Z", 30.0).copy(
            domain = LifeDomain.TRAVEL, eventType = LifeEventTypes.TRAVEL, unit = "minutes",
        )
        val dependency = LifeDependency("commute", course.eventId, trip.eventId, LifeDependencyKind.EXPLICIT_DEPENDENCY, "到校")
        val snapshot = LifeSnapshot(events = listOf(course, task, trip))
        assertFalse(LifeForecastEngine.evaluate(snapshot, now, utc).any { it.kind == LifeFindingKind.GOAL_CONFLICT })
        val conflict = LifeForecastEngine.evaluate(snapshot.copy(dependencies = listOf(dependency)), now, utc).single()
        assertEquals(setOf("course", "task", "trip"), conflict.evidenceIds.toSet())
        assertTrue(conflict.domains.containsAll(listOf(LifeDomain.SCHEDULE, LifeDomain.LEARNING, LifeDomain.TRAVEL)))
    }

    @Test
    fun rescheduleSkipsTheNextKnownOccupiedInterval() {
        val course = event("course", "2026-12-02T09:00:00Z").copy(
            domain = LifeDomain.SCHEDULE, eventType = LifeEventTypes.AGENDA,
        )
        val task = event("task", "2026-12-02T08:40:00Z").copy(
            domain = LifeDomain.LEARNING, eventType = LifeEventTypes.TASK,
        )
        val next = event("next", "2026-12-02T09:30:00Z").copy(
            domain = LifeDomain.SCHEDULE, eventType = LifeEventTypes.AGENDA,
        )
        val conflict = LifeForecastEngine.evaluate(LifeSnapshot(events = listOf(course, task, next)), now, utc).single()
        val option = conflict.options.first { it.action == LifeAction.RESCHEDULE }
        assertEquals("task", option.targetId)
        assertEquals(Instant.parse("2026-12-02T10:00:00Z"), option.at)
        assertTrue(conflict.evidenceIds.contains("next"))
    }

    @Test
    fun nightUsageRequiresAGoalAndNeverProvidesSleepEvidence() {
        val history = (18..24).map { day ->
            event("history-$day", "2026-11-${day}T23:00:00Z")
        }
        val latest = event("latest", "2026-11-27T23:00:00Z").let { it.copy(endedAt = it.occurredAt.plusSeconds(120 * 60)) }
        val snapshot = LifeSnapshot(events = history + latest)
        assertFalse(LifeForecastEngine.evaluate(snapshot, now, utc).any { it.domains == setOf(LifeDomain.DIGITAL) })
        val goal = LifePreference("goal", LifeDomain.DIGITAL, LifePreferenceKind.GOAL, LifePreferenceKeys.NIGHT_USAGE, "减少夜间使用")
        val deviation = LifeForecastEngine.evaluate(snapshot.copy(preferences = listOf(goal)), now, utc).first()
        assertEquals(setOf(LifeDomain.DIGITAL), deviation.domains)
        assertTrue(deviation.evidenceIds.contains("latest"))
        assertTrue(deviation.conditions.any { it.contains("睡眠") })
    }

    @Test
    fun personalModelCompatibilityPreservesExplicitGoalsWithoutEvents() {
        val model = PersonalModel(listOf(
            PersonalRecord("goal", PersonalRecordKind.Goal, "每周学习"),
            PersonalRecord("memory", PersonalRecordKind.Memory, "下周三也许出门"),
            PersonalRecord("old", PersonalRecordKind.Preference, "旧偏好", active = false),
        ))
        val preference = compatibilityPreferences(model).single()
        assertEquals("personal:goal", preference.id)
        assertEquals(LifePreferenceKind.GOAL, preference.kind)
        assertTrue(preference.evidenceIds.isEmpty())
    }

    @Test
    fun sourceConsentSeparatesManualAndPlatformData() {
        assertTrue(canRecordLifeEvent(event("manual", "2026-11-25T00:00:00Z"), null))
        val imported = event("system", "2026-11-25T00:00:00Z").copy(
            sourceType = LifeSource.APP_USAGE, consentScope = LifeSource.APP_USAGE.wire,
        )
        assertFalse(canRecordLifeEvent(imported, null))
        assertTrue(canRecordLifeEvent(imported, LifeConsent(LifeSource.APP_USAGE, true, now)))
        assertFalse(canRecordLifeEvent(imported, LifeConsent(LifeSource.APP_USAGE, false, now)))
    }

    private fun event(id: String, date: String): LifeEvent {
        val start = Instant.parse(date)
        return LifeEvent(
            id, LifeDomain.DIGITAL, LifeEventTypes.APP_USAGE, start, now, utc, LifeSource.MANUAL,
            id, if (start > now) LifeEvidence.PLANNED else LifeEvidence.USER_REPORTED,
            LifeEventShape.INTERVAL, start.plusSeconds(1800),
        )
    }

    private fun expense(id: String, date: String, amount: Double) =
        LifeEvent(id, LifeDomain.SPENDING, LifeEventTypes.EXPENSE, Instant.parse(date), now, utc,
            LifeSource.MANUAL, id, LifeEvidence.USER_REPORTED, value = amount, unit = "CNY", category = "餐饮")
}
