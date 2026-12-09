package com.yilian.orchestra

import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class ObligationComparisonAndroidTest {
    private data class Message(val label: String, val text: String, val action: String, val separate: Boolean = false)

    @Test fun measuresReviewedMergesAndEvidenceInThePersistedObligationFlow() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("orchestra_experiments") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sync = OrchestraSync.get(context)
        val daily = DailyStore(context)
        val profile = daily.currentProfile()
        check(profile == LOCAL_ASSISTANT_PROFILE) { "用未登录的隔离 Android 测试档案运行对照实验。" }
        val zone = ZoneId.of("Asia/Shanghai")
        val sourceDay = Instant.now().atZone(zone).toLocalDate().minusDays(1)
        val now = sourceDay.atTime(8, 0).atZone(zone).toInstant()
        val token = UUID.randomUUID().toString().take(8)
        val sharedTitle = "调研报告 $token"
        val surveyTitle = "选题问卷 $token"
        val surveyAlias = "选题调查问卷 $token"
        val initialReportTime = sourceDay.plusDays(1).atTime(18, 0).atZone(zone).toOffsetDateTime()
        val adjustedReportTime = sourceDay.plusDays(2).atTime(20, 0).atZone(zone).toOffsetDateTime()
        val unrelatedReportTime = sourceDay.atTime(15, 0).atZone(zone).toOffsetDateTime()
        val surveyTime = sourceDay.plusDays(2).atTime(16, 0).atZone(zone).toOffsetDateTime()
        val initialReport = "请提交$sharedTitle，明天18:00前。地点：甲楼，材料：甲附件，提交方式：甲平台。"
        val fixtures = listOf(
            Message("report-a", initialReport, "CREATE"),
            Message("report-a", initialReport, "CREATE"),
            Message("report-a", "${sharedTitle}截止时间调整为后天20:00。", "CHANGE"),
            Message("report-a", "取消提交$sharedTitle。", "CANCEL"),
            Message("report-b", "请提交$sharedTitle，今天15:00前。地点：乙楼，材料：乙附件，提交方式：乙平台。", "CREATE", separate = true),
            Message("survey", "请提交$surveyTitle，明天17:00前。地点：丙楼，材料：丙附件，提交方式：丙平台。", "CREATE"),
            Message("survey", "${surveyAlias}截止时间调整为后天16:00。", "CHANGE"),
        )
        val intakeIds = linkedSetOf<String>()
        val entryIds = linkedSetOf<String>()
        val tracked = linkedMapOf<String, AssistantEntry>()
        val associations = mutableListOf<Pair<String, String>>()
        val sources = linkedMapOf<String, Pair<DailyIntake, ObligationDraft>>()
        var unauthorizedUpdates = 0
        try {
            for ((index, sample) in fixtures.withIndex()) {
                val at = now.plusSeconds(index.toLong())
                val ref = "obligation-comparison-$token-$index"
                val draft = PersonalTaskIngestion.extract(sample.text, at.atZone(zone))
                val current = tracked.mapValues { (_, task) -> sync.assistantDao.find(task.id) }
                val imported = checkNotNull(daily.importText(profile,
                    IntakeText("合成对照样本", "obligation.comparison", ref, "", sample.text, at, "USER_SHARED", zone = zone), at))
                intakeIds += imported.id
                sources[ref] = imported to draft
                assertEquals("action $index", sample.action, imported.fields().getString("action"))
                assertNull("new evidence must wait for review", imported.entryId)
                val touched = current.values.filterNotNull().any { task -> sync.assistantDao.find(task.id) != task }
                if (touched) unauthorizedUpdates++
                val target = tracked[sample.label]
                if (sample.action in setOf("CHANGE", "CANCEL")) {
                    val unapproved = runCatching {
                        daily.confirm(profile, imported.id, imported.revision,
                            IntakeReview(checkNotNull(draft.title), draft.deadline, draft.location, draft.materials, null), at)
                    }
                    assertTrue("an amendment requires explicit association", unapproved.isFailure)
                }
                val entry = daily.confirm(profile, imported.id, imported.revision,
                    IntakeReview(target?.title ?: checkNotNull(draft.title), draft.deadline, draft.location, draft.materials,
                        null, targetId = target?.id, splitNew = sample.separate, expectedTarget = target), at)
                entryIds += entry.id
                tracked[sample.label] = entry
                associations += sample.label to entry.id
            }
            assertNotEquals(tracked.getValue("report-a").id, tracked.getValue("report-b").id)
            val expected = mapOf(
                "report-a" to ("canceled" to adjustedReportTime),
                "report-b" to ("active" to unrelatedReportTime),
                "survey" to ("active" to surveyTime),
            )
            val baseline = fixtures.zip(sources.values).filter { it.first.action == "CREATE" }
                .distinctBy { it.first.label }.associate { (message, source) ->
                    message.label to ("active" to source.second.deadline)
                }
            assertEquals(initialReportTime, baseline.getValue("report-a").second)
            val baselineStatus = expected.count { (key, gold) -> baseline.getValue(key).first == gold.first }
            val baselineCombined = expected.count { (key, gold) -> baseline.getValue(key) == gold }
            var measuredStatus = 0
            var measuredCombined = 0
            var supported = 0
            var fieldsMeasured = 0
            var appliedChanges = 0
            val reopened = PrivateDatabase.open(context)
            try {
                for ((key, gold) in expected) {
                    val id = tracked.getValue(key).id
                    val entry = checkNotNull(reopened.assistantDao().find(id))
                    val deadline = entry.startAt?.let(OffsetDateTime::parse)
                    if (entry.status == gold.first) measuredStatus++
                    if ((entry.status to deadline) == gold) measuredCombined++
                    val versions = reopened.obligationDao().revisions(id).first()
                    val linked = reopened.dailyDao().linked(profile, id).map(DailyIntake::id).toSet()
                    assertEquals(associations.count { it.second == id }, versions.size)
                    val after = JSONObject(versions.first().after)
                    val citation = after.getJSONObject("field_evidence")
                    for (field in listOf("title", "deadline_at", "location", "required_materials", "submission_method")) {
                        fieldsMeasured++
                        val value = after.dailyText(field) ?: continue
                        val proof = citation.optJSONObject(field) ?: continue
                        val found = sources[proof.optString("source_reference")] ?: continue
                        if (found.first.id in linked && found.first.contentDigest == proof.optString("content_digest") &&
                            proof.optString("origin") == "RULE_EXTRACTED" && found.second.encode().dailyText(field) == value) supported++
                    }
                    for (version in versions) {
                        val original = sources.values.firstOrNull { it.first.id == version.evidenceId }?.second ?: continue
                        if (original.action == "CHANGE" &&
                            JSONObject(version.before).dailyText("deadline_at") != JSONObject(version.after).dailyText("deadline_at") &&
                            JSONObject(version.after).dailyText("deadline_at") == original.deadline?.toString()) appliedChanges++
                    }
                }
            } finally {
                reopened.close()
            }
            val pairs = associations.indices.flatMap { i -> (i + 1 until associations.size).map { j -> i to j } }
            val actualPairs = pairs.count { (i, j) -> associations[i].first == associations[j].first }
            val mergedPairs = pairs.count { (i, j) -> associations[i].second == associations[j].second }
            val correctPairs = pairs.count { (i, j) ->
                associations[i].first == associations[j].first && associations[i].second == associations[j].second
            }
            val changes = fixtures.count { it.action == "CHANGE" }
            println("OBLIGATION_EXPERIMENT_17 model=A_independent_messages status_correct=$baselineStatus/${expected.size} " +
                "status_and_deadline_correct=$baselineCombined/${expected.size} approved_deadline_updates=0/$changes")
            println("OBLIGATION_EXPERIMENT_17 model=C_persisted_user_review status_correct=$measuredStatus/${expected.size} " +
                "status_and_deadline_correct=$measuredCombined/${expected.size} approved_deadline_updates=$appliedChanges/$changes " +
                "approved_merge_precision=$correctPairs/$mergedPairs approved_merge_recall=$correctPairs/$actualPairs " +
                "unapproved_task_overwrites=$unauthorizedUpdates/${fixtures.size} source_supported_fields=$supported/$fieldsMeasured")
            assertEquals(expected.size, measuredCombined)
            assertEquals(changes, appliedChanges)
            assertEquals(actualPairs, correctPairs)
            assertEquals(mergedPairs, correctPairs)
            assertEquals(0, unauthorizedUpdates)
            assertEquals(fieldsMeasured, supported)
        } finally {
            for (id in intakeIds) daily.deleteHistory(profile, id)
            for (id in entryIds) sync.assistantDao.delete(profile, id)
        }
    }
}
