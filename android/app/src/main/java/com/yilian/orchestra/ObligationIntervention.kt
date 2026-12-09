package com.yilian.orchestra

import java.time.Instant
import java.time.DayOfWeek
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.ceil

internal const val OBLIGATION_PREPARATION_SAMPLE = "daily_preparation_minutes"
private const val TIMING_FEEDBACK = "obligation_timing_feedback"
private const val ROUTINE_REVIEW = "obligation_routine_review"
internal const val OBLIGATION_LEARNING_PAUSED = "obligation_learning_paused"
internal const val OBLIGATION_PREPARATION_DEFAULT = "obligation_preparation_default"
internal const val OBLIGATION_REMINDER_LEAD = "obligation_reminder_lead"

internal enum class ObligationFeedback(val label: String, val leadChange: Long) {
    TOO_EARLY("过早", -5), TOO_LATE("过晚", 5), UNHELPFUL("无帮助", 0), USEFUL("有帮助", 0),
}

internal enum class ObligationRoutineReview(val label: String) {
    CONFIRMED("本人确认"), REJECTED("本人拒绝"),
}

internal data class ObligationTiming(
    val preparationMinutes: Long?,
    val leadMinutes: Long?,
    val suppressed: Boolean,
    val adjustment: Long,
    val lastFeedback: ObligationFeedback?,
)

internal data class ObligationIntervention(
    val decision: LifeInterventionDecision,
    val reason: String,
    val remindAt: Instant? = null,
)

internal fun obligationLearningPaused(snapshot: LifeSnapshot): Boolean =
    snapshot.preferences.any { it.key == OBLIGATION_LEARNING_PAUSED && it.enabled }

internal fun obligationDefault(snapshot: LifeSnapshot, category: String, key: String): Long? =
    snapshot.preferences.firstOrNull { it.enabled && it.key == key && it.context == category }?.value?.toLong()

internal fun obligationTiming(
    baseline: RoutineBaseline?,
    defaultPreparation: Long?,
    defaultLead: Long?,
    feedback: List<ObligationFeedback>,
    rejected: Boolean,
): ObligationTiming {
    val learned = baseline?.takeIf { !rejected && it.maturity >= LifeMaturity.EARLY_BASELINE }
        ?.value?.median?.let { ceil(it).toLong() }
    val preparation = defaultPreparation ?: learned
    val baseLead = defaultLead ?: preparation
    val recent = feedback.takeLast(5)
    val adjustment = recent.sumOf(ObligationFeedback::leadChange).coerceIn(-30, 30)
    val suppressed = recent.lastOrNull { it == ObligationFeedback.UNHELPFUL || it == ObligationFeedback.USEFUL } ==
        ObligationFeedback.UNHELPFUL
    return ObligationTiming(preparation, baseLead?.let { (it + adjustment).coerceIn(0, 360) },
        suppressed, adjustment, recent.lastOrNull())
}

internal fun assessObligationIntervention(
    deadline: Instant?,
    timing: ObligationTiming,
    settings: LifeInterventionSettings,
    now: Instant,
    zone: ZoneId,
    notices: List<LifeNotice> = emptyList(),
    existingReminderAt: Instant? = null,
    plannedCount: Int = 0,
): ObligationIntervention {
    if (deadline == null || deadline <= now)
        return ObligationIntervention(LifeInterventionDecision.NO_ACTION, "当前没有未到期且时间明确的事务。")
    if (settings.paused || LifeFindingKind.TIME_DEVIATION in settings.disabled)
        return ObligationIntervention(LifeInterventionDecision.NO_ACTION, "你已暂停这类主动建议。")
    if (timing.suppressed)
        return ObligationIntervention(LifeInterventionDecision.NO_ACTION, "最近的反馈表明这类提示没有帮助。")
    val lead = timing.leadMinutes
        ?: return ObligationIntervention(LifeInterventionDecision.SUGGEST, "准备时长证据不足。可填写自己的默认值或登记实际准备时间。")
    val at = deadline.minus(lead, ChronoUnit.MINUTES)
    if (at == existingReminderAt)
        return ObligationIntervention(LifeInterventionDecision.EXECUTE_AUTHORIZED, "该时间已有你明确设定的本机提醒。", at)
    if (at <= now)
        return ObligationIntervention(LifeInterventionDecision.SUGGEST, "计算出的提醒时间已过，可缩短提前量。")
    if (!settings.notificationOptIn)
        return ObligationIntervention(LifeInterventionDecision.SUGGEST, "主动通知已关闭，可在这里查看建议时间。", at)
    if (settings.dailyBudget <= plannedCount + notices.count { notice ->
            notice.at.atZone(zone).toLocalDate() == at.atZone(zone).toLocalDate()
        }) {
        return ObligationIntervention(LifeInterventionDecision.DEFER, "提醒日期的通知额度已满。", at)
    }
    val policy = InterventionPolicyEngine.decideNotice(LifeFindingKind.TIME_DEVIATION, "obligation-plan",
        true, true, settings, at, zone, notices.filter { it.at <= at })
    return when (policy) {
        LifeInterventionDecision.DEFER -> ObligationIntervention(policy, "建议时间处于安静时段、静音期或同类提示间隔内。", at)
        LifeInterventionDecision.REQUEST_CONFIRMATION -> ObligationIntervention(policy, "已算出提醒时间，等你确认后保存。", at)
        else -> ObligationIntervention(policy, "当前的干预偏好不允许建立这条提醒。", at)
    }
}

