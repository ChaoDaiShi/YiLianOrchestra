package com.yilian.orchestra

import java.time.OffsetDateTime
import org.junit.Assert.*
import org.junit.Test

class PrivateAssistantTest {
    private val now = OffsetDateTime.parse("2026-12-05T10:00:00+08:00")

    @Test fun collectsMissingTimeLocally() {
        val first = privateAssistantTurn("帮我安排项目会", null, now)!!
        assertNull(first.action)
        val next = privateAssistantTurn("明天下午三点，半小时", first.draft, now)!!
        assertEquals("项目会", next.action!!.title)
        assertEquals("2026-12-06T15:00:00+08:00", next.action!!.startAt)
        assertEquals("2026-12-06T15:30:00+08:00", next.action!!.endAt)
    }

    @Test fun privateReviewDoesNotNeedServerDraft() {
        assertEquals("review", privateAssistantTurn("今天有什么安排", null, now)!!.operation)
        assertNull(privateAssistantTurn("明天下午3点和大家开读书会", null, now))
    }
}
