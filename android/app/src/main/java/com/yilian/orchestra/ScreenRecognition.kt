package com.yilian.orchestra

import java.net.URI
import java.time.LocalDate
import java.time.LocalTime
import kotlin.math.abs

internal data class ScreenBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val height get() = bottom - top
    val middleY get() = top + height / 2
}

internal data class ScreenLine(val text: String, val block: Int, val bounds: ScreenBounds)

internal enum class ScreenClueKind(val label: String) {
    OBLIGATION("待办线索"), SCHEDULE("日程线索"), LINK("网页链接"),
}

internal data class ScreenClue(
    val kind: ScreenClueKind,
    val title: String,
    val source: String,
    val timeClues: List<String> = emptyList(),
    val location: String = "",
    val materials: String = "",
    val action: String = "",
)

internal data class ScreenRecognition(
    val text: String,
    val passages: List<String>,
    val lines: List<ScreenLine>,
    val clues: List<ScreenClue>,
    val scheduleTable: List<List<String>>?,
)

private val dateClue = Regex(
    """(?:\d{4}[-/年])\d{1,2}[-/月]\d{1,2}[日号]?|\d{1,2}月\d{1,2}[日号]|今天|明天|后天|明早|明晚|(?:本|这|下)?(?:周|星期)[一二三四五六日天]""",
)
private val clockClue = Regex(
    """(?:凌晨|早上|上午|中午|下午|傍晚|晚上)?[ \t]*(?:\d{1,2}[:：][0-5]\d|(?:\d{1,2}|[零一二两三四五六七八九十]{1,3})点(?:半|[零一二两三四五六七八九十\d]{1,3}分)?)""",
)
private val scheduleTitle = Regex("会议|开会|评审|上课|课程|预约|面试|值班|排班|培训|考核|考试|讲座")
private val webLink = Regex("""https?://[^\s<>"'，。；：、？！）】》]+""", RegexOption.IGNORE_CASE)
private val fullTableDate = Regex("""(\d{4})[-/年](\d{1,2})[-/月](\d{1,2})[日号]?""")
private val exactTableTime = Regex("""(\d{1,2})[:：](\d{2})""")

internal fun screenWebLinks(text: String): List<String> = webLink.findAll(text)
    .map { it.value.trimEnd('.', ',', ';', ')', ']', '}', '!', '?') }
    .filter { runCatching { URI(it).host != null }.getOrDefault(false) }
    .distinct().toList()

internal fun analyzeScreenText(rawText: String, lines: List<ScreenLine>): ScreenRecognition {
    val orderedLines = lines.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
    val passages = if (orderedLines.isEmpty()) rawText.lineSequence().filter(String::isNotBlank).toList()
    else orderedLines.groupBy(ScreenLine::block).values.map { group -> group.joinToString("\n", transform = ScreenLine::text) }
    val clues = passages.flatMap { source ->
        val task = PersonalTaskIngestion.extract(source, sourceTime = null)
        val dates = dateClue.findAll(source).map { it.value }.toList()
        val times = clockClue.findAll(source).map { it.value.trim() }.toList()
        val timeClues = (dates + times).distinct()
        val eventLine = source.lineSequence().firstOrNull { scheduleTitle.containsMatchIn(it) }
        val eventPlace = Regex("""(?:地点|教室|会议室)\s*[：:]\s*([^\n，。；]+)""")
            .find(source)?.groupValues?.get(1)?.trim().orEmpty()
        buildList {
            if (task.title != null) {
                add(ScreenClue(ScreenClueKind.OBLIGATION, task.title, source, timeClues, task.location, task.materials, task.action))
            } else if (eventLine != null && dates.isNotEmpty() && times.isNotEmpty()) {
                val title = dateClue.replace(clockClue.replace(eventLine, ""), "").trim(' ', '，', '。', '：', ':')
                add(ScreenClue(ScreenClueKind.SCHEDULE, title.ifBlank { eventLine }, source, timeClues, eventPlace))
            }
            screenWebLinks(source).forEach { add(ScreenClue(ScreenClueKind.LINK, it, source)) }
        }
    }
    return ScreenRecognition(rawText, passages, orderedLines, clues, scheduleTable(visualScreenRows(orderedLines)))
}

internal fun visualScreenRows(lines: List<ScreenLine>): List<List<ScreenLine>> {
    val rows = mutableListOf<MutableList<ScreenLine>>()
    for (line in lines.sortedBy { it.bounds.middleY }) {
        val anchor = rows.lastOrNull()?.firstOrNull()?.bounds
        val bounds = line.bounds
        if (anchor != null && abs(anchor.middleY - bounds.middleY) <= minOf(anchor.height, bounds.height) / 2) {
            rows.last().add(line)
        } else rows += mutableListOf(line)
    }
    return rows.map { row -> row.sortedBy { it.bounds.left } }
}

private val scheduleNameHeaders = setOf("课程名称", "课程", "班次", "名称", "事项")
private val scheduleDateHeaders = setOf("日期", "上课日期", "开始日期")
private val scheduleStartHeaders = setOf("开始", "开始时间")
private val scheduleEndHeaders = setOf("结束", "结束时间")

private fun scheduleTable(rows: List<List<ScreenLine>>): List<List<String>>? {
    val headerIndex = rows.indexOfFirst { row ->
        val fields = row.map { it.text.trim() }.toSet()
        fields.any(scheduleNameHeaders::contains) && (fields.any(scheduleDateHeaders::contains) &&
            fields.any(scheduleStartHeaders::contains) && fields.any(scheduleEndHeaders::contains) ||
            fields.containsAll(setOf("星期", "周次", "节次")))
    }
    if (headerIndex < 0) return null
    val header = rows[headerIndex]
    val names = header.map { it.text.trim() }
    val titleIndex = names.indexOfFirst(scheduleNameHeaders::contains)
    val dateIndex = names.indexOfFirst(scheduleDateHeaders::contains)
    val weekdayIndex = names.indexOf("星期")
    val tableRows = rows.drop(headerIndex + 1).mapNotNull { row ->
        val values = MutableList(header.size) { "" }
        for (cell in row) {
            val column = header.indices.minBy { abs(header[it].bounds.left - cell.bounds.left) }
            val bounds = header[column].bounds
            if (abs(bounds.left - cell.bounds.left) > maxOf(bounds.height * 2, (bounds.right - bounds.left) / 2) ||
                values[column].isNotEmpty()) return@mapNotNull null
            values[column] = tableCell(names[column], cell.text.trim())
        }
        val plausibleRow = if (dateIndex >= 0) dateClue.containsMatchIn(values[dateIndex])
            else weekdayIndex >= 0 && Regex("[一二三四五六日天]").containsMatchIn(values[weekdayIndex])
        values.takeIf { plausibleRow && it[titleIndex].isNotBlank() }
    }
    return tableRows.takeIf { it.isNotEmpty() }?.let { listOf(names) + it }
}

private fun tableCell(header: String, value: String): String {
    if (header in scheduleDateHeaders || header == "结束日期" || header == "原日期") {
        val parts = fullTableDate.matchEntire(value)?.groupValues ?: return value
        return runCatching { LocalDate.of(parts[1].toInt(), parts[2].toInt(), parts[3].toInt()).toString() }.getOrDefault(value)
    }
    if (header in scheduleStartHeaders || header in scheduleEndHeaders) {
        val parts = exactTableTime.matchEntire(value)?.groupValues ?: return value
        return runCatching { LocalTime.of(parts[1].toInt(), parts[2].toInt()).toString() }.getOrDefault(value)
    }
    return value
}
