package com.yilian.orchestra

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

internal data class ScheduleImportConfig(val firstMonday: LocalDate, val periods: Map<Int, String>) {
    init { require(firstMonday.dayOfWeek == DayOfWeek.MONDAY) { "学期第一周请填写星期一的日期。" } }
}

internal data class ScheduleCandidate(
    val key: String, val title: String, val kind: String,
    val startsAt: OffsetDateTime, val endsAt: OffsetDateTime,
    val location: String, val details: String, val state: String = "PLANNED",
)

internal object DailyScheduleImport {
    private val cancelledStates = setOf("取消", "停课", "请假", "调休")

    fun csv(text: String, zone: ZoneId, config: ScheduleImportConfig? = null) = table(parseCsv(text), zone, config)

    fun table(grid: List<List<String>>, zone: ZoneId, config: ScheduleImportConfig? = null): List<ScheduleCandidate> {
        val header = grid.firstOrNull()?.map { it.trim().removePrefix("\uFEFF") }.orEmpty()
        require(header.any { it in setOf("课程名称", "课程", "班次", "名称", "事项") }) { "应包含课程名称、班次或名称列。" }
        val dated = header.any { it in setOf("日期", "上课日期", "开始日期") }
        require(dated || config != null) { "按教学周导入时请填写学期第一周周一和节次时间。" }
        val results = grid.drop(1).mapIndexed { index, cells ->
            if (cells.all(String::isBlank)) return@mapIndexed emptyList()
            fun value(vararg keys: String) = keys.firstNotNullOfOrNull { key ->
                cells.getOrNull(header.indexOf(key))?.trim()?.takeIf(String::isNotEmpty)
            }.orEmpty()
            val status = value("状态")
            val title = value("课程名称", "课程", "班次", "名称", "事项")
            if (status in setOf("休息", "休班", "休假", "休") || title in setOf("休息", "休班", "休假", "休", "OFF")) return@mapIndexed emptyList()
            try {
                require(title.isNotBlank()) { "名称为空。" }
                val kind = when {
                    header.any { it in setOf("课程名称", "课程") } -> "COURSE"
                    "班次" in header -> "SHIFT"
                    else -> "PERSONAL"
                }
                val reference = value("编号", "ID", "id").ifBlank { title }
                val place = listOf(value("校区"), value("教室", "地点", "工作地点")).filter(String::isNotBlank).joinToString(" ")
                val detail = listOf(value("教师", "老师"), value("备注")).filter(String::isNotBlank).joinToString(" · ")
                val date = value("日期", "上课日期", "开始日期")
                val dayToken = value("星期", "周几").lastOrNull()?.let { if (it == '天') '日' else it }
                val days = if (date.isNotBlank()) listOf(LocalDate.parse(date)) else {
                    val term = requireNotNull(config) { "请填写日期或学期周次配置。" }
                    val offset = "一二三四五六日".indexOf(dayToken ?: '?')
                    require(offset >= 0) { "星期应填写周一至周日。" }
                    weeks(value("周次", "教学周")).map { term.firstMonday.plusWeeks(it.toLong() - 1).plusDays(offset.toLong()) }
                }
                val times = if (status in cancelledStates) LocalTime.MIDNIGHT to LocalTime.MIDNIGHT
                    else if (value("开始", "开始时间").isNotEmpty()) {
                        LocalTime.parse(value("开始", "开始时间")) to LocalTime.parse(value("结束", "结束时间"))
                    } else {
                        val numbers = value("节次").removePrefix("第").removeSuffix("节").split(Regex("[-—至]")).map(String::toInt)
                        val byPeriod = requireNotNull(config).periods
                        val first = requireNotNull(byPeriod[numbers.first()]) { "缺少起始节次时间。" }
                        val last = requireNotNull(byPeriod[numbers.last()]) { "缺少结束节次时间。" }
                        LocalTime.parse(first.substringBefore('-')) to LocalTime.parse(last.substringAfter('-'))
                    }
                days.map { day ->
                    val start = day.atTime(times.first).atZone(zone).toOffsetDateTime()
                    val endDay = value("结束日期").takeIf(String::isNotBlank)?.let(LocalDate::parse)
                        ?: if (times.second < times.first && kind == "SHIFT") day.plusDays(1) else day
                    val end = endDay.atTime(times.second).atZone(zone).toOffsetDateTime()
                    require(end > start || status in cancelledStates) { "结束时间需要晚于开始时间。夜班可跨午夜。" }
                    val originalDay = value("原日期").takeIf(String::isNotBlank)?.let(LocalDate::parse) ?: day
                    ScheduleCandidate("$kind:$reference:$originalDay", title, kind, start, end, place, detail,
                        if (status in cancelledStates) "CANCELLED" else if (status in setOf("调课", "调班", "改期")) "RESCHEDULED" else "PLANNED")
                }
            } catch (error: Exception) {
                throw IllegalArgumentException("第 " + (index + 2) + " 行无法导入：" + error.message.orEmpty(), error)
            }
        }.flatten()
        require(results.size <= 400) { "单次最多导入 400 个安排。" }
        require(results.map { it.key }.toSet().size == results.size) { "当天有重名安排，请为每条安排提供不同编号。" }
        return results
    }

