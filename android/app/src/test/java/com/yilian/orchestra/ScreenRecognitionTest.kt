package com.yilian.orchestra

import java.time.ZoneId
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenRecognitionTest {
    private fun line(text: String, x: Int, y: Int, block: Int = 0) =
        ScreenLine(text, block, ScreenBounds(x, y, x + 65, y + 20))

    @Test fun findsIndependentTasksAndSchedulesWithoutAssumingTheMessageDate() {
        val lines = listOf(
            line("请在明天下午三点前提交会议纪要", 0, 0),
            line("材料：签到表", 0, 25),
            line("项目评审会议", 0, 65, block = 1),
            line("2027-01-14 09:30", 0, 90, block = 1),
            line("地点：东楼201", 0, 115, block = 1),
        )
        val reviewed = analyzeScreenText(lines.joinToString("\n") { it.text }, lines)
        val task = reviewed.clues.single { it.kind == ScreenClueKind.OBLIGATION }
        assertEquals("会议纪要", task.title)
        assertEquals(listOf("明天", "下午三点"), task.timeClues)
        assertEquals("签到表", task.materials)
        assertFalse(task.source.contains("项目评审"))
        val meeting = reviewed.clues.single { it.kind == ScreenClueKind.SCHEDULE }
        assertEquals(listOf("2027-01-14", "09:30"), meeting.timeClues)
        assertEquals("东楼201", meeting.location)
    }

    @Test fun preservesVisualTableColumnsAndEmptyOptionalCells() {
        val lines = listOf(line("班次", 10, 0), line("日期", 120, 2), line("开始", 240, 0), line("结束", 330, 0),
            line("地点", 430, 0), line("晚班", 10, 35), line("2027年1月14日", 120, 35), line("20：30", 240, 35),
            line("5:30", 330, 35), line("早班", 10, 70), line("2027-01-15", 120, 70), line("08:30", 240, 70),
            line("17:30", 330, 70), line("东楼", 430, 70)).reversed()
        val reviewed = analyzeScreenText("班次表", lines)
        assertEquals(listOf("班次", "日期", "开始", "结束", "地点"), reviewed.scheduleTable?.first())
        assertEquals(listOf("晚班", "2027-01-14", "20:30", "05:30", ""), reviewed.scheduleTable?.get(1))
        assertEquals("东楼", reviewed.scheduleTable?.get(2)?.last())
        val shifts = DailyScheduleImport.table(requireNotNull(reviewed.scheduleTable), ZoneId.of("Asia/Shanghai"))
        assertEquals(LocalDate.of(2027, 1, 15), shifts.first().endsAt.toLocalDate())
    }

    @Test fun genericParallelTextDoesNotGetAnImportAction() {
        val reviewed = analyzeScreenText("普通页面", listOf(line("日期",10,0), line("来源",160,0),
            line("2027-01-14",10,30), line("公告",160,30)))
        assertNull(reviewed.scheduleTable)
        assertTrue(reviewed.clues.isEmpty())
    }

    @Test fun webLinksPreserveTheirOriginalSourceWithoutAnAutomaticOpenAction() {
        val raw = "材料地址：https://example.org/docs?id=9。"
        val reviewed = analyzeScreenText(raw, listOf(line(raw,0,0)))
        val link = reviewed.clues.single { it.kind == ScreenClueKind.LINK }
        assertEquals("https://example.org/docs?id=9", link.title)
        assertEquals(raw, link.source)
        assertEquals(listOf("https://example.org/plan"), screenWebLinks("更正为：https://example.org/plan。"))
        assertTrue(screenWebLinks("https:/lexample .org/plan").isEmpty())
    }
}
