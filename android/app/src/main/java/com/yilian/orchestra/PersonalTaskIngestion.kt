package com.yilian.orchestra

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters

internal data class ObligationDraft(
    val title: String? = null,
    val status: String = "INSUFFICIENT_EVIDENCE",
    val action: String = "NOTICE",
    val day: LocalDate? = null,
    val deadline: OffsetDateTime? = null,
    val precision: String = "UNKNOWN",
    val location: String = "",
    val materials: String = "",
    val assignee: String = "",
    val windowStart: OffsetDateTime? = null,
    val submissionMethod: String = "",
)

internal object PersonalTaskIngestion {
    private val directive = Regex("(?:请|务必|必须|须在|需要|要求|记得|限于|所有人|全体|各位|每人)")
    private val operation = Regex("提交|上交|交付|递交|填写|报名|签到|参加|缴纳|办理|发送")
    private val cancel = Regex("^(?:通知[：:]\\s*)?(?:取消|无需|不用)(?:再)?\\s*(?:提交|上交|交付|递交|填写|报名|签到|参加|缴纳|办理|发送)?\\s*(.{1,120})")
    private val change = Regex("^(.{1,100}?)[，：: ]*(?:的)?(截止时间|截止日期|交付时间|提交时间|截止|提交方式|地点|教室|材料|附件)(?:已)?(?:更改|调整|延长|延后|提前|改|变更)(?:为|到|至)")
    private val explicitDate = Regex("""(?:(\d{4})[年/\-])?(\d{1,2})[月/\-](\d{1,2})[日号]?""")
    private val weekday = Regex("(本周|这周|下周|星期|周)([一二三四五六日天])?")
    private val clock = Regex("""(凌晨|早上|上午|中午|下午|傍晚|晚上)?\s*(\d{1,2})(?:[:：](\d{2})|[点时](?:(半)|(\d{1,2})分?)?)""")
    private val zoneHint = Regex("""(?:UTC|GMT)([+\-]\d{2}(?::?\d{2})?)|北京时间""")
    private val audience = Regex("""(?:^|[，,:：\s])((?:全体|所有|各位|每位)[^，,：:\s]{0,10}|@[^，,：:\s]{1,24})""")