    private fun weeks(raw: String): List<Int> {
        val parity = when { "单" in raw -> 1; "双" in raw -> 0; else -> null }
        val value = raw.replace(Regex("[单双周第()（） ]"), "")
        require(value.isNotBlank()) { "请提供实际教学周次。" }
        val selected = value.split(Regex("[,，、]")).flatMap { range ->
            val bounds = range.split(Regex("[-—至]")).map(String::toInt)
            require(bounds.size <= 2 && bounds.all { it in 1..60 } && bounds.first() <= bounds.last()) { "教学周次无效。" }
            (bounds.first()..bounds.last()).toList()
        }.distinct().sorted()
        return selected.filter { parity == null || it % 2 == parity }
    }

    fun ical(text: String, defaultZone: ZoneId): List<ScheduleCandidate> {
        val unfolded = text.replace(Regex("\r?\n[ \t]"), "")
        require(unfolded.contains("BEGIN:VCALENDAR")) { "文件没有 VCALENDAR 内容。" }
        val formatter = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss")
        fun time(line: String): OffsetDateTime {
            val value = line.substringAfter(':')
            require('T' in value) { "全天事件需在日程中人工确认时间。" }
            val zone = if (value.endsWith('Z')) ZoneOffset.UTC else
                line.substringBefore(':').substringAfter("TZID=", "").takeIf(String::isNotBlank)?.let(ZoneId::of) ?: defaultZone
            return LocalDateTime.parse(value.removeSuffix("Z"), formatter).atZone(zone).toOffsetDateTime()
        }
        fun unescape(value: String) = value.replace("\\n", "\n").replace("\\,", ",").replace("\\;", ";").replace("\\\\", "\\")
        return Regex("BEGIN:VEVENT\\s*([\\s\\S]*?)END:VEVENT").findAll(unfolded).map { event ->
            val lines = event.groupValues[1].lineSequence().filter(String::isNotBlank).toList()
            fun property(name: String) = lines.firstOrNull { it.startsWith("$name:") || it.startsWith("$name;") }
            fun value(name: String) = unescape(property(name)?.substringAfter(':').orEmpty())
            require(property("RRULE") == null && property("RDATE") == null && property("EXDATE") == null) { "重复 ICS 事件请先导出为具体发生日。" }
            val uid = value("UID")
            val title = value("SUMMARY")
            require(uid.isNotBlank() && title.isNotBlank()) { "ICS 事件缺少 UID 或标题。" }
            val start = time(requireNotNull(property("DTSTART")) { "事件缺少开始时间。" })
            val cancelled = value("STATUS") == "CANCELLED"
            val end = property("DTEND")?.let(::time) ?: start
            require(end > start || cancelled) { "事件需要明确的结束时间。" }
            ScheduleCandidate("ICS:$uid", title, "PERSONAL", start, end, value("LOCATION"), value("DESCRIPTION"),
                if (cancelled) "CANCELLED" else "PLANNED")
        }.take(401).toList().also { require(it.size <= 400) { "单次最多导入 400 个安排。" } }
    }

    private fun parseCsv(text: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        val row = mutableListOf<String>()
        val value = StringBuilder()
        var quoted = false
        var index = 0
        fun cell() { row += value.toString(); value.setLength(0) }
        fun line() { cell(); rows += row.toList(); row.clear() }
        while (index < text.length) {
            when (val char = text[index++]) {
                '"' -> if (quoted && text.getOrNull(index) == '"') { value.append('"'); index++ } else quoted = !quoted
                ',' -> if (quoted) value.append(char) else cell()
                '\n' -> if (quoted) value.append(char) else line()
                '\r' -> if (quoted) value.append(char)
                else -> value.append(char)
            }
        }
        require(!quoted) { "CSV 的引号未闭合。" }
        if (row.isNotEmpty() || value.isNotEmpty()) line()
        return rows
    }
}
