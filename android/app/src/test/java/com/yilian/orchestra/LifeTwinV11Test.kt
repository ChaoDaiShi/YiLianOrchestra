package com.yilian.orchestra

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class LifeTwinV11Test {
    private val utc = ZoneId.of("UTC")
    private val now = Instant.parse("2026-12-07T23:30:00Z")

    @Test fun evaluatesObservedMinutesDuringOpenNightAgainstExplicitGoal() {
        val event = usage(0, "2026-12-07T22:00:00Z", 50)
        val goal = LifePreference("goal", LifeDomain.DIGITAL, LifePreferenceKind.GOAL,
            LifePreferenceKeys.NIGHT_USAGE, "夜间使用目标", 30.0, "minutes")
        val snapshot = LifeSnapshot(events = listOf(event), preferences = listOf(goal))
        val finding = LifeForecastEngine.evaluate(snapshot, now, utc).single()
        assertTrue(finding.explanation.contains("已观察"))
        assertEquals(listOf(event.eventId), finding.evidenceIds)
        assertEquals(Instant.parse("2026-12-08T06:00:00Z"), finding.windowEnd)
        assertTrue(LifeForecastEngine.evaluate(snapshot.copy(events = emptyList()), now, utc).isEmpty())
    }

    @Test fun repeatedScreenSessionsContributeOnlyOneObservationDay() {
        val rows = (0..15).map { usage(it, "2026-12-07T22:00:00Z", 30 + it) }
        val baseline = TemporalFeatureEngine.analyze(rows, now).first { it.group == "all" }
        assertEquals(16, baseline.sampleCount)
        assertEquals(1, baseline.observedDays)
        assertEquals(0.5, baseline.effectiveSamples, 0.0)
        assertEquals(LifeMaturity.EARLY_OBSERVATION, baseline.maturity)
    }

    @Test fun coveringOverlappingIntervalsDoesNotCountMissingHoursAsObserved() {
        fun at(time: String) = Instant.parse("2026-12-07T${time}:00Z")
        val windows = listOf(
            ObservationCoverage(LifeSource.APP_USAGE, at("08:00"), at("12:00"), CoverageStatus.OBSERVED, at("12:00")),
            ObservationCoverage(LifeSource.APP_USAGE, at("10:00"), at("13:00"), CoverageStatus.OBSERVED, at("13:00")),
            ObservationCoverage(LifeSource.APP_USAGE, at("13:00"), at("17:00"), CoverageStatus.UNAVAILABLE, at("17:00")),
        )
        val quality = coverageQuality(windows, at("08:00"), at("18:00"), utc)
        assertEquals(0.5, quality.completeness!!, 0.0)
        assertEquals(1, quality.observedDays)
        assertEquals(1, quality.missing.size)
        assertEquals(at("13:00"), quality.missing.single().start)
    }

    @Test fun policyRespectsQuietHoursBudgetAndExplicitDecision() {
        val rule = LifeInterventionSettings(quietFrom = LocalTime.of(22, 0), quietUntil = LocalTime.of(7, 0), dailyBudget = 1)
        val event = usage(0, "2026-12-07T22:00:00Z", 50)
        val goal = LifePreference("goal", LifeDomain.DIGITAL, LifePreferenceKind.GOAL,
            LifePreferenceKeys.NIGHT_USAGE, "夜间使用目标", 30.0, "minutes")
        val finding = LifeForecastEngine.evaluate(LifeSnapshot(events = listOf(event), preferences = listOf(goal)), now, utc).single()
        assertEquals(LifeInterventionDecision.DEFER, InterventionPolicyEngine.decide(finding, rule, now, utc))
        assertEquals(LifeInterventionDecision.NO_ACTION, InterventionPolicyEngine.decide(finding, rule, now, utc, dismissed = true))
        assertEquals(LifeInterventionDecision.EXECUTE_AUTHORIZED,
            InterventionPolicyEngine.decide(finding, rule, now, utc, authorized = true))
        val morning = Instant.parse("2026-12-08T08:00:00Z")
        val oneNotice = LifeNotice("older-advice", finding.kind, morning.minusSeconds(60))
        assertEquals(LifeInterventionDecision.DEFER,
            InterventionPolicyEngine.decide(finding, rule, morning, utc, notices = listOf(oneNotice)))
        assertEquals(LifeInterventionDecision.NO_ACTION,
            InterventionPolicyEngine.decide(finding, rule, morning, utc,
                notices = listOf(oneNotice.copy(predictionId = finding.id))))
        assertEquals(LifeInterventionDecision.NO_ACTION,
            InterventionPolicyEngine.decide(finding, rule.copy(paused = true), morning, utc))
    }

    private fun usage(id: Int, at: String, length: Int): LifeEvent {
        val start = Instant.parse(at)
        return LifeEvent(id.toString(), LifeDomain.DIGITAL, LifeEventTypes.APP_USAGE, start, now, utc,
            LifeSource.APP_USAGE, "screen-$id", LifeEvidence.PROXY_OBSERVATION, LifeEventShape.INTERVAL,
            start.plusSeconds(60L * length), unit = "minutes", confidence = 1.0)
    }
}
