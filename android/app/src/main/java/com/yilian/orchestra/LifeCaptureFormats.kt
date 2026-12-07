package com.yilian.orchestra

import java.io.Reader
import java.math.BigDecimal
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Currency

internal data class SpendingRow(
    val id: String,
    val time: OffsetDateTime,
    val amount: BigDecimal,
    val currency: String,
    val category: String,
    val label: String,
    val kind: String,
)

internal object SpendingCsv {
    const val header = "id,occurred_at,amount,currency,category,label"
    const val headerWithKind = "$header,kind"

    fun read(input: Reader): List<SpendingRow> {
        val lines = input.buffered().lineSequence().iterator()
        val heading = if (lines.hasNext()) lines.next().removePrefix("\uFEFF") else null
        require(heading in setOf(header, headerWithKind)) { "CSV 表头需为 $header 或 $headerWithKind。" }
        val withKind = heading == headerWithKind
        val ids = mutableSetOf<String>()
        return lines.asSequence().withIndex().filter { it.value.isNotBlank() }.map { (index, line) ->
            try {
                val columns = fields(line)
                require(columns.size == if (withKind) 7 else 6)
                require(ids.add(columns[0]) && columns[0].isNotBlank())
                val time = OffsetDateTime.parse(columns[1])
                val value = columns[2].toBigDecimal()
                val currency = Currency.getInstance(columns[3])
                val kind = if (withKind) columns[6] else LifeEventTypes.EXPENSE
                require(kind in setOf(LifeEventTypes.EXPENSE, LifeEventTypes.MONTHLY_BUDGET))
                require(value.signum() > 0 && value.toDouble().isFinite())
                require(kind != LifeEventTypes.EXPENSE || columns[4].isNotBlank())
                SpendingRow(columns[0], time, value, currency.currencyCode, columns[4], columns[5], kind)
            } catch (error: RuntimeException) {
                throw IllegalArgumentException("CSV 第 ${index + 2} 行有无效字段或重复的记录 ID。", error)
            }
        }.toList().also { require(it.isNotEmpty()) { "文件中没有可导入的账目。" } }
    }

    private fun fields(line: String): List<String> {
        val fields = mutableListOf<String>()
        val value = StringBuilder()
        var quoted = false
        var closedQuote = false
        var index = 0
        while (index < line.length) {
            val character = line[index++]
            when {
                quoted && character == '"' && line.getOrNull(index) == '"' -> {
                    value.append('"')
                    index++
                }
                quoted && character == '"' -> {
                    quoted = false
                    closedQuote = true
                }
                quoted -> value.append(character)
                character == ',' -> {
                    fields += value.toString().trim()
                    value.clear()
                    closedQuote = false
                }
                !closedQuote && character == '"' && value.isEmpty() -> quoted = true
                !closedQuote && character != '"' -> value.append(character)
                else -> require(closedQuote && character.isWhitespace())
            }
        }
        require(!quoted)
        return fields + value.toString().trim()
    }
}

internal enum class ScreenTransitionKind { ACTIVE, INACTIVE, RESET }

internal data class ScreenTransition(val at: Instant, val kind: ScreenTransitionKind)

internal fun screenUsageIntervals(
    transitions: Sequence<ScreenTransition>,
): List<Pair<Instant, Instant>> = buildList {
    var start: Instant? = null
    for (transition in transitions) {
        when (transition.kind) {
            ScreenTransitionKind.ACTIVE -> if (start == null) start = transition.at
            ScreenTransitionKind.RESET -> start = null
            ScreenTransitionKind.INACTIVE -> {
                start?.takeIf { it < transition.at }?.let { add(it to transition.at) }
                start = null
            }
        }
    }
}