internal fun obligationPreparationEvents(snapshot: LifeSnapshot, category: String?): List<LifeEvent> =
    snapshot.events.filter { it.eventType == OBLIGATION_PREPARATION_SAMPLE &&
        (category == null || it.category == category) && it.evidenceKind == LifeEvidence.USER_REPORTED }

internal fun obligationPreparationByContext(
    snapshot: LifeSnapshot, category: String, aggregate: RoutineBaseline?, deadline: Instant?, now: Instant, zone: ZoneId,
): RoutineBaseline? {
    if (aggregate == null || deadline == null) return aggregate
    val weekend = deadline.atZone(zone).dayOfWeek in setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
    val group = if (weekend) "weekend" else "weekday"
    return TemporalFeatureEngine.analyze(obligationPreparationEvents(snapshot, category), now, snapshot.coverage)
        .firstOrNull { it.group == group && it.maturity >= LifeMaturity.EARLY_BASELINE } ?: aggregate
}

internal fun obligationFeedbackHistory(snapshot: LifeSnapshot, category: String, now: Instant): List<Pair<LifeEvent, ObligationFeedback>> =
    snapshot.events.filter { it.eventType == TIMING_FEEDBACK && it.category == category &&
        it.evidenceKind == LifeEvidence.USER_REPORTED && it.occurredAt in now.minus(LIFE_HISTORY_DAYS, ChronoUnit.DAYS)..now }
        .mapNotNull { event -> ObligationFeedback.entries.firstOrNull { it.name == event.label }?.let { event to it } }
        .sortedWith(compareBy({ it.first.occurredAt }, { it.first.eventId }))

internal fun obligationRoutineReview(snapshot: LifeSnapshot, baseline: RoutineBaseline?): ObligationRoutineReview? =
    baseline?.let { routine ->
        val reference = obligationReviewReference(routine)
        val label = snapshot.events.firstOrNull { it.eventType == ROUTINE_REVIEW && it.sourceReference == reference }?.label
        ObligationRoutineReview.entries.firstOrNull { it.name == label }
    }

private fun obligationReviewReference(baseline: RoutineBaseline): String =
    "obligation-routine:${baseline.id}:${lifeStableId(baseline.evidenceIds.sorted().joinToString("|"))}"

internal suspend fun recordObligationRoutineReview(
    store: LifeTwinStore, baseline: RoutineBaseline, review: ObligationRoutineReview, now: Instant = Instant.now(),
): Boolean {
    require(baseline.maturity >= LifeMaturity.EARLY_BASELINE && baseline.evidenceIds.isNotEmpty())
    return recordObligationChoice(store, ROUTINE_REVIEW, obligationReviewReference(baseline),
        baseline.category, review.name, now)
}

internal suspend fun recordObligationFeedback(
    store: LifeTwinStore, targetId: String, category: String, feedback: ObligationFeedback, now: Instant = Instant.now(),
): Boolean = recordObligationChoice(store, TIMING_FEEDBACK, "obligation-feedback:$targetId:$category", category, feedback.name, now)

private suspend fun recordObligationChoice(
    store: LifeTwinStore, type: String, reference: String, category: String?, value: String, now: Instant,
): Boolean {
    val event = LifeEvent(lifeStableId(reference), LifeDomain.HABIT, type, now, now, ZoneId.systemDefault(),
        LifeSource.MANUAL, reference, LifeEvidence.USER_REPORTED, shape = LifeEventShape.STATE_CHANGE,
        label = value, category = category)
    return store.record(event) || store.correct(event)
}
