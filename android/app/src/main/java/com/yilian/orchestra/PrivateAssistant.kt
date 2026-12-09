package com.yilian.orchestra

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime

internal data class PrivateDraftState(
    val kind: String,
    val title: String = "",
    val day: String? = null,
    val clock: String? = null,
    val minutes: Long? = null,
    val endClock: String? = null,
)

internal data class PrivateReply(
    val text: String,
    val draft: PrivateDraftState? = null,
    val action: AssistantEntry? = null,
    val operation: String? = null,
    val value: String? = null,
)

private val clockPattern = Regex("""(上午|中午|下午|晚上|早上|凌晨)?\s*(\d{1,2})(?:[:：](\d{2})|[点时](?:(半)|(\d{1,2})分?)?)""")
private val dayPattern = Regex("""\d{4}-\d{1,2}-\d{1,2}|\d{1,2}月\d{1,2}[日号]|今天|明早|明晚|明天|后天|(?:下)?(?:周|星期)[一二三四五六日天]""")
private val durationPattern = Regex("""(\d+(?:\.\d+)?)\s*(分钟|小时)""")
private val chinese = Regex("""(?<![周星期])[零一二两三四五六七八九十]+(?=\s*(?:点|时|分|元|月|日|号))""")
private val cinemaFormat = Regex("普通厅|IMAX|杜比|Dolby|Atmos|全景声|影厅|影院|电影票", RegexOption.IGNORE_CASE)
private val cinemaQuestion = Regex("比较|对比|区别|差别|差异|不同|为什么|是什么|哪个好|怎么选|选哪|值不值|值得|溢价|划算|一样吗")

internal fun normalizedAssistantText(raw: String): String =
    chinese.replace(raw.trim()) { match ->
        val digits = "零一二三四五六七八九"
        val value = match.value.replace("两", "二")
        fun number(part: String, fallback: Int) = if (part.isEmpty()) fallback else digits.indexOf(part[0])
        if (!value.contains('十')) value.map { digits.indexOf(it) }.joinToString("")
        else (number(value.substringBefore('十'), 1) * 10 + number(value.substringAfter('十'), 0)).toString()
    }.replace("明早", "明天早上").replace("明晚", "明天晚上")

internal fun assistantDay(token: String, today: LocalDate): LocalDate = when (token) {
    "今天" -> today
    "明天" -> today.plusDays(1)
    "后天" -> today.plusDays(2)
    else -> when {
        token.contains("周") || token.contains("星期") -> {
            val index = "一二三四五六日".indexOf(token.last().let { if (it == '天') '日' else it })
            val weekday = DayOfWeek.of(index + 1).value
            val delta = if (token.startsWith("下")) 7 - today.dayOfWeek.value + weekday else (weekday - today.dayOfWeek.value + 7) % 7
            today.plusDays(delta.toLong())
        }
        else -> {
            val parts = Regex("""\d+""").findAll(token).map { it.value.toInt() }.toList()
            if (parts.size == 3) LocalDate.of(parts[0], parts[1], parts[2]) else LocalDate.of(today.year, parts[0], parts[1])
        }
    }
}

internal fun assistantClock(match: MatchResult, inherited: String? = null): Pair<LocalTime, String?> {
    val period = match.groups[1]?.value ?: inherited
    var hour = match.groupValues[2].toInt()
    if (period in listOf("中午", "下午", "晚上") && hour < if (period == "中午") 11 else 12) hour += 12
    if (period == "凌晨" && hour == 12) hour = 0
    val minute = if (match.groups[4] != null) 30 else
        (match.groups[3]?.value ?: match.groups[5]?.value ?: "0").toInt()
    return LocalTime.of(hour, minute) to period
}

