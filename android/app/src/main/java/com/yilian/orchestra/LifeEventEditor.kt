package com.yilian.orchestra

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Currency
import java.util.UUID

internal data class LifeDraft(val source: LifeSource, val text: String)

internal fun LifeSource.displayName() = when (this) {
    LifeSource.MANUAL -> "手动记录"
    LifeSource.LOCAL_AGENDA -> "日历与本机计划"
    LifeSource.APP_USAGE -> "屏幕可交互时段"
    LifeSource.SENSEVOICE -> "SenseVoice 语音"
    LifeSource.SCREEN_OCR -> "截图 OCR"
    LifeSource.SPENDING_IMPORT -> "消费文件"
    LifeSource.TRIP -> "主动选择的行程"
    LifeSource.LEARNING_FEEDBACK -> "知涟学习反馈"
    LifeSource.SOCIAL_FEEDBACK -> "言涟自愿反馈"
}

private val absoluteTime = Regex("""\d{4}[-/年]\d{1,2}[-/月]\d{1,2}日?[ T]+\d{1,2}[:：]\d{2}(?::\d{2})?(?:Z|[+-]\d{2}:\d{2})?""")
private val draftAmount = Regex("""(?:人民币|[￥¥])\s*(\d+(?:\.\d{1,2})?)|(\d+(?:\.\d{1,2})?)\s*元""")
private val timeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")

private fun extractedTime(text: String): String {
    val match = absoluteTime.find(text)?.value ?: return ""
    val parts = Regex("""(\d{4})[-/年](\d{1,2})[-/月](\d{1,2})日?[ T]+(\d{1,2})[:：](\d{2})(.*)""")
        .matchEntire(match)?.groupValues ?: return ""
    return parts[1] + "-" + parts[2].padStart(2, '0') + "-" + parts[3].padStart(2, '0') +
        " " + parts[4].padStart(2, '0') + ":" + parts[5] + parts[6]
}

private fun parseLifeTime(text: String, fallbackZone: ZoneId): Pair<Instant, ZoneId> {
    val normalized = text.trim().replace(' ', 'T')
    val offset = runCatching { OffsetDateTime.parse(normalized) }.getOrNull()
    if (offset != null) return offset.toInstant() to offset.offset
    val local = try {
        LocalDateTime.parse(normalized)
    } catch (_: DateTimeException) {
        throw IllegalArgumentException("时间格式为 yyyy-MM-dd HH:mm，可附加本地偏移（如 +08:00）。")
    }
    val offsets = fallbackZone.rules.getValidOffsets(local)
    require(offsets.size == 1) { "此本地时间处于时钟切换，需填写明确的时区偏移。" }
    return local.toInstant(offsets.single()) to fallbackZone
}

internal data class LifeEditableType(val id: String, val label: String)

private val observation = LifeEditableType("observation", "本人观察")
private val expense = LifeEditableType(LifeEventTypes.EXPENSE, "已发生支出")
private val budget = LifeEditableType(LifeEventTypes.MONTHLY_BUDGET, "每月预算")
private val agenda = LifeEditableType(LifeEventTypes.AGENDA, "计划日程")
private val task = LifeEditableType(LifeEventTypes.TASK, "计划任务")
private val travel = LifeEditableType(LifeEventTypes.TRAVEL, "所选行程与时长")
private val rest = LifeEditableType(LifeEventTypes.REST_GOAL, "自定休息目标时段")
private val knowledge = LifeEditableType(LifeEventTypes.KNOWLEDGE, "学习反馈")
private val exercise = LifeEditableType("behavior_outcome", "本人确认的行为结果")

