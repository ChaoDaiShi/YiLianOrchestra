package com.yilian.orchestra

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ObligationComparisonTest {
    private val zone = ZoneOffset.UTC
    private val schoolZone = ZoneId.of("Asia/Shanghai")
    private val now = at("09:00")
    private fun at(time: String, day: String = "2026-12-10") = Instant.parse("${day}T${time}:00Z")

    private data class LabeledMessage(val caseId: String, val text: String, val action: String, val day: Int? = null, val hour: Int? = null)

    @Test fun comparesIndependentExtractionWithCandidateGroupingOnLabeledMessages() {
        val samples = listOf(
            LabeledMessage("report-a", "请提交调研报告，明天18:00前。地点：甲楼。", "CREATE", 11, 18),
            LabeledMessage("report-a", "请提交调研报告，明天18:00前。地点：甲楼。", "CREATE", 11, 18),
            LabeledMessage("report-a", "调研报告截止时间调整为后天20:00。", "CHANGE", 12, 20),
            LabeledMessage("report-a", "取消提交调研报告。", "CANCEL"),
            LabeledMessage("report-b", "请提交调研报告，今天15:00前。地点：乙楼。", "CREATE", 10, 15),
            LabeledMessage("survey", "请提交选题问卷，明天17:00前。", "CREATE", 11, 17),
            LabeledMessage("survey", "选题调查问卷截止时间调整为后天16:00。", "CHANGE", 12, 16),
        )
        val parsed = samples.map { PersonalTaskIngestion.extract(it.text, now.atZone(schoolZone)) }
        val pairs = samples.indices.flatMap { i -> (i + 1 until samples.size).map { j -> i to j } }
        val expectedPairs = pairs.filter { (i, j) -> samples[i].caseId == samples[j].caseId }.toSet()
        val keys = parsed.map { draft -> draft.title?.let { DailyStore.taskKey(it) } }
        val suggestedPairs = pairs.filter { (i, j) -> keys[i] != null && keys[i] == keys[j] }.toSet()
        fun score(label: String, group: Set<Pair<Int, Int>>) {
            val hit = group.intersect(expectedPairs).size
            val wrong = (group - expectedPairs).size
            val missed = (expectedPairs - group).size
            println("OBLIGATION_EXPERIMENT_17 model=$label true_pairs=$hit false_pairs=$wrong missed_pairs=$missed " +
                "precision=${if (group.isEmpty()) "NA" else "$hit/${group.size}"} recall=$hit/${expectedPairs.size}")
        }
        val actions = parsed.zip(samples).count { (draft, label) -> draft.action == label.action }
        val deadlineChanges = parsed.zip(samples).filter { it.second.action == "CHANGE" }
        val found = deadlineChanges.count { (draft, label) ->
            draft.action == "CHANGE" && draft.deadline?.dayOfMonth == label.day && draft.deadline?.hour == label.hour
        }
        println("OBLIGATION_EXPERIMENT_17 lexical_extraction action_correct=$actions/${samples.size} " +
            "deadline_change_detected=$found/${deadlineChanges.size}")
        score("A_independent_messages", emptySet())
        score("C_production_candidate_key", suggestedPairs)
        assertEquals(samples.size, actions)
        assertEquals(deadlineChanges.size, found)
        assertTrue("Cross-course title collision remains a candidate requiring review", (0 to 4) in suggestedPairs)
        assertFalse("An alias without a matching key does not invent a merge", (5 to 6) in suggestedPairs)
    }

    private data class PlanningLabel(
        val id: String, val input: ObligationPlanningInput, val feasible: Boolean,
        val latestStart: Instant?, val conflict: Boolean = false, val recalc: Boolean = false,
    )

    private data class PlanEstimate(val feasible: Boolean, val latestStart: Instant?, val conflict: Boolean, val allStepsPlanned: Boolean)

    @Test fun comparesFixedAndRouteOnlyPlanningAgainstFullConstraints() {
        val source = ObligationPlanningInput(now, null, at("11:00"), at("11:00"),
            preparationMinutes = 10, bufferMinutes = 5,
            route = ObligationRoute(20, "walking", at("08:55"), "宿舍", "实验楼"),
            routeRequired = true,
            steps = listOf(ObligationStep("assemble", "整理材料", 30), ObligationStep("check", "核对材料", 15, setOf("assemble"))),
            busy = emptyList(), destination = "实验楼")
        fun occupied(id: String, start: String, end: String) =
            listOf(ObligationBusy(id, "课程", at(start), at(end)))
        val fixtures = listOf(
            PlanningLabel("continuous", source, true, at("09:40")),
            PlanningLabel("split-valid", source.copy(busy = occupied("course", "09:31", "10:00")), true, at("09:01")),
            PlanningLabel("split-insufficient", source.copy(busy = occupied("course", "09:20", "10:25")), false, null, conflict = true),
            PlanningLabel("route-blocked", source.copy(busy = occupied("course", "09:15", "10:45")), false, null, conflict = true),
            PlanningLabel("route-absent", source.copy(route = null), false, null),
            PlanningLabel("deadline-moved-earlier", source.copy(deadline = at("10:15"), arrival = at("10:15")),
                false, null, recalc = true),
        )
        fun estimate(result: ObligationPlanningResult, tasks: Int) = PlanEstimate(result.feasible, result.latestStart,
            result.issues.any { it.code == "SCHEDULE_CONFLICT" }, result.placements.size == tasks)
        val models = mapOf<String, (ObligationPlanningInput) -> PlanEstimate>(
            "A_fixed_deadline" to { input ->
                val reminder = input.deadline?.minus(15, ChronoUnit.MINUTES)
                PlanEstimate(reminder != null && reminder > input.now, reminder, conflict = false, allStepsPlanned = false)
            },
            "B_calendar_and_route" to { input ->
                estimate(ObligationPlanner.plan(input.copy(steps = emptyList(), preparationMinutes = 0)), input.steps.size)
            },
            "C_full_constraints" to { input -> estimate(ObligationPlanner.plan(input), input.steps.size) },
        )
        for ((name, apply) in models) {
            val rows = fixtures.map { it to apply(it.input) }
            val correct = rows.count { (label, result) -> label.feasible == result.feasible }
            val offered = rows.count { (_, result) -> result.feasible }
            val verified = rows.count { (label, result) -> label.feasible && result.feasible && result.allStepsPlanned }
            val conflicts = rows.count { (label, result) -> label.conflict && result.conflict }
            val falseConflicts = rows.count { (label, result) -> !label.conflict && result.conflict }
            val recalculated = rows.count { (label, result) -> label.recalc && label.feasible == result.feasible }
            val errors = rows.mapNotNull { (label, result) ->
                label.latestStart?.let { gold -> result.latestStart?.let { abs(Duration.between(gold, it).toMinutes()) } }
            }
            println("OBLIGATION_EXPERIMENT_18 model=$name feasible_correct=$correct/${rows.size} " +
                "reported_feasible=$offered/${rows.size} complete_feasible=$verified/${rows.size} " +
                "conflicts_detected=$conflicts/${fixtures.count { it.conflict }} false_conflicts=$falseConflicts " +
                "latest_start_absolute_error_minutes=${errors.sum()}/${errors.size} " +
                "replan_feasible_correct=$recalculated/${fixtures.count { it.recalc }}")
            if (name == "C_full_constraints") for ((label, result) in rows) {
                assertEquals(label.id, label.feasible, result.feasible)
                assertEquals(label.id, label.latestStart, result.latestStart)
                assertEquals(label.id, label.conflict, result.conflict)
            }
        }
    }

    private data class ReminderLabel(
        val id: String, val due: Instant, val expected: Instant?,
        val feedback: List<ObligationFeedback> = emptyList(), val occupied: Int = 0,
    )

    @Test fun comparesFixedPersonalAndContextualReminderProposals() {
        val observations = listOf(
            "2026-11-29" to 35.0, "2026-12-05" to 35.0, "2026-12-06" to 35.0,
            "2026-12-07" to 20.0, "2026-12-08" to 20.0, "2026-12-09" to 20.0,
        ).map { (day, minutes) ->
            val time = LocalDate.parse(day).atTime(8, 0).toInstant(zone)
            LifeEvent("prep-$day", LifeDomain.HABIT, OBLIGATION_PREPARATION_SAMPLE, time, time, zone,
                LifeSource.MANUAL, "prep-$day", LifeEvidence.USER_REPORTED, value = minutes,
                unit = "minutes", category = "课程")
        }
        val snapshot = LifeSnapshot(events = observations)
        val baseline = TemporalFeatureEngine.analyze(observations, now).first { it.group == "all" }
        val general = checkNotNull(obligationTiming(baseline, null, null, emptyList(), false).leadMinutes)
        val policy = LifeInterventionSettings(notificationOptIn = true, quietFrom = LocalTime.of(22, 0), quietUntil = LocalTime.of(7, 0))
        val scenarios = listOf(
            ReminderLabel("weekday", at("11:00"), at("10:40")),
            ReminderLabel("weekend", at("11:00", "2026-12-12"), at("10:25", "2026-12-12")),
            ReminderLabel("quiet-hours", at("22:30"), null),
            ReminderLabel("budget-full", at("11:00"), null, occupied = 2),
            ReminderLabel("user-disliked", at("11:00"), null, listOf(ObligationFeedback.UNHELPFUL)),
            ReminderLabel("too-early-feedback", at("11:00"), at("10:45"), listOf(ObligationFeedback.TOO_EARLY)),
            ReminderLabel("too-late-feedback", at("11:00"), at("10:35"), listOf(ObligationFeedback.TOO_LATE)),
        )
        val models = mapOf<String, (ReminderLabel) -> Instant?>(
            "A_fixed_15_minutes" to { it.due.minus(15, ChronoUnit.MINUTES) },
            "B_personal_aggregate" to { it.due.minus(general, ChronoUnit.MINUTES) },
            "C_context_and_feedback" to { row ->
                val group = obligationPreparationByContext(snapshot, "课程", baseline, row.due, now, zone)
                val timing = obligationTiming(group, null, null, row.feedback, false)
                val result = assessObligationIntervention(row.due, timing, policy, now, zone, plannedCount = row.occupied)
                result.remindAt.takeIf { result.decision == LifeInterventionDecision.REQUEST_CONFIRMATION }
            },
        )
        for ((name, calculate) in models) {
            val rows = scenarios.map { it to calculate(it) }
            val proposed = rows.count { it.second != null }
            val unhelpful = rows.count { (label, result) -> label.expected == null && result != null }
            val pairedErrors = rows.mapNotNull { (label, result) ->
                label.expected?.let { goal -> result?.let { abs(Duration.between(goal, it).toMinutes()) } }
            }
            println("OBLIGATION_EXPERIMENT_19 model=$name proposed=$proposed/${rows.size} " +
                "within_5_min=${pairedErrors.count { it <= 5 }}/${scenarios.count { it.expected != null }} " +
                "proposed_when_none_expected=$unhelpful/${scenarios.count { it.expected == null }} " +
                "absolute_error_minutes=${pairedErrors.sum()}/${pairedErrors.size}")
            if (name == "C_context_and_feedback") for ((label, time) in rows) assertEquals(label.id, label.expected, time)
        }
    }
}
