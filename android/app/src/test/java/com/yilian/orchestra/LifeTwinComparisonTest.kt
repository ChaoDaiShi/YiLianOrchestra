package com.yilian.orchestra

import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Test

class LifeTwinComparisonTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val firstCourse = Instant.parse("2027-01-02T01:00:00Z")

    @Test
    fun compareFixedRuleSingleDomainAndMultidomainOnControlledScheduleCases() {
        val cases = Scenario.entries.flatMap { scenario -> (0..3).map { scheduleCase(scenario, it) } }
        val fixed = measure(cases, "fixed_45_minute_proximity", ::fixedRule)
        val single = measure(cases, "single_domain_interval_overlap") { scenario, at ->
            forecast(scenario.snapshot.copy(dependencies = emptyList(), events = scenario.snapshot.events.filter { it.domain == LifeDomain.SCHEDULE }), at)
        }
        val multi = measure(cases, "multidomain_explicit_dependencies") { scenario, at ->
            forecast(scenario.snapshot, at)
        }
        assertEquals(Metrics(tp = 4, fp = 8, tn = 4, fn = 8), fixed)
        assertEquals(Metrics(tp = 4, fp = 0, tn = 12, fn = 8), single)
        assertEquals(Metrics(tp = 8, fp = 0, tn = 12, fn = 4), multi)
    }

    private fun forecast(snapshot: LifeSnapshot, at: Instant) = LifeForecastEngine.evaluate(snapshot, at, zone)
        .any { it.kind == LifeFindingKind.GOAL_CONFLICT }

    private fun fixedRule(case: ScheduleCase, at: Instant): Boolean {
        val task = case.snapshot.events.first()
        val course = case.snapshot.events[1]
        return task.observedAt <= at && course.observedAt <= at && task.endedAt!! > at && course.endedAt!! > at &&
            abs(ChronoUnit.MINUTES.between(task.occurredAt, course.occurredAt)) <= 45
    }

    private fun measure(cases: List<ScheduleCase>, model: String, predictor: (ScheduleCase, Instant) -> Boolean): Metrics {
        var tp = 0
        var fp = 0
        var tn = 0
        var fn = 0
        val leads = mutableListOf<Long>()
        cases.forEach { case ->
            val first = case.evaluationTimes.firstOrNull { predictor(case, it) }
            when {
                first != null && case.conflictStart != null -> {
                    tp++
                    leads += ChronoUnit.MINUTES.between(first, case.conflictStart)
                }
                first == null && case.conflictStart == null -> tn++
                first != null -> fp++
                else -> fn++
            }
        }
        val jobs = cases.flatMap { case -> case.evaluationTimes.map { case to it } }
        var checksum = 0
        repeat(15) { jobs.forEach { (case, at) -> if (predictor(case, at)) checksum++ } }
        val timings = LongArray(jobs.size * 35)
        repeat(35) { round ->
            jobs.forEachIndexed { index, (case, at) ->
                val start = System.nanoTime()
                if (predictor(case, at)) checksum++
                timings[round * jobs.size + index] = System.nanoTime() - start
            }
        }
        timings.sort()
        val metrics = Metrics(tp, fp, tn, fn)
        println(
            "SYNTHETIC_JVM model=$model cases=${cases.size} metrics=$metrics " +
                "accuracy=${(tp + tn).toDouble() / cases.size} fpr=${fp.toDouble() / (fp + tn)} " +
                "fnr=${fn.toDouble() / (fn + tp)} mean_true_positive_lead_minutes=${leads.average()} " +
                "latency_samples=${timings.size} p50_us=${timings[timings.size / 2] / 1000.0} " +
                "p95_us=${timings[timings.size * 95 / 100] / 1000.0} checksum=$checksum",
        )
        return metrics
    }

    private fun scheduleCase(scenario: Scenario, repetition: Int): ScheduleCase {
        val courseAt = firstCourse.plus(repetition.toLong(), ChronoUnit.DAYS)
        val scheduleObserved = courseAt.minus(2, ChronoUnit.DAYS)
        val offset = repetition.toLong()
        val taskAt = courseAt.minus(scenario.taskStartBefore + offset, ChronoUnit.MINUTES)
        val taskEnd = taskAt.plus(scenario.taskDuration + offset, ChronoUnit.MINUTES)
        val evidenceObserved = if (scenario == Scenario.LATE_UPDATE) courseAt.minus(10, ChronoUnit.MINUTES) else scheduleObserved
        val tripAt = scheduleObserved.minus(1, ChronoUnit.DAYS)
        val task = LifeEvent(
            "task", LifeDomain.SCHEDULE, LifeEventTypes.TASK, taskAt, scheduleObserved, zone,
            LifeSource.MANUAL, "task", LifeEvidence.PLANNED, LifeEventShape.INTERVAL, taskEnd,
        )
        val course = LifeEvent(
            "course", LifeDomain.SCHEDULE, LifeEventTypes.AGENDA, courseAt, scheduleObserved, zone,
            LifeSource.MANUAL, "course", LifeEvidence.PLANNED, LifeEventShape.INTERVAL, courseAt.plus(1, ChronoUnit.HOURS),
        )
        val trip = scenario.tripMinutes?.let {
            LifeEvent(
                "trip", LifeDomain.TRAVEL, LifeEventTypes.TRAVEL, tripAt, evidenceObserved, zone,
                LifeSource.MANUAL, "trip", LifeEvidence.USER_REPORTED, LifeEventShape.DURATION, value = it.toDouble(), unit = "minutes",
            )
        }
        val dependencies = if (scenario.linked) listOf(
            LifeDependency("trip_for_course", "course", "trip", LifeDependencyKind.EXPLICIT_DEPENDENCY, "课程需要通勤"),
        ) else emptyList()
        val checkTimes = listOf(
            courseAt.minus(24, ChronoUnit.HOURS), courseAt.minus(2, ChronoUnit.HOURS), courseAt.minus(1, ChronoUnit.HOURS),
            courseAt.minus(45, ChronoUnit.MINUTES), courseAt.minus(15, ChronoUnit.MINUTES), courseAt.minus(5, ChronoUnit.MINUTES),
        )
        val conflictStart = scenario.conflictOffset?.let { courseAt.plus(it, ChronoUnit.MINUTES) }
        return ScheduleCase(LifeSnapshot(events = listOfNotNull(task, course, trip), dependencies = dependencies), checkTimes, conflictStart)
    }

    private data class Metrics(val tp: Int, val fp: Int, val tn: Int, val fn: Int)
    private data class ScheduleCase(val snapshot: LifeSnapshot, val evaluationTimes: List<Instant>, val conflictStart: Instant?)

    private enum class Scenario(
        val taskStartBefore: Long,
        val taskDuration: Long,
        val tripMinutes: Int?,
        val linked: Boolean,
        val conflictOffset: Long?,
    ) {
        DIRECT_OVERLAP(75, 90, null, false, 0),
        COMMUTE_OVERLAP(60, 40, 45, true, -45),
        SHORT_SAFE_GAP(35, 10, null, false, null),
        UNRELATED_COMMUTE(40, 10, 60, false, null),
        SUFFICIENT_TRAVEL_GAP(120, 20, 35, true, null),
        LATE_UPDATE(33, 5, 32, true, -32),
    }
}