private fun lifeTypes(domain: LifeDomain): List<LifeEditableType> = when (domain) {
    LifeDomain.RHYTHM -> listOf(observation, rest)
    LifeDomain.SCHEDULE -> listOf(agenda, observation)
    LifeDomain.WORK -> listOf(task, observation)
    LifeDomain.SPENDING -> listOf(expense, budget, observation)
    LifeDomain.TRAVEL -> listOf(travel, observation)
    LifeDomain.KNOWLEDGE, LifeDomain.LEARNING -> listOf(knowledge, observation)
    LifeDomain.HABIT, LifeDomain.SOCIAL -> listOf(observation, exercise)
    else -> listOf(observation)
}

@Composable
internal fun <T> LifePick(label: String, value: T, values: List<T>, display: (T) -> String, onChange: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Box {
        OutlinedButton(onClick = { open = true }) { Text("$label · " + display(value)) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, modifier = Modifier.heightIn(max = 320.dp)) {
            values.forEach { choice ->
                DropdownMenuItem(text = { Text(display(choice)) }, onClick = {
                    open = false
                    onChange(choice)
                })
            }
        }
    }
}

@Composable
internal fun LifeEventEditor(
    initialDomain: LifeDomain,
    draft: LifeDraft?,
    editing: LifeEvent?,
    agendaEvents: List<LifeEvent>,
    sourceEnabled: (LifeSource) -> Boolean,
    saveError: String,
    busy: Boolean,
    dismiss: () -> Unit,
    save: (LifeEvent, LifeEvent?, Boolean) -> Unit,
) {
    val zone = editing?.timezone ?: ZoneId.systemDefault()
    val guessedAmount = remember(draft) { draftAmount.find(draft?.text.orEmpty())?.groupValues?.drop(1)?.firstOrNull(String::isNotBlank) }
    var domain by remember { mutableStateOf(editing?.domain ?: if (guessedAmount != null) LifeDomain.SPENDING else initialDomain) }
    val originalType = editing?.let { LifeEditableType(it.eventType, "原记录类别") }
    var type by remember { mutableStateOf(originalType ?: lifeTypes(domain).first()) }
    var label by remember { mutableStateOf(editing?.label ?: draft?.text.orEmpty()) }
    var whenText by remember {
        mutableStateOf(editing?.occurredAt?.atZone(zone)?.toOffsetDateTime()?.toString()
            ?: if (draft != null) extractedTime(draft.text) else LocalDateTime.now(zone).format(timeFormatter))
    }
    var end by remember { mutableStateOf(editing?.endedAt?.atZone(zone)?.toOffsetDateTime()?.toString().orEmpty()) }
    var value by remember { mutableStateOf(editing?.value?.toString() ?: guessedAmount.orEmpty()) }
    var unit by remember { mutableStateOf(editing?.unit ?: "CNY") }
    var category by remember { mutableStateOf(editing?.category.orEmpty()) }
    var linked by remember { mutableStateOf<LifeEvent?>(null) }
    var error by remember { mutableStateOf("") }
    val source = editing?.sourceType ?: draft?.source ?: if (type == travel) LifeSource.TRIP else LifeSource.MANUAL
    val needsGrant = !sourceEnabled(source)
    var grant by remember(source) { mutableStateOf(false) }
    val planned = type.id in setOf(agenda.id, task.id, rest.id)
    val expenseOrBudget = domain == LifeDomain.SPENDING && type.id in setOf(expense.id, budget.id)
    val timed = planned || editing?.endedAt != null || type == observation
    val numeric = expenseOrBudget || type.id == travel.id || editing?.value != null

    fun submit() {
        try {
            require(label.isNotBlank()) { "请填写本人确认的记录内容。" }
            val now = Instant.now()
            val (start, startZone) = parseLifeTime(whenText, zone)
            val until = if (timed && end.isNotBlank()) parseLifeTime(end, startZone).first else null
            require(!planned || until != null) { "请填写结束时间。" }
            require(until == null || until > start) { "结束时间需晚于开始。" }
            require(planned || type == travel || (start <= now && (until == null || until <= now))) { "请填写已经发生的时间。" }
            val amount = if (numeric) value.trim().toDoubleOrNull() else null
            require(!numeric || amount != null && amount.isFinite() && amount >= 0.0 &&
                (!expenseOrBudget && type.id != travel.id || amount > 0.0)) { "请填写有效数值。" }
            val measurement = when {
                expenseOrBudget -> runCatching { Currency.getInstance(unit.trim().uppercase()).currencyCode }.getOrNull()
                    ?: throw IllegalArgumentException("请填写币种代码，例如 CNY。")
                type.id == travel.id -> "minutes"
                else -> editing?.unit
            }
            require(type.id != expense.id || category.isNotBlank()) { "请填写支出类别。" }
            val id = editing?.eventId ?: UUID.randomUUID().toString()
            val evidence = editing?.evidenceKind ?: when {
                planned || type.id == travel.id && start > now -> LifeEvidence.PLANNED
                type.id in setOf(knowledge.id, exercise.id) -> LifeEvidence.OUTCOME
                else -> LifeEvidence.USER_REPORTED
            }
            val shape = when {
                until != null -> LifeEventShape.INTERVAL
                type.id == travel.id -> LifeEventShape.DURATION
                else -> LifeEventShape.POINT
            }
            val record = editing?.copy(
                occurredAt = start, observedAt = now, timezone = startZone, endedAt = until, value = amount, unit = measurement,
                shape = shape, label = label.trim(), category = category.trim().ifEmpty { null },
            ) ?: LifeEvent(
                id, domain, type.id, start, now, startZone, source, "confirmed:$id", evidence, shape, until,
                amount, measurement, label.trim(), category.trim().ifEmpty { null },
            )
            save(record, linked, needsGrant && grant)
        } catch (invalid: IllegalArgumentException) {
            error = invalid.message.orEmpty()
        }
    }

    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(if (editing != null) "纠正记录" else "确认生活记录") },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Hint(source.displayName())
                if (editing == null) {
                    LifePick("维度", domain, LifeDomain.entries, LifeDomain::label) {
                        domain = it
                        type = lifeTypes(it).first()
                    }
                    LifePick("类别", type, lifeTypes(domain), LifeEditableType::label) { type = it }
                }
                OutlinedTextField(label, { label = it }, Modifier.fillMaxWidth(), label = { Text("内容") }, minLines = 2, maxLines = 5)
                OutlinedTextField(whenText, { whenText = it }, Modifier.fillMaxWidth(), label = { Text("发生或计划开始时间") }, singleLine = true)
                Hint("yyyy-MM-dd HH:mm · " + zone.id)
                if (timed) OutlinedTextField(end, { end = it }, Modifier.fillMaxWidth(),
                    label = { Text(if (planned) "计划结束时间" else "结束时间（选填）") }, singleLine = true)
                if (numeric) OutlinedTextField(value, { value = it }, Modifier.fillMaxWidth(),
                    label = { Text(if (type.id == travel.id) "行程时长（分钟）" else "数值") }, singleLine = true)
                if (expenseOrBudget) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(unit, { unit = it }, Modifier.weight(1f), label = { Text("币种") }, singleLine = true)
                    OutlinedTextField(category, { category = it }, Modifier.weight(2f),
                        label = { Text(if (type.id == expense.id) "类别" else "预算类别（选填）") }, singleLine = true)
                }
                if (editing == null && type == travel && agendaEvents.isNotEmpty()) {
                    LifePick("到达事项", linked, listOf(null) + agendaEvents, { it?.label ?: "不关联" }) { linked = it }
                }
                if (needsGrant) Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(grant, { grant = it })
                    Text("允许生活孪生保存本人确认的" + source.displayName() + "。")
                }
                if (error.isNotBlank()) Hint(error)
                if (saveError.isNotBlank()) Hint(saveError)
            }
        },
        confirmButton = { TextButton(onClick = ::submit, enabled = !busy && (!needsGrant || grant)) { Text("确认保存") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}
