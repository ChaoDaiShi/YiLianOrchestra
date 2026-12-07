package com.yilian.orchestra

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalFabricTest {
    private val moment = Instant.parse("2026-12-07T12:00:00Z")

    @Test fun reminderProposalPreservesEffectAndRequiresApproval() {
        val proposal = personalReminderRun("one", "finding", "Review plan", moment, moment.minusSeconds(60))
        assertEquals("personal", proposal.authority)
        assertEquals("WAITING_APPROVAL", proposal.status)
        assertEquals(moment.toEpochMilli(), proposal.targetAt)
        assertEquals(proposal.id, personalReminderRun("one", "finding", "Review plan", moment, moment.minusSeconds(1)).id)
        assertNotEquals(proposal.id, personalReminderRun("two", "finding", "Review plan", moment, moment.minusSeconds(1)).id)
        assertNotEquals(proposal.id, personalReminderRun("one", "finding", "Review plan", moment.plusSeconds(60), moment).id)
    }

    @Test fun reminderProposalRejectsTargetThatAlreadyPassed() {
        assertThrows(IllegalArgumentException::class.java) {
            personalReminderRun("one", "finding", "Review plan", moment.minusSeconds(1), moment)
        }
    }

    @Test fun waitingApprovalExpiresAtTargetEvenAfterAdditionalPermissionPrompt() {
        val proposal = personalReminderRun("one", "finding", "Review plan", moment, moment.minusSeconds(60))
        assertEquals(FabricActionPhase.AUTHORIZED, proposal.approvalPhase(moment.minusSeconds(1).toEpochMilli(), null))
        assertEquals(FabricActionPhase.EXPIRED, proposal.approvalPhase(moment.toEpochMilli(), null))
        assertEquals(FabricActionPhase.EXPIRED,
            proposal.copy(status = "PERMISSION_REQUIRED").approvalPhase(moment.toEpochMilli(), null))
        assertEquals(FabricActionPhase.CANCELLED,
            proposal.approvalPhase(moment.minusSeconds(1).toEpochMilli(), FabricActionPhase.CANCELLED))
    }

    @Test fun authorizedReminderHasBoundedDeliveryWindowAndRechecksGrants() {
        val approved = moment.minusSeconds(60)
        val scheduled = personalReminderRun("one", "finding", "Review plan", moment, approved).copy(
            status = "SCHEDULED", approvedAt = approved.toEpochMilli(),
        )
        assertEquals(FabricActionPhase.SCHEDULED, scheduled.reminderDispatchPhase(approved.toEpochMilli(), null, true))
        assertEquals(FabricActionPhase.DISPATCHED, scheduled.reminderDispatchPhase(moment.plusSeconds(299).toEpochMilli(), null, true))
        assertEquals(FabricActionPhase.EXPIRED, scheduled.reminderDispatchPhase(moment.plusSeconds(300).toEpochMilli(), null, true))
        assertEquals(FabricActionPhase.FAILED, scheduled.reminderDispatchPhase(moment.toEpochMilli(), null, false))
        assertEquals(FabricActionPhase.CANCELLED,
            scheduled.reminderDispatchPhase(moment.toEpochMilli(), FabricActionPhase.CANCELLED, true))
        assertEquals(FabricActionPhase.CANCELLED,
            scheduled.copy(status = "CANCELLED").reminderDispatchPhase(moment.toEpochMilli(), null, true))
        assertEquals(FabricActionPhase.EXPIRED,
            scheduled.copy(approvedAt = moment.toEpochMilli()).reminderDispatchPhase(moment.toEpochMilli(), null, true))
    }

    @Test fun interruptedReminderUsesSystemEvidenceAndNeverReopensTheDispatch() {
        val created = moment.minusSeconds(60)
        val dispatched = personalReminderRun("one", "finding", "Review plan", moment, created).copy(
            status = "DISPATCHED", approvedAt = created.toEpochMilli(),
        )
        val unknown = dispatched.reconcileReminder(null)
        assertEquals(FabricActionPhase.UNKNOWN, unknown.phase)
        assertEquals(null, unknown.receiptKind)
        assertEquals(FabricActionPhase.UNKNOWN, unknown.reminderDispatchPhase(moment.toEpochMilli(), null, true))
        val acknowledged = dispatched.reconcileReminder(moment.toEpochMilli())
        assertEquals(FabricActionPhase.ACKNOWLEDGED, acknowledged.phase)
        assertEquals(PersonalFabricReceiptKind.SYSTEM_ACCEPTED, acknowledged.receiptKind)
        assertEquals(acknowledged, acknowledged.reconcileReminder(null))
        assertEquals(FabricActionPhase.ACKNOWLEDGED, dispatched.copy(status = "EXECUTED").phase)
    }

    @Test fun changedOrCompletedTaskCannotBeRescheduledWithAnOldApproval() {
        val prior = AssistantEntry("task", "task", "Study", "2026-12-07T13:00:00+01:00", "2026-12-07T14:00:00+01:00")
        val run = personalRescheduleRun("one", "conflict", prior, moment.plusSeconds(7200), moment.plusSeconds(10800), moment)
        assertTrue(run.matchesOriginal(prior))
        assertFalse(run.matchesOriginal(prior.copy(status = "done")))
        assertFalse(run.matchesOriginal(prior.copy(startAt = "2026-12-07T13:30:00+01:00")))
        assertEquals(prior.startAt, run.originalStart)
        val written = run.changedEntry(prior)
        assertEquals(prior, run.restoreEntry(written))
        assertEquals(null, run.restoreEntry(written.copy(endAt = prior.endAt)))
        val legacy = run.copy(status = "EXECUTED", receiptAt = moment.toEpochMilli())
        assertTrue(legacy.canUndo)
        assertEquals(PersonalFabricReceiptKind.LOCAL_STATE_VERIFIED, legacy.receiptKind)
        assertEquals(FabricActionPhase.REVERTED, legacy.copy(status = "CANCELLED").phase)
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
        assertEquals(verified, verified.bridgeProgress("task", BridgeStatus.VERIFIED, moment.plusSeconds(10)))
    }
}
