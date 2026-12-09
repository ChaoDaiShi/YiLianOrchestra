package com.yilian.orchestra

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ObligationInterventionTest {
    private val now = Instant.parse("2026-12-10T10:00:00Z")
    private val settings = LifeInterventionSettings(notificationOptIn = true)
    private val deadline = now.plusSeconds(3600)

    private fun assess(
        timing: ObligationTiming = ObligationTiming(20, 20, false, 0, null),
        preferences: LifeInterventionSettings = settings,
        reminder: Instant? = null,
        occupied: Int = 0,
    ) = assessObligationIntervention(deadline, timing, preferences, now, ZoneOffset.UTC,
        existingReminderAt = reminder, plannedCount = occupied)

    @Test fun recommendsOnlyFromEvidenceOrAnExplicitDefaultAndRequiresApproval() {
        assertEquals(LifeInterventionDecision.SUGGEST, assess(ObligationTiming(null, null, false, 0, null)).decision)
        val proposed = assess()
        assertEquals(LifeInterventionDecision.REQUEST_CONFIRMATION, proposed.decision)
        assertEquals(deadline.minusSeconds(1200), proposed.remindAt)
        assertEquals(LifeInterventionDecision.EXECUTE_AUTHORIZED, assess(reminder = proposed.remindAt).decision)
        assertEquals(LifeInterventionDecision.SUGGEST, assess(preferences = settings.copy(notificationOptIn = false)).decision)
    }

    @Test fun respectsQuietHoursBudgetPauseAndUnhelpfulFeedback() {
        assertEquals(LifeInterventionDecision.DEFER, assess(preferences = settings.copy(dailyBudget = 0)).decision)
        assertEquals(LifeInterventionDecision.DEFER, assess(occupied = 2).decision)
        assertEquals(LifeInterventionDecision.DEFER, assess(preferences = settings.copy(
            quietFrom = LocalTime.of(10, 0), quietUntil = LocalTime.of(11, 0))).decision)
        assertEquals(LifeInterventionDecision.NO_ACTION, assess(preferences = settings.copy(paused = true)).decision)
        assertEquals(LifeInterventionDecision.NO_ACTION, assess(ObligationTiming(20, 20, true, 0, ObligationFeedback.UNHELPFUL)).decision)
        val late = assess(ObligationTiming(20, 90, false, 0, null))
        assertEquals(LifeInterventionDecision.SUGGEST, late.decision)
        assertNull(late.remindAt)
    }

    @Test fun feedbackChangesLaterLeadAndAnUnhelpfulSuggestionCanBeRestored() {
        val early = obligationTiming(null, 20, null, listOf(ObligationFeedback.TOO_EARLY), rejected = false)
        val late = obligationTiming(null, 20, null, listOf(ObligationFeedback.TOO_LATE), rejected = false)
        assertEquals(15L, early.leadMinutes)
        assertEquals(25L, late.leadMinutes)
        assertEquals(assessmentAt(15), assess(early).remindAt)
        assertEquals(assessmentAt(25), assess(late).remindAt)
        assertEquals(true, obligationTiming(null, 20, null, listOf(ObligationFeedback.UNHELPFUL), false).suppressed)
        assertEquals(false, obligationTiming(null, 20, null, listOf(ObligationFeedback.UNHELPFUL, ObligationFeedback.USEFUL), false).suppressed)
    }

    @Test fun learnedPreparationNeedsMultipleIndependentObservationsAndHonorsRoutineRejection() {
        val reported = listOf(30.0, 20.0, 10.0).mapIndexed { index, minutes ->
            val at = now.minus(index.toLong() + 1, ChronoUnit.DAYS)
            LifeEvent("e$index", LifeDomain.HABIT, OBLIGATION_PREPARATION_SAMPLE, at, at, ZoneOffset.UTC,
                LifeSource.MANUAL, "source-$index", LifeEvidence.USER_REPORTED, value = minutes,
                unit = "minutes", category = "课程")
        }
        val early = TemporalFeatureEngine.analyze(reported.take(1), now).first { it.group == "all" }
        val baseline = TemporalFeatureEngine.analyze(reported, now).first { it.group == "all" }
        assertEquals(LifeMaturity.EARLY_OBSERVATION, early.maturity)
        assertNull(obligationTiming(early, null, null, emptyList(), false).preparationMinutes)
        assertEquals(3, baseline.observedDays)
        assertEquals(20L, obligationTiming(baseline, null, null, emptyList(), false).preparationMinutes)
        assertNull(obligationTiming(baseline, null, null, emptyList(), true).preparationMinutes)
    }

    private fun assessmentAt(minutes: Long) = deadline.minusSeconds(minutes * 60)
}
