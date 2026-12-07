package com.yilian.orchestra

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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

    @Test
    fun compareFourMethodsOnSharedChronologicalCases() {
        val retained = Scenario.entries.flatMap { scenario -> (0..3).map { scheduleCase(scenario, it) } }
        val extensions = extendedCases()
        val cases = (retained + extensions).sortedBy { it.evaluationTimes.first() }
        val asOf = Instant.parse("2027-01-10T00:00:00Z")
        val methods = linkedMapOf<String, (ScheduleCase, Instant) -> Boolean>(
            "fixed_45_minute_proximity" to ::fixedRule,
            "single_domain_personal_duration" to ::personalDurationAlert,
            "multidomain_forecast" to { case, at -> scheduleRisk(case, at) != null },
            "multidomain_with_intervention" to { case, at ->
                scheduleRisk(case, at)?.let { prediction ->
                    InterventionPolicyEngine.decide(prediction, case.snapshot.interventions, at, case.zone).let {
                        it in setOf(LifeInterventionDecision.SUGGEST, LifeInterventionDecision.REQUEST_CONFIRMATION)
                    }
                } ?: false
            },
        )
        assertEquals(24, retained.size)
        assertEquals(12, extensions.size)
        methods.forEach { (name, predictor) ->
            val results = cases.map { case ->
                val known = case.labelAvailableAt <= asOf
                val first = case.evaluationTimes.firstOrNull { predictor(case, it) }
                val alerted = first != null && (case.conflictStart == null || first < case.conflictStart)
                val positive = case.conflictStart != null
                val lead = if (alerted && positive) ChronoUnit.MINUTES.between(first, case.conflictStart) else null
                Result(known, positive, alerted, lead)
            }
            report("schedule", name, results, expectedKnown = cases.size - 2)
        }
    }

    @Test
    fun compareKnownBudgetPaceSignalsWithHeldOutMonthEndTotals() {
        val start = Instant.parse("2027-01-31T16:00:00Z")
        val end = start.plus(28, ChronoUnit.DAYS)
        val limit = 300.0
        val checks = listOf(5L, 11L, 17L).map { start.plus(it, ChronoUnit.DAYS).plus(9, ChronoUnit.HOURS) }
        val profiles = listOf(
            BudgetProfile(80.0, 40.0, 50.0), BudgetProfile(80.0, 5.0, 50.0),
            BudgetProfile(15.0, 145.0, 70.0), BudgetProfile(15.0, 40.0, 15.0),
            BudgetProfile(45.0, 90.0, 60.0, quiet = true), BudgetProfile(45.0, 60.0, 60.0),
            BudgetProfile(22.0, 130.0, 20.0), BudgetProfile(22.0, 45.0, 20.0, quiet = true),
        )
        val methods = listOf("fixed_75_percent_cap", "single_domain_personal_spend", "contextual_budget_pace", "budget_pace_with_intervention")
        val results = methods.map { method ->
            profiles.map { profile ->
                val budget = spending("budget", LifeEventTypes.MONTHLY_BUDGET, start, limit)
                val earlier = (0L..9L).map { index ->
                    spending("history-$index", LifeEventTypes.EXPENSE, start.minus(30 - index * 3, ChronoUnit.DAYS), profile.previous)
                }
                val early = (0L..2L).map { day -> spending("early-$day", LifeEventTypes.EXPENSE, start.plus(day, ChronoUnit.DAYS), profile.early) }
                val later = listOf(25L, 26L).map { day -> spending("late-$day", LifeEventTypes.EXPENSE, start.plus(day, ChronoUnit.DAYS), profile.later) }
                val positive = (early + later).sumOf { it.value!! } >= limit
                val snapshot = LifeSnapshot(events = listOf(budget) + earlier + early + later,
                    interventions = if (profile.quiet) LifeInterventionSettings(quietFrom = LocalTime.of(8, 0), quietUntil = LocalTime.of(10, 0))
                        else LifeInterventionSettings())
                val first = checks.firstOrNull { at ->
                    val known = snapshot.copy(events = snapshot.events.filter { it.observedAt <= at })
                    val spent = known.events.filter { it.eventType == LifeEventTypes.EXPENSE && it.occurredAt >= start }.sumOf { it.value!! }
                    when (method) {
                        "fixed_75_percent_cap" -> spent >= limit * 0.75
                        "single_domain_personal_spend" -> {
                            val baseline = TemporalFeatureEngine.analyze(earlier, start.minusSeconds(1)).first { it.group == "all" }
                            val remainingDays = ChronoUnit.DAYS.between(at, end)
                            spent + baseline.value!!.median * baseline.frequencyPerWeek * remainingDays / 7 >= limit
                        }
                        else -> {
                            val signal = LifeForecastEngine.evaluate(known, at, zone)
                                .firstOrNull { it.kind == LifeFindingKind.GOAL_CONFLICT && LifeDomain.SPENDING in it.domains }
                            signal != null && (method != "budget_pace_with_intervention" ||
                                InterventionPolicyEngine.decide(signal, known.interventions, at, zone) == LifeInterventionDecision.REQUEST_CONFIRMATION)
                        }
                    }
                }
                val lead = if (positive && first != null) ChronoUnit.MINUTES.between(first, end) else null
                Result(true, positive, first != null, lead)
            }
        }
        methods.zip(results).forEach { (name, rows) ->
            assertEquals(4, rows.count(Result::positive))
            report("budget_pace", name, rows, expectedKnown = profiles.size)
        }
    }

    private fun spending(id: String, type: String, at: Instant, value: Double) = LifeEvent(
        id, LifeDomain.SPENDING, type, at, at, zone, LifeSource.MANUAL, id, LifeEvidence.USER_REPORTED,
        value = value, unit = "CNY", category = "entertainment",
    )

    private fun report(scenario: String, name: String, results: List<Result>, expectedKnown: Int) {
        val known = results.filter(Result::known)
        val leads = known.mapNotNull(Result::lead)
        val tp = known.count { it.positive && it.alerted }
        val fp = known.count { !it.positive && it.alerted }
        val tn = known.count { !it.positive && !it.alerted }
        val fn = known.count { it.positive && !it.alerted }
        assertEquals(expectedKnown, tp + fp + tn + fn)
        assertEquals(tp, leads.size)
        assertTrue("Every scored lead must precede the event", leads.all { it > 0 })
        println("SYNTHETIC_V11 scenario=$scenario model=$name cases=${results.size} labelled=${known.size} unavailable=${results.size - known.size} " +
            "tp=$tp fp=$fp tn=$tn fn=$fn precision=${ratio(tp, tp + fp)} recall=${ratio(tp, tp + fn)} " +
            "fpr=${ratio(fp, fp + tn)} fnr=${ratio(fn, fn + tp)} " +
            "lead_minutes=${leads.takeIf { it.isNotEmpty() }?.average()}")
    }

    private fun ratio(numerator: Int, denominator: Int) = if (denominator == 0) null else numerator.toDouble() / denominator

    private fun personalDurationAlert(case: ScheduleCase, at: Instant): Boolean {
        val task = case.snapshot.events[0]
        val course = case.snapshot.events[1]
        if (task.observedAt > at || course.observedAt > at || course.occurredAt <= at) return false
        val baseline = TemporalFeatureEngine.analyze(case.snapshot.events.filter { it.domain == LifeDomain.SCHEDULE }, at)
            .firstOrNull { it.eventType == task.eventType && it.group == "all" && it.effectiveSamples >= 3 }
        val personalEnd = baseline?.durationMinutes?.median?.let { task.occurredAt.plusSeconds((it * 60).toLong()) }
            ?: task.endedAt!!
        return personalEnd > course.occurredAt
    }

    private fun scheduleRisk(case: ScheduleCase, at: Instant): LifePrediction? =
        LifeForecastEngine.evaluate(case.snapshot, at, case.zone)
            .firstOrNull { it.kind == LifeFindingKind.GOAL_CONFLICT && it.windowStart > at }

    private fun extendedCases(): List<ScheduleCase> {
        val courseAt = Instant.parse("2027-01-07T01:00:00Z")
        val overlap = scheduleCase(Scenario.DIRECT_OVERLAP, 0, courseAt)
        val commute = scheduleCase(Scenario.COMMUTE_OVERLAP, 0, courseAt)
        val safe = scheduleCase(Scenario.SHORT_SAFE_GAP, 0, courseAt)
        val delayed = Instant.parse("2027-01-11T00:00:00Z")
        fun history(case: ScheduleCase, durations: List<Long>): ScheduleCase {
            val task = case.snapshot.events.first()
            val observations = durations.mapIndexed { index, value ->
                val start = task.occurredAt.minus(10L - index, ChronoUnit.DAYS)
                val end = start.plus(value, ChronoUnit.MINUTES)
                task.copy(eventId = "history-$index", sourceReference = "history-$index", occurredAt = start,
                    observedAt = end, endedAt = end, evidenceKind = LifeEvidence.DIRECT_OBSERVATION)
            }
            return case.copy(snapshot = case.snapshot.copy(events = case.snapshot.events + observations))
        }
        val shorterHabit = history(overlap, listOf(18, 19, 20, 21))
        val longerHabit = history(safe, listOf(49, 50, 51, 52))
        val changedHabit = history(overlap, listOf(90, 91, 90, 20, 20, 21, 22))
        val missing = commute.copy(snapshot = commute.snapshot.copy(events = commute.snapshot.events.take(2)))
        val quality = commute.snapshot.events[2].copy(evidenceKind = LifeEvidence.PROXY_OBSERVATION)
        val duplicate = quality.copy(eventId = "duplicate-trip")
        val lowQuality = commute.copy(snapshot = commute.snapshot.copy(events = commute.snapshot.events.take(2) + listOf(quality, duplicate)))
        val removed = commute.snapshot.events[2].copy(retentionUntil = courseAt.minus(30, ChronoUnit.HOURS))
        val afterRevocation = commute.copy(snapshot = commute.snapshot.copy(events = commute.snapshot.events.take(2) + removed))
        val shiftedZone = ZoneId.of("America/Los_Angeles")
        val quiet = LifeInterventionSettings(quietFrom = LocalTime.of(7, 0), quietUntil = LocalTime.of(9, 0))
        return listOf(
            shorterHabit.copy(conflictStart = null),
            longerHabit.copy(conflictStart = courseAt),
            changedHabit.copy(conflictStart = null),
            history(safe, listOf(45)).copy(conflictStart = courseAt),
            missing,
            lowQuality.copy(conflictStart = null),
            afterRevocation,
            commute.copy(zone = shiftedZone),
            overlap.copy(snapshot = overlap.snapshot.copy(interventions = quiet),
                evaluationTimes = overlap.evaluationTimes.takeLast(4)),
            safe.copy(snapshot = safe.snapshot.copy(interventions = quiet),
                evaluationTimes = safe.evaluationTimes.takeLast(4)),
            overlap.copy(labelAvailableAt = delayed),
            safe.copy(labelAvailableAt = delayed),
        )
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

    private fun scheduleCase(
        scenario: Scenario,
        repetition: Int,
        courseAt: Instant = firstCourse.plus(repetition.toLong(), ChronoUnit.DAYS),
    ): ScheduleCase {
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
        return ScheduleCase(LifeSnapshot(events = listOfNotNull(task, course, trip), dependencies = dependencies),
            checkTimes, conflictStart, courseAt.plus(2, ChronoUnit.HOURS), zone)
    }

    private data class Metrics(val tp: Int, val fp: Int, val tn: Int, val fn: Int)
    private data class Result(val known: Boolean, val positive: Boolean, val alerted: Boolean, val lead: Long?)
    private data class BudgetProfile(val early: Double, val later: Double, val previous: Double, val quiet: Boolean = false)
    private data class ScheduleCase(
        val snapshot: LifeSnapshot,
        val evaluationTimes: List<Instant>,
        val conflictStart: Instant?,
        val labelAvailableAt: Instant,
        val zone: ZoneId,
    )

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