internal fun privateAssistantTurn(raw: String, previous: PrivateDraftState?, now: OffsetDateTime): PrivateReply? {
    val text = normalizedAssistantText(raw)
    if (Regex("^(取消|算了|重新开始)[。！! ]*$").matches(text)) return PrivateReply("好的，已清除这次草案。", operation = "clear")
    if (Regex("^\\s*(?:(?:请问|请|帮我|你能|能不能|可以)\\s*)*(?:解释|讲讲|说明|为什么|什么是|什么叫)")
            .containsMatchIn(text)) return null
    val holidays = Regex("节假日|法定假日|假期|放假|调休|补班|元旦|春节|清明|五一|劳动节|端午|中秋|国庆")
    val dayLookup = Regex("查|读取|看|告诉|哪些|有什么|几天|几号|何时|什么时候|哪天|怎么安排|怎么放|怎么调休|放假吗")
    if (holidays.containsMatchIn(text) && dayLookup.containsMatchIn(text) &&
        !Regex("提醒|添加|新建|记一下|记下|取消|修改|预约").containsMatchIn(text)) return null
    if (cinemaFormat.containsMatchIn(text) && cinemaQuestion.containsMatchIn(text) &&
        !Regex("提醒|待办|记一下|记下").containsMatchIn(text)) return null
    if (Regex("待办|任务").containsMatchIn(text) && Regex("没完成|未完成|没做完|未办完|还没做").containsMatchIn(text)) {
        val day = dayPattern.find(text)?.value?.let { assistantDay(it, now.toLocalDate()) }
        return PrivateReply("", operation = "pending", value = day?.toString())
    }
    val review = Regex("(今天|明天|后天).*(有什么|安排吗|忙不忙|有什么事)|查看.*(安排|待办|提醒)|生活节奏|回顾今天")
    if (review.containsMatchIn(text)) {
        val day = dayPattern.find(text)?.value?.let { assistantDay(it, now.toLocalDate()) } ?: now.toLocalDate()
        return PrivateReply("", operation = "review", value = day.toString())
    }
    if (Regex("以后.*提前|出发缓冲").containsMatchIn(text))
        return PrivateReply("", operation = "preference", value = Regex("""(\d+)\s*分钟""").find(text)?.groupValues?.get(1))
    if (Regex("待办|任务").containsMatchIn(text) && Regex("完成|办完").containsMatchIn(text))
        return PrivateReply("", operation = "done", value = text.replace(Regex("帮我|把|待办|任务|标记为|完成|办完|已经"), "").trim())
    if (Regex("协作|邀请|加入|下单|订单|买下|^(请|帮我|我想|我要|给我|准备)*购买|" +
            "实时交通|路况|交通通告|拥堵情况|堵不堵|堵车吗|拥堵吗|(开车|驾车).*(多久|多长时间|多少分钟)|" +
            "一起|大家|多人|聚会|组织.*(会|活动)|约.*(会|饭|球)|到达|通勤|出发|路上|旅行|行程|旅游|比价|比较|对比|预算|天气").containsMatchIn(text))
        return null
    val detected = when {
        text.contains("提醒") -> "reminder"
        Regex("待办|记下|记一下").containsMatchIn(text) -> "task"
        Regex("安排|日程|开会|会议|上课|预约").containsMatchIn(text) -> "agenda"
        else -> null
    } ?: previous?.kind ?: return null
    var state = previous?.takeIf { it.kind == detected } ?: PrivateDraftState(detected)
    return try {
        val day = dayPattern.find(text)?.value?.let { assistantDay(it, now.toLocalDate()).toString() }
        val clocks = clockPattern.findAll(text).take(2).toList()
        val first = clocks.getOrNull(0)?.let { assistantClock(it) }
        val second = clocks.getOrNull(1)?.let { assistantClock(it, first?.second) }
        val duration = durationPattern.find(text)?.let {
            (it.groupValues[1].toDouble() * if (it.groupValues[2] == "小时") 60 else 1).toLong()
        } ?: if (text.contains("半小时")) 30 else state.minutes
        val title = if (state.title.isNotBlank()) state.title else {
            val clean = dayPattern.replace(clockPattern.replace(durationPattern.replace(text, ""), ""), "").replace("半小时", "")
            clean.trim().replace(Regex("^(?:请|帮我|给我|我想|我要|提醒我|提醒|安排|添加待办|待办|记个待办|记下|记一下|创建)+"), "")
                .trim(' ', '，', '。', '、', '：', ':').take(80)
                .takeUnless { Regex("^(?:上午|中午|下午|晚上|早上)?(?:的)?(?:一些|一件)?(?:事情|事|安排|日程)?$").matches(it) }.orEmpty()
        }
        state = state.copy(title = title, day = day ?: state.day, clock = first?.first?.toString() ?: state.clock,
            minutes = duration?.coerceIn(1, 1440), endClock = if (first != null) second?.first?.toString() else state.endClock)
        if (title.isBlank()) return PrivateReply("这件事叫什么？", state)
        if (detected == "task" && state.clock == null)
            return PrivateReply("记下待办「$title」。",state,AssistantEntry("", detected, title))
        val time = state.clock ?: return PrivateReply("安排在什么时候？请告诉我日期和开始时间。", state)
        val localDay = state.day?.let(LocalDate::parse) ?: now.toLocalDate()
        val start = OffsetDateTime.of(localDay, LocalTime.parse(time), now.offset)
        if (!start.isAfter(now)) return PrivateReply("这个时间已经过去。请告诉我下一个日期和时间。",state.copy(clock=null))
        val end = if (detected == "agenda") {
            state.endClock?.let { OffsetDateTime.of(localDay, LocalTime.parse(it), now.offset) }
                ?: state.minutes?.let(start::plusMinutes)
                ?: return PrivateReply("预计多长时间？请补充结束时间或持续时长。", state)
        } else null
        if (end != null && !end.isAfter(start)) return PrivateReply("结束时间需要晚于开始时间。",state.copy(endClock=null))
        val line = "「$title」\n${formatTime(start)}" + (end?.let { " 至 ${formatTime(it)}" } ?: "")
        PrivateReply(line,state,AssistantEntry("",detected,title,apiTime(start),end?.let(::apiTime)))
    } catch (_: java.time.DateTimeException) {
        PrivateReply("时间格式无法识别。请补充明确的日期与时分。", state)
    }
}
