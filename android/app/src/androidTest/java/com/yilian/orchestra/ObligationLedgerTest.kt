package com.yilian.orchestra

import android.content.ContentValues
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ObligationLedgerTest {
    @Test fun readsBackOneObligationAfterCorrectionAndProgressReport() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val daily = DailyStore(context)
        val store = ObligationStore(context)
        val profile = daily.currentProfile()
        val title = "大学物理测量报告 " + UUID.randomUUID().toString().take(6)
        val now = Instant.now()
        val due = OffsetDateTime.now().plusDays(7).withNano(0)
        val first = checkNotNull(daily.importText(profile, IntakeText("课程分享", "os.share", UUID.randomUUID().toString(),
            "", "请提交$title，材料：实验附件，提交方式：校内平台", now, "USER_SHARED"), now))
        val entry = daily.confirm(profile, first.id, first.revision, IntakeReview(title, due, "教学楼", "实验附件", null), now)
        val amendment = checkNotNull(daily.importText(profile, IntakeText("课程分享", "os.share", UUID.randomUUID().toString(),
            "", "${title}截止时间调整为下周三", now, "USER_SHARED"), now))
        val after = due.plusDays(1)
        val revised = daily.confirm(profile, amendment.id, amendment.revision,
            IntakeReview(title, after, "", "", null, entry.id), now.plusSeconds(1))
        assertEquals(entry.id, revised.id)
        assertEquals(entry.details, revised.details)
        store.report(profile, entry.id, "submitted", "本人报告已提交")
        val proofText = "实验报告提交记录\n"
        val resolver = context.contentResolver
        val proofUri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "用户提交凭证-${entry.id}.txt")
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
        }))
        try {
            checkNotNull(resolver.openOutputStream(proofUri)).use { it.write(proofText.toByteArray(Charsets.UTF_8)) }
            store.addFile(profile, entry.id, proofUri)
        } finally {
            resolver.delete(proofUri, null, null)
        }
        val view = checkNotNull(store.observe(profile, entry.id).first())
        assertEquals("submitted", view.entry.status)
        assertEquals(after.toString(), view.entry.startAt)
        assertEquals(setOf(first.id, amendment.id), view.events.map { it.id }.toSet())
        assertEquals(3, view.revisions.size)
        val change = view.revisions.single { it.evidenceId == amendment.id }
        assertEquals(due.toString(), JSONObject(change.before).getString("deadline_at"))
        assertEquals(after.toString(), JSONObject(change.after).getString("deadline_at"))
        assertTrue(view.proofs.any { it.source == "USER_REPORT" && it.entryStatus == "submitted" })
        assertFalse(view.proofs.any { it.source == "EXTERNAL_RECEIPT" })
        val proof = view.proofs.single { it.source == "USER_FILE" }
        assertEquals(digestText(proofText), proof.digest)
        assertTrue(store.inspectFile(profile, entry.id, proof))
        store.saveWorkspace(profile, view, view.workspace.copy(
            steps = listOf(ObligationStep("check", "检查文件", 10, proofIds = setOf(proof.id))),
        ))
        val reopened = PrivateDatabase.open(context)
        try {
            assertEquals(after.toString(), reopened.assistantDao().find(entry.id)?.startAt)
            assertEquals(3, reopened.obligationDao().revisions(entry.id).first().size)
            assertTrue(reopened.obligationDao().proofs(entry.id).first().contains(proof))
            assertTrue(reopened.obligationDao().savedWorkspace(entry.id)?.payload?.contains(proof.id) == true)
        } finally {
            reopened.close()
        }
    }

    @Test fun persistsAppliedStepsThenRevokesTheReminderWhenACourseConflicts() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val daily = DailyStore(context)
        val store = ObligationStore(context)
        val sync = OrchestraSync.get(context)
        val profile = daily.currentProfile()
        val start = OffsetDateTime.now().plusHours(2).withNano(0)
        val task = AssistantEntry(UUID.randomUUID().toString(), "task", "实验附件核对", start.plusHours(3).toString(), profile = profile)
        daily.saveManual(profile, task)
        val before = checkNotNull(store.observe(profile, task.id).first())
        val draft = before.workspace.copy(earliestStart = start.toInstant(),
            steps = listOf(ObligationStep("read", "核对附件", 30), ObligationStep("write", "填写结果", 20, setOf("read"))))
        assertEquals(1, store.applyPlan(profile, before, draft))
        val stored = checkNotNull(store.observe(profile, task.id).first())
        assertEquals(draft, stored.workspace)
        val reminderId = DailyStore.departureId(task.id, "start")
        assertEquals("active", sync.assistantDao.find(reminderId)?.status)
        val lecture = AssistantEntry(UUID.randomUUID().toString(), "agenda", "临时课程",
            start.toString(), start.plusHours(1).toString(), profile = profile)
        daily.saveManual(profile, lecture)
        assertEquals("canceled", sync.assistantDao.find(reminderId)?.status)
        val changed = checkNotNull(store.observe(profile, task.id).first())
        assertTrue(changed.proofs.any { it.source == "INTERNAL_PLAN_INVALIDATED" && it.label.contains(lecture.title) })
        val alternative = store.plan(changed, sync.assistantDao.entries(profile).first())
        assertTrue(alternative.feasible)
        assertEquals(start.plusHours(1).toInstant(), alternative.placements.first().start)
    }
}
