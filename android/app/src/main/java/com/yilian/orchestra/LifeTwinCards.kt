package com.yilian.orchestra

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.util.Locale

internal fun LifeFeedbackKind.displayName() = when (this) {
    LifeFeedbackKind.ACCEPTED -> "已选择方案"
    LifeFeedbackKind.DECLINED -> "本人选择暂不处理"
    LifeFeedbackKind.USEFUL -> "本人表示有帮助"
    LifeFeedbackKind.NOT_USEFUL -> "本人表示帮助不大"
    LifeFeedbackKind.OUTCOME_CONFIRMED -> "本人确认达成"
    LifeFeedbackKind.OUTCOME_MISSED -> "本人确认未达成"
    LifeFeedbackKind.BAD_TIMING -> "本人表示时间不合适"
    LifeFeedbackKind.NOT_APPLICABLE -> "本人表示建议不适用"
}

@Composable
internal fun LifeFindingCard(
    finding: LifePrediction,
    allEvents: List<LifeEvent>,
    busy: Boolean,
    onViewed: () -> Unit,
    onUnsuitable: (LifeFeedbackKind) -> Unit,
    stopKind: () -> Unit,
    choose: (LifePredictionOption) -> Unit,
) {
    var expanded by remember(finding.id) { mutableStateOf(false) }
    Panel {
        SectionTitle(finding.title)
        Text(finding.explanation)
        Hint(finding.classification.label + " · " +
            finding.domains.joinToString(" · ") { it.label } + " · " + finding.sampleCount + " 条证据")
        Hint(finding.uncertainty)
        TextButton(onClick = {
            expanded = !expanded
            if (expanded) onViewed()
        }) { Text(if (expanded) "收起依据与方案" else "查看依据与方案") }
        if (expanded) {
            Hint(lifeDate(finding.windowStart) + " 至 " + lifeDate(finding.windowEnd) + " · " + finding.modelVersion)
            finding.conditions.forEach { Hint(it) }
            allEvents.filter { it.eventId in finding.evidenceIds }.take(5).forEach { event ->
                Hint(lifeDate(event.occurredAt, event.timezone) + " · " + event.sourceType.displayName() + " · " +
                    (event.label ?: event.domain.label))
            }
            for (option in finding.options) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    TextButton(onClick = { choose(option) }, enabled = !busy) { Text(option.title) }
                    if (option.cost.isNotBlank()) Hint(option.cost)
                    option.at?.let { Hint(lifeDate(it)) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { onUnsuitable(LifeFeedbackKind.BAD_TIMING) }, enabled = !busy) { Text("时间不合适") }
                TextButton(onClick = { onUnsuitable(LifeFeedbackKind.NOT_APPLICABLE) }, enabled = !busy) { Text("不符合情况") }
            }
            TextButton(onClick = stopKind, enabled = !busy) { Text("停用此类建议") }
        }
    }
}

@Composable
internal fun LifePreferenceToggle(
    title: String, snapshot: LifeSnapshot, key: String, busy: Boolean, set: (Boolean) -> Unit,
) {
    val enabled = snapshot.preferences.any { it.key == key && it.enabled }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { set(!enabled) }, enabled = !busy, modifier = Modifier.weight(1f)) { Text(title) }
        Switch(enabled, set, enabled = !busy)
    }
}

@Composable
internal fun LifeSourceRow(source: LifeSource, enabled: Boolean, busy: Boolean, set: (Boolean) -> Unit) {
    val data = when (source) {
        LifeSource.MANUAL -> "本人填写的时间、内容、数值和状态。"
        LifeSource.LOCAL_AGENDA -> "选中的助手计划，以及系统授权后约两周内的占用日程。"
        LifeSource.APP_USAGE -> "Android 9 起读取可配对的屏幕可交互时段。用于观察数字使用，不推算睡眠。"
        LifeSource.SENSEVOICE -> "主动录音在本机转写。只有核对保存的事件进档。"
        LifeSource.SCREEN_OCR -> "仅处理主动选中的图片，并保存本人确认的结构化事件。"
        LifeSource.SPENDING_IMPORT -> "仅保存从所选文件确认的支出和手动设定的预算。"
        LifeSource.TRIP -> "本人填写地点、行程时长和关联安排。"
        LifeSource.LEARNING_FEEDBACK -> "仅保存主动确认的学习状态与练习结果。"
        LifeSource.SOCIAL_FEEDBACK -> "仅保存本人在言涟主动提交的帮助反馈。"
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(source.displayName(), style = MaterialTheme.typography.titleSmall)
            Hint(data)
        }
        Switch(enabled, set, enabled = !busy)
    }
}

