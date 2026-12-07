package com.yilian.orchestra

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalFabricTest {
    private val moment = Instant.parse("2026-12-07T12:00:00Z")

    @Test fun reminderProposalPreservesEffectAndRequiresApproval() {
        val proposal = personalReminderRun("one", "finding", "Review plan", moment, moment.minusSeconds(60))
        assertEquals("personal", proposal.authority)
        assertEquals("WAITING_APPROVAL", proposal.status)
        assertEquals(moment.toEpochMilli(), proposal.targetAt)
        assertEquals(proposal.id, personalReminderRun("one", "finding", "Review plan", moment, moment).id)
        assertNotEquals(proposal.id, personalReminderRun("two", "finding", "Review plan", moment, moment).id)
        assertNotEquals(proposal.id, personalReminderRun("one", "finding", "Review plan", moment.plusSeconds(60), moment).id)
    }

    @Test fun changedOrCompletedTaskCannotBeRescheduledWithAnOldApproval() {
        val prior = AssistantEntry("task", "task", "Study", "2026-12-07T13:00:00+01:00", "2026-12-07T14:00:00+01:00")
        val run = personalRescheduleRun("one", "conflict", prior, moment.plusSeconds(7200), moment.plusSeconds(10800), moment)
        assertTrue(run.matchesOriginal(prior))
        assertFalse(run.matchesOriginal(prior.copy(status = "done")))
        assertFalse(run.matchesOriginal(prior.copy(startAt = "2026-12-07T13:30:00+01:00")))
        assertEquals(prior.startAt, run.originalStart)
    }

    @Test fun bridgeReceiptRequiresVerifiedTaskState() {
        val started = personalBridgeRun("owner", "resource-event", "request", "Scene.blend", moment)
        assertEquals("personal", started.authority)
        assertEquals("resource-event", started.findingId)
        assertEquals("BRIDGE_QUEUED", started.status)
        val pending = started.bridgeProgress("task", BridgeStatus.APPROVAL_REQUIRED, moment)
        assertEquals("BRIDGE_APPROVAL_REQUIRED", pending.status)
        assertEquals(null, pending.receiptAt)
        val verified = pending.bridgeProgress("task", BridgeStatus.VERIFIED, moment.plusSeconds(5))
        assertEquals("task", verified.entryId)
        assertEquals(moment.plusSeconds(5).toEpochMilli(), verified.receiptAt)
    }
}
