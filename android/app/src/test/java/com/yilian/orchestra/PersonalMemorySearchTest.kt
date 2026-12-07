package com.yilian.orchestra

import java.io.File
import java.io.StringReader
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class PersonalMemorySearchTest {
    private val today = LocalDate.parse("2026-12-07")

    private fun memory(id: String, content: String, active: Boolean = true, vararg keywords: String) =
        PersonalRecord(id, PersonalRecordKind.Memory, content, keywords = keywords.toList(), active = active)

    @Test fun bm25RanksDistinctiveTermsAndFiltersInactivePastAndNonMemoryRecords() {
        val records = listOf(memory("brief", "设备临时维修", true, "Blender"),
            memory("long", "其他 blENdeR 信息很多 沟通 项目 复核 后续 其他提醒"),
            memory("expired", "Blender", true), memory("paused", "Blender", false),
            PersonalRecord("goal", PersonalRecordKind.Goal, "Blender"))
        val index = PersonalMemoryIndex(records, mapOf("expired" to today.minusDays(1)), today)
        assertEquals(listOf("brief", "long"), index.search("BLENDER").map { it.record.id })
        assertEquals(listOf("blender"), index.search("Blender").first().terms)
        assertTrue(index.search("没有命中的术语").isEmpty())
    }

    @Test fun actualDenseVectorsFindASemanticMatchWithoutCommonTerms() {
        val model = ChineseGlove.read(StringReader("看 1 0\n病 1 0\n医 1 0\n院 1 0\n旅 0 1\n游 0 1"),
            "fixture-2d", 2)
        val records = listOf(memory("trip", "旅游"), memory("clinic", "医院"))
        val withoutModel = PersonalMemoryIndex(records, emptyMap(), today)
        assertTrue(withoutModel.search("看病").isEmpty())
        val index = PersonalMemoryIndex(records, emptyMap(), today, model)
        val match = index.search("看病").single()
        assertEquals("clinic", match.record.id)
        assertTrue(match.terms.isEmpty())
        assertEquals(1.0, match.cosine ?: 0.0, 0.000001)
        assertEquals("fixture-2d", index.modelVersion)
        assertNull(model.embed("words outside the Chinese vocabulary"))

        val hybrid = PersonalMemoryIndex(records + memory("both", "医院看病"), emptyMap(), today, model)
        val first = hybrid.search("看病").first()
        assertEquals("both", first.record.id)
        assertTrue(first.terms.contains("看病"))
        assertTrue(first.cosine != null)
    }

    @Test fun evidenceRequiresMatchingExplicitGoalsAndRespectsActiveRules() {
        val records = listOf(
            PersonalRecord("goal", PersonalRecordKind.Goal, "影院 票价", PersonalTarget.LifeAtlas),
            PersonalRecord("preview", PersonalRecordKind.Goal, "影院 Blender 工程", PersonalTarget.TaskBridge),
            PersonalRecord("rule", PersonalRecordKind.Rule, "暂停涟桥", PersonalTarget.TaskBridge),
            PersonalRecord("preference", PersonalRecordKind.Preference, "影院 通知", PersonalTarget.SocialMirror),
        )
        val result = personalEvidenceSuggestions("影院", records).single()
        assertEquals(PersonalTarget.LifeAtlas, result.target)
        assertEquals(listOf("goal"), result.evidence.map { it.record.id })
        assertTrue(personalEvidenceSuggestions("", records).isEmpty())
    }

    @Test fun releasedWeightsFindChineseSemanticMatchOnTheHostCpu() {
        val path = System.getenv("YILIAN_GLOVE_MODEL_PATH")
        assumeTrue("Provide the pinned Chinese weights using YILIAN_GLOVE_MODEL_PATH", path != null)
        val model = File(requireNotNull(path)).bufferedReader().use {
            ChineseGlove.read(it, PERSONAL_EMBEDDING_VERSION, 300)
        }
        val index = PersonalMemoryIndex(listOf(memory("clinic", "医院诊疗"), memory("outing", "周末买票")),
            emptyMap(), today, model)
        val match = index.search("看病").single()
        assertEquals("clinic", match.record.id)
        assertTrue(match.terms.isEmpty())
        assertTrue((match.cosine ?: 0.0) > 0.4)
    }
}