private fun number(value: Double): String = String.format(Locale.SIMPLIFIED_CHINESE, "%.1f", value)

@Composable
internal fun LifeBaselineCard(baseline: RoutineBaseline) {
    Panel {
        SectionTitle(baseline.maturity.label)
        Hint(baseline.eventType.displayLifeType() + " · " + baseline.group + " · " + baseline.sampleCount + " 条样本")
        Hint("独立观察 " + baseline.observedDays + " 天 · 有效权重 " + number(baseline.effectiveSamples))
        if (baseline.coverageKnown) Hint("成功观测覆盖 " + number(baseline.completeness * 100) + "%")
        Hint(baseline.uncertainty)
        baseline.typicalMinute?.median?.toInt()?.let { total ->
            Hint("典型开始时间 " + String.format(Locale.SIMPLIFIED_CHINESE, "%02d:%02d", total / 60, total % 60))
        }
        baseline.durationMinutes?.let {
            Hint("时长中位数 " + number(it.median) + " 分钟 · 四分位范围 " +
                number(it.lowerQuartile) + " 至 " + number(it.upperQuartile) + " 分钟")
        }
        baseline.value?.let {
            Hint("数值中位数 " + number(it.median) + " " + baseline.unit.orEmpty() +
                " · 最近平滑值 " + number(it.ewma))
            if (it.changePoint) Hint("窗口内出现变化迹象")
        }
        Hint(lifeDate(baseline.windowStart) + " 至 " + lifeDate(baseline.windowEnd))
    }
}

private fun String.displayLifeType() = when (this) {
    LifeEventTypes.APP_USAGE -> "屏幕可交互时段"
    LifeEventTypes.EXPENSE -> "已发生支出"
    LifeEventTypes.MONTHLY_BUDGET -> "月度预算"
    LifeEventTypes.AGENDA -> "计划日程"
    LifeEventTypes.TASK -> "计划任务"
    LifeEventTypes.TRAVEL -> "出行"
    LifeEventTypes.KNOWLEDGE -> "学习反馈"
    LifeEventTypes.REST_GOAL -> "休息目标"
    LifeEventTypes.USAGE_GOAL -> "手机使用目标"
    "behavior_outcome" -> "行为结果"
    "task_completion" -> "助手任务完成"
    "intervention_outcome" -> "干预结果"
    else -> "生活观察"
}

@Composable
internal fun LifeEvidenceCard(event: LifeEvent, busy: Boolean, correct: () -> Unit, remove: () -> Unit, bridge: (() -> Unit)?) {
    var expanded by remember(event.eventId) { mutableStateOf(false) }
    Panel {
        SectionTitle(event.label ?: event.eventType.displayLifeType())
        Hint(lifeDate(event.occurredAt, event.timezone) + " · " + event.evidenceKind.label + " · " + event.sourceType.displayName())
        event.value?.let { Hint(number(it) + " " + if (event.unit == "minutes") "分钟" else event.unit.orEmpty()) }
        event.endedAt?.let { Hint("结束于 " + lifeDate(it, event.timezone)) }
        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起来源" else "查看来源") }
        if (expanded) {
            Hint("记录于 " + lifeDate(event.observedAt, event.timezone) + " · " + event.timezone.id)
            Hint("来源标识 " + event.sourceReference)
            event.retentionUntil?.let { Hint("本机保存至 " + lifeDate(it, event.timezone)) }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = correct, enabled = !busy) { Text("纠正") }
                TextButton(onClick = remove, enabled = !busy) { Text("删除") }
            }
            if (bridge != null) TextButton(onClick = bridge, enabled = !busy) { Text("在涟桥核对设备与工程") }
        }
    }
}

