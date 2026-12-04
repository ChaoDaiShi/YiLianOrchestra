package com.yilian.orchestra

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoalConflictTest {
    @Test
    fun conflictRefreshesOnceAndPromptsForExplicitResubmission() = runBlocking {
        var reads = 0
        val notice = refreshGoalConflict("目标版本已更新，请刷新后重试") { reads++ }

        assertEquals(1, reads)
        assertTrue(notice.contains("目标版本已更新"))
        assertTrue(notice.contains("已同步最新目标"))
        assertTrue(notice.contains("核对后再提交"))
        assertFalse(notice.contains("请刷新后重试"))
    }

    @Test
    fun unavailableSnapshotPromptsForManualRefresh() = runBlocking {
        val notice = refreshGoalConflict("候选时间已失效") { throw IOException("offline") }

        assertTrue(notice.contains("候选时间已失效"))
        assertTrue(notice.contains("请先刷新目标"))
    }
}
