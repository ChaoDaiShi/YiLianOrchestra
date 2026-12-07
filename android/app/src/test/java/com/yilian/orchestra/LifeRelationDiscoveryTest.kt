package com.yilian.orchestra

import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LifeRelationDiscoveryTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val first = Instant.parse("2027-01-02T00:00:00Z")
    private val now = first.plus(5, ChronoUnit.DAYS)

    @Test
    fun proposesRepeatedCrossDomainSequenceFromIndependentDays() {
        val events = (0L..2L).flatMap { day -> listOf(
            observation(day, 0, LifeDomain.DIGITAL, LifeEventTypes.APP_USAGE),
            observation(day, 30, LifeDomain.LEARNING, LifeEventTypes.TASK),
        ) }
        val candidate = LifeRelationDiscovery.discover(events, now).single()
        assertEquals(LifeRelationKind.REPEATED_SEQUENCE, candidate.kind)
        assertEquals(LifeDomain.DIGITAL, candidate.fromDomain)
        assertEquals(LifeDomain.LEARNING, candidate.toDomain)
        assertEquals(3, candidate.observations)
        assertEquals(events.map { it.eventId }.toSet(), candidate.evidenceIds.toSet())
        assertEquals(LifeRelationStatus.PROPOSED, candidate.status)
        assertEquals(first.plus(30, ChronoUnit.DAYS), candidate.validUntil)
        assertEquals(candidate.id, LifeRelationDiscovery.discover(events.reversed(), now.plusSeconds(60)).single().id)
    }

    @Test
    fun duplicatesPlannedAndLateObservationsDoNotCreateIndependentSupport() {
        val firstDay = observation(0, 0, LifeDomain.DIGITAL, LifeEventTypes.APP_USAGE)
        val second = observation(0, 30, LifeDomain.LEARNING, LifeEventTypes.TASK)
        val duplicates = (1..4).flatMap { copy -> listOf(
            firstDay.copy(eventId = "usage-$copy"), second.copy(eventId = "task-$copy"),
        ) }
        val planned = listOf(observation(1, 0, LifeDomain.DIGITAL, LifeEventTypes.APP_USAGE),
            observation(1, 30, LifeDomain.LEARNING, LifeEventTypes.TASK).copy(evidenceKind = LifeEvidence.PLANNED))
        val late = listOf(observation(2, 0, LifeDomain.DIGITAL, LifeEventTypes.APP_USAGE),
            observation(2, 30, LifeDomain.LEARNING, LifeEventTypes.TASK).copy(observedAt = now.plusSeconds(1)))
        val expired = listOf(observation(3, 0, LifeDomain.DIGITAL, LifeEventTypes.APP_USAGE),
            observation(3, 30, LifeDomain.LEARNING, LifeEventTypes.TASK).copy(retentionUntil = now))
        assertTrue(LifeRelationDiscovery.discover(duplicates + planned + late + expired, now).isEmpty())
    }

    @Test
    fun identifiesObservedTravelDurationVariationWithinATimeBand() {
        val events = listOf(15.0, 30.0, 55.0).mapIndexed { day, minutes ->
            observation(day.toLong(), 0, LifeDomain.TRAVEL, LifeEventTypes.TRAVEL).copy(
                shape = LifeEventShape.DURATION, value = minutes, unit = "minutes", category = "metro",
            )
        }
        val candidate = LifeRelationDiscovery.discover(events, now).single()
        assertEquals(LifeRelationKind.DURATION_VARIATION, candidate.kind)
        assertEquals(3, candidate.observations)
        assertEquals(LifeDomain.TRAVEL, candidate.toDomain)
        assertTrue(candidate.explanation.contains("metro"))
        assertTrue(LifeRelationDiscovery.discover(events, now.plus(40, ChronoUnit.DAYS)).isEmpty())
    }

    private fun observation(day: Long, offset: Long, domain: LifeDomain, type: String): LifeEvent {
        val at = first.plus(day, ChronoUnit.DAYS).plus(offset, ChronoUnit.MINUTES)
        val id = "${domain.code}-$day-$offset"
        return LifeEvent(id, domain, type, at, at.plus(1, ChronoUnit.HOURS), zone,
            LifeSource.MANUAL, id, LifeEvidence.DIRECT_OBSERVATION)
    }
}