@Composable
internal fun LifeRunCard(
    run: PersonalFabricRun,
    busy: Boolean,
    approve: () -> Unit,
    cancel: () -> Unit,
    askPermission: () -> Unit,
) {
    Panel {
        SectionTitle(run.title)
        val effect = when (run.effect) {
            "REMINDER" -> "本机提醒"
            "BRIDGE_PREVIEW" -> "涟桥 Windows 预览"
            else -> "修改助手计划"
        }
        Hint(effect + " · " +
            lifeDate(Instant.ofEpochMilli(run.targetAt)))
        run.endAt?.let { Hint("结束 " + lifeDate(Instant.ofEpochMilli(it))) }
        val bridgeLabel = BridgeStatus.entries.firstOrNull { "BRIDGE_" + it.name == run.status }?.label
        Hint(bridgeLabel ?: when (run.status) {
            "PERMISSION_REQUIRED" -> "等待通知授权"
            "BRIDGE_QUEUED" -> "查找已在本机排队"
            else -> when (run.phase) {
                FabricActionPhase.CREATED -> "已创建"
                FabricActionPhase.WAITING_APPROVAL -> "等待本人批准"
                FabricActionPhase.AUTHORIZED -> "已授权"
                FabricActionPhase.SCHEDULED -> "交由系统调度，实际发送时间由系统决定"
                FabricActionPhase.DISPATCHED -> "已提交系统，等待核对"
                FabricActionPhase.ACKNOWLEDGED -> "系统已接受通知请求"
                FabricActionPhase.VERIFIED -> "本机计划已写入并核对"
                FabricActionPhase.CANCELLED -> "已取消"
                FabricActionPhase.REVERTED -> "已撤销"
                FabricActionPhase.PLAN_CHANGED -> "原计划或依据有变动，需重新核对"
                FabricActionPhase.EXPIRED -> "操作时段已过期"
                FabricActionPhase.FAILED -> "无法完成操作，请核对设备和权限"
                FabricActionPhase.UNKNOWN -> "结果待核对"
            }
        })
        val receipt = when (run.receiptKind) {
            PersonalFabricReceiptKind.SYSTEM_ACCEPTED -> "系统已接受通知"
            PersonalFabricReceiptKind.BRIDGE_ARTIFACT_VERIFIED -> "涟桥已验证 PNG 回执"
            PersonalFabricReceiptKind.LOCAL_STATE_VERIFIED -> "本机计划写入回执"
            null -> null
        }
        if (receipt != null && run.receiptAt != null)
            Hint("$receipt " + lifeDate(Instant.ofEpochMilli(run.receiptAt)))
        if (run.canApprove || run.canCancel || run.canUndo) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (run.status == "PERMISSION_REQUIRED") TextButton(onClick = askPermission, enabled = !busy) { Text("开启通知") }
            if (run.canApprove) {
                Button(onClick = approve, enabled = !busy) { Text("核对并批准") }
            }
            if (run.canCancel || run.canUndo) TextButton(onClick = cancel, enabled = !busy) {
                Text(if (run.canUndo) "撤销改期" else "取消")
            }
        }
    }
}

internal fun runCanReportOutcome(runs: List<PersonalFabricRun>, finding: LifePrediction): Boolean =
    runs.any { it.findingId == finding.id && it.canReportOutcome }

@Composable
internal fun LifeModuleLinks(open: (LifeDestination) -> Unit) {
    Panel {
        SectionTitle("相关能力")
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { open(LifeDestination.KNOWLEDGE) }) { Text("知涟") }
            TextButton(onClick = { open(LifeDestination.CHOICES) }) { Text("万象智选") }
            TextButton(onClick = { open(LifeDestination.MICRO) }) { Text("微涟") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { open(LifeDestination.SOCIAL) }) { Text("言涟") }
            TextButton(onClick = { open(LifeDestination.FABRIC) }) { Text("涟序") }
            TextButton(onClick = { open(LifeDestination.BRIDGE) }) { Text("涟桥") }
        }
    }
}

@Composable
internal fun LifeConfirmDelete(title: String, details: String, busy: Boolean, dismiss: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(title) }, text = { Text(details) },
        confirmButton = { TextButton(onClick = confirm, enabled = !busy) { Text("确认") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } })
}
