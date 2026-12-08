package com.yilian.orchestra

import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.OffsetDateTime
import org.junit.Assert.*
import org.junit.Test

class DailyIngestionTest {
    private val received = ZonedDateTime.parse("2026-12-07T08:10:00+08:00[Asia/Shanghai]")

    @Test fun sourceTimeAndPrecisionSurviveDelayedImport() {
        val result = PersonalTaskIngestion.extract("请在下周三前提交实验报告，材料：原始数据，地点：实验楼", received)
        assertEquals("NEEDS_REVIEW", result.status)
        assertEquals("实验报告", result.title)
        assertEquals(LocalDate.parse("2026-12-16"), result.day)
        assertNull(result.deadline)
        assertEquals("BEFORE_DAY", result.precision)
        assertEquals("实验楼", result.location)
        assertEquals("原始数据", result.materials)
    }

    @Test fun noticeReportedCompletionAndChangesHaveDifferentMeaning() {
        assertNull(PersonalTaskIngestion.extract("昨天的作业已经提交，明天可能会公布成绩", received).title)
        val update = PersonalTaskIngestion.extract("实验报告截止时间改为明天晚上八点前", received)
        assertEquals("CHANGE", update.action)
        assertEquals("实验报告", update.title)
        assertEquals("2026-12-08T20:00+08:00", update.deadline.toString())
        assertEquals("CANCEL", PersonalTaskIngestion.extract("取消提交实验报告", received).action)
        assertEquals("INSUFFICIENT_EVIDENCE", PersonalTaskIngestion.extract("请在晚上八点前提交实验报告", null).status)
    }

    @Test fun scheduleExpansionUsesConfiguredPeriodsAndRetainsNightShift() {
        val config = ScheduleImportConfig(LocalDate.parse("2026-09-07"), mapOf(2 to "09:35-10:20", 3 to "10:35-11:20"))
        val classes = DailyScheduleImport.csv("编号,课程名称,星期,周次,节次,教室\nM1,地理信息,周三,1-4单周,2-3,东楼205", received.zone, config)
        assertEquals(listOf("2026-09-09", "2026-09-23"), classes.map { it.startsAt.toLocalDate().toString() })
        assertEquals("09:35", classes.first().startsAt.toLocalTime().toString())
        val shifts = DailyScheduleImport.csv("编号,班次,日期,开始,结束,地点,状态\nS1,夜班,2026-12-08,22:00,06:00,门岗,上班\nS2,休息,2026-12-09,,,,休息", received.zone)
        assertEquals(1, shifts.size)
        assertEquals("2026-12-09T06:00+08:00", shifts.single().endsAt.toString())
    }

    @Test fun departureComputesBackwardsUsingProvidedRouteAndEntranceMinutes() {
        val arrival = OffsetDateTime.parse("2026-12-08T08:10+08:00")
        val decision = evaluateDeparture(arrival, routeMinutes = 42, buffer = 8, preparation = 15, entryWalk = 5)
        assertEquals("2026-12-08T07:15+08:00", decision.leaveAt.toString())
        assertEquals("2026-12-08T07:00+08:00", decision.prepareAt.toString())
        assertTrue(runCatching { evaluateDeparture(arrival, 0, 8, 15, 5) }.isFailure)
    }
}
