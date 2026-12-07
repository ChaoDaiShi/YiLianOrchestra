package com.yilian.orchestra

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LifeCaptureTest {
    @Test
    fun importsExplicitOffsetAndQuotedCategory() {
        val input = "\uFEFFid,occurred_at,amount,currency,category,label\r\n" +
            "shop-1,2026-12-06T19:45:00+08:00,12.50,CNY,\"食品,饮料\",\"一杯\"\"热茶\"\"\"\r\n"
        val row = SpendingCsv.read(input.reader()).single()
        assertEquals("shop-1", row.id)
        assertEquals(Instant.parse("2026-12-06T11:45:00Z"), row.time.toInstant())
        assertEquals("食品,饮料", row.category)
        assertEquals("一杯\"热茶\"", row.label)
    }

    @Test
    fun rejectsAmbiguousOrRepeatedTransactionIdsAsOneImport() {
        val header = "id,occurred_at,amount,currency,category,label\n"
        val record = "x,2026-12-06T19:45:00+08:00,12.50,CNY,食品,茶\n"
        assertThrows(IllegalArgumentException::class.java) { SpendingCsv.read((header + record + record).reader()) }
        assertThrows(IllegalArgumentException::class.java) {
            SpendingCsv.read((header + record.replace("+08:00", "")).reader())
        }
    }

    @Test
    fun importsExpenseAndMonthlyBudgetWithoutInventingACategory() {
        val csv = "id,occurred_at,amount,currency,category,label,kind\n" +
            "expense-1,2026-12-06T19:45:00+08:00,12.50,CNY,食品,茶,expense\n" +
            "budget-1,2026-12-01T00:00:00+08:00,350,CNY,,本月总预算,monthly_budget\n"
        val rows = SpendingCsv.read(csv.reader())
        assertEquals(listOf(LifeEventTypes.EXPENSE, LifeEventTypes.MONTHLY_BUDGET), rows.map(SpendingRow::kind))
        assertEquals("", rows[1].category)
    }

    @Test
    fun pairsOnlyObservedScreenTransitionsAcrossMidnight() {
        val intervals = screenUsageIntervals(sequenceOf(
            ScreenTransition(Instant.parse("2026-12-06T15:40:00Z"), ScreenTransitionKind.INACTIVE),
            ScreenTransition(Instant.parse("2026-12-06T15:50:00Z"), ScreenTransitionKind.ACTIVE),
            ScreenTransition(Instant.parse("2026-12-06T16:10:00Z"), ScreenTransitionKind.INACTIVE),
            ScreenTransition(Instant.parse("2026-12-06T22:10:00Z"), ScreenTransitionKind.ACTIVE),
            ScreenTransition(Instant.parse("2026-12-06T22:11:00Z"), ScreenTransitionKind.RESET),
            ScreenTransition(Instant.parse("2026-12-06T22:12:00Z"), ScreenTransitionKind.INACTIVE),
        ))
        assertEquals(listOf(
            Instant.parse("2026-12-06T15:50:00Z") to Instant.parse("2026-12-06T16:10:00Z"),
        ), intervals)
    }
}
