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
        val pending = privateAssistantTurn("今天哪些任务还没完成", null, now)!!
        assertEquals("pending", pending.operation)
        assertEquals("2026-12-05", pending.value)
        assertNull(privateAssistantTurn("明天下午3点和大家开读书会", null, now))
    }

    @Test fun aVagueAgendaKeepsTheDayWhileAskingForTitle() {
        val draft = privateAssistantTurn("帮我安排明天上午的事情", null, now)!!
        assertNull(draft.action)
        assertTrue(draft.text.contains("叫什么"))
        val waiting = privateAssistantTurn("校对出版原稿，上午9点", draft.draft, now)!!
        assertNull(waiting.action)
        assertTrue(waiting.text.contains("持续时长"))
        val entry = privateAssistantTurn("半小时", waiting.draft, now)!!.action!!
        assertEquals("2026-12-06T09:00:00+08:00", entry.startAt)
    }

    @Test fun trafficAndNewPurchaseLeaveAnInProgressPrivateDraft() {
        val draft = privateAssistantTurn("帮我安排项目会", null, now)!!.draft
        assertNull(privateAssistantTurn("开车从天府广场到成都东站大概多久？", draft, now))
        assertNull(privateAssistantTurn("天府广场到成都东站现在堵不堵？", draft, now))
        assertNull(privateAssistantTurn("我要购买1瓶果汁", draft, now))
        assertNotNull(privateAssistantTurn("安排买证件夹", null, now))
    }

    @Test fun cinemaQuestionsLeaveThePrivateDraft() {
        val draft = privateAssistantTurn("帮我安排项目会", null, now)!!.draft
        assertNull(privateAssistantTurn("IMAX 和杜比影院有什么差异？", draft, now))
        assertNull(privateAssistantTurn("今天有什么影厅？IMAX 和普通厅怎么选？", draft, now))
        assertNull(privateAssistantTurn("普通厅和 IMAX 哪个划算？预算 100 元", draft, now))
    }

    @Test fun holidayAndExplanationQuestionsDoNotTurnIntoPrivateAgendaWrites() {
        val draft = privateAssistantTurn("帮我安排项目会", null, now)!!.draft
        assertNull(privateAssistantTurn("读取日历，告诉我明年的假期", draft, now))
        assertNull(privateAssistantTurn("明年春节放假怎么安排？", draft, now))
        assertNull(privateAssistantTurn("解释什么是细胞呼吸", draft, now))
        assertEquals("reminder", privateAssistantTurn("明天上午九点提醒我准备春节假期", null, now)!!.action?.type)
    }

    @Test fun aCinemaTicketReminderStaysLocal() {
        val reply = privateAssistantTurn("明天上午九点提醒我买 IMAX 的票", null, now)!!
        assertEquals("reminder", reply.action!!.type)
        assertEquals("买 IMAX 的票", reply.action.title)
    }
}