    fun extract(raw: String, sourceTime: ZonedDateTime?): ObligationDraft {
        val line = normalizedAssistantText(raw.trim())
        if (line.isEmpty()) return ObligationDraft()
        val changeMatch = change.find(line)
        val cancellation = cancel.find(line)
        val verb = operation.find(line)
        val imperative = directive.containsMatchIn(line.substringBefore(verb?.value ?: "\u0000")) ||
            line.startsWith("作业要求") || line.startsWith("任务要求")
        val completed = Regex("已经|已完成|无需处理|已提交|完毕").containsMatchIn(line.substringBefore('，'))
        val action = when {
            cancellation != null -> "CANCEL"
            changeMatch != null -> "CHANGE"
            !completed && verb != null && imperative -> "CREATE"
            else -> return ObligationDraft(status = "DISMISSED")
        }
        val remaining = cancellation?.groupValues?.get(1) ?: changeMatch?.groupValues?.get(1)
            ?: line.substring(checkNotNull(verb).range.last + 1)
        val title = remaining.split('，', ',', '。', '；', ';', '\n').firstOrNull().orEmpty()
            .split(Regex("(?:[（(])?(?:截止时间|截止日期|地点|材料|要求)[：:]")).first().trim(' ', '：', ':')
            .trimEnd('的').take(120).takeIf { it.isNotBlank() }
        if (title == null) return ObligationDraft()

        val changedField = changeMatch?.groupValues?.get(2)
        val changedValue = changeMatch?.let { line.substring(it.range.last + 1).split('，', '。', '；', '\n').first().trim() }.orEmpty()
        val deadlineSentence = if (changedField in setOf("提交方式", "地点", "教室", "材料", "附件")) ""
            else if (changeMatch != null) line.substring(changeMatch.range.last + 1)
            else line.substringBefore(Regex("地点[：:]|材料[：:]|备注[：:]").find(line)?.value ?: "\u0000")
        val zoneText = zoneHint.find(deadlineSentence)
        val zone = when {
            zoneText?.value == "北京时间" -> ZoneId.of("Asia/Shanghai")
            zoneText != null -> runCatching { ZoneOffset.of(zoneText.groupValues[1]) }.getOrNull()
            else -> sourceTime?.zone
        }
        val now = sourceTime?.let { if (zone == null) it else it.withZoneSameInstant(zone) }
        val today = now?.toLocalDate()
        val dateMatch = explicitDate.find(deadlineSentence)
        val weekMatch = weekday.find(deadlineSentence)
        val relative = Regex("今天|明天|后天|本月底|月底").find(deadlineSentence)
        val times = clock.findAll(zoneHint.replace(deadlineSentence, "")).take(2).toList().map { match ->
            runCatching { assistantClock(match).first }.getOrNull()
        }
        val day = when {
            dateMatch != null -> runCatching {
                val year = dateMatch.groupValues[1].toIntOrNull() ?: today?.year ?: return@runCatching null
                LocalDate.of(year, dateMatch.groupValues[2].toInt(), dateMatch.groupValues[3].toInt())
            }.getOrNull()
            today == null -> null
            relative?.value == "今天" -> today
            relative?.value == "明天" -> today.plusDays(1)
            relative?.value == "后天" -> today.plusDays(2)
            relative != null -> today.with(TemporalAdjusters.lastDayOfMonth())
            weekMatch != null -> {
                val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                val token = weekMatch.groupValues[2]
                val offset = "一二三四五六日".indexOf(token.replace("天", "日")).takeIf { token.isNotBlank() && it >= 0 }
                val week = if (weekMatch.groupValues[1] == "下周") monday.plusWeeks(1) else monday
                if (offset == null) week.plusDays(6) else {
                    val target = week.plusDays(offset.toLong())
                    if (weekMatch.groupValues[1] in setOf("周", "星期") && target < today) target.plusWeeks(1) else target
                }
            }
            times.isNotEmpty() -> today
            else -> null
        }
        val instant = if (day == null || zone == null) null else times.firstOrNull()?.let { day.atTime(it).atZone(zone).toOffsetDateTime() }
        val end = if (instant == null || !Regex("至|到|[—~～]").containsMatchIn(deadlineSentence)) null
            else times.getOrNull(1)?.let { day!!.atTime(it).atZone(zone!!).toOffsetDateTime() }?.takeIf { it > instant }
        val precision = when {
            end != null -> "INTERVAL"
            instant != null -> "EXACT"
            day != null && weekMatch?.groupValues?.get(2) == "" -> "WEEK"
            day != null && "前" in deadlineSentence -> "BEFORE_DAY"
            day != null -> "DAY"
            else -> "UNKNOWN"
        }
        val ambiguousTime = day == null && (times.isNotEmpty() || dateMatch != null || weekMatch != null || relative != null) ||
            times.any { it == null } || (times.isEmpty() && Regex("晚上前|晚些时候|下班前").containsMatchIn(deadlineSentence))
        fun field(label: String) = Regex("(?:$label)[：:]\\s*([^，,。；;\\n]{1,120})").find(raw)?.groupValues?.get(1).orEmpty().trim()
        return ObligationDraft(title, if (ambiguousTime) "INSUFFICIENT_EVIDENCE" else "NEEDS_REVIEW",
            action, day, end ?: instant, precision,
            changedValue.takeIf { changedField in setOf("地点", "教室") } ?: field("地点|教室"),
            changedValue.takeIf { changedField in setOf("材料", "附件") } ?: field("材料|附件"),
            audience.find(raw)?.groupValues?.get(1).orEmpty(), instant.takeIf { end != null },
            changedValue.takeIf { changedField == "提交方式" } ?: field("提交方式|提交渠道"))
    }
}
