package com.yilian.orchestra

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalTime
import java.time.temporal.ChronoUnit

@Composable
internal fun LifeInterventionControls(
    value: LifeInterventionSettings,
    busy: Boolean,
    askPermission: () -> Unit,
    save: (LifeInterventionSettings) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    var from by remember(value) { mutableStateOf(value.quietFrom.toString()) }
    var until by remember(value) { mutableStateOf(value.quietUntil.toString()) }
    var budget by remember(value) { mutableStateOf(value.dailyBudget.toString()) }
    val start = runCatching { LocalTime.parse(from) }.getOrNull()
    val end = runCatching { LocalTime.parse(until) }.getOrNull()
    val limit = budget.toIntOrNull()?.takeIf { it in 0..5 }

    TextButton(onClick = { open = !open }) { Text(if (open) "收起提示偏好" else "提示偏好") }
    if (!open) return
    TextButton(enabled = !busy, onClick = { save(value.copy(notificationOptIn = !value.notificationOptIn)) }) {
        Text(if (value.notificationOptIn) "关闭主动通知" else "允许主动通知")
    }
    if (value.notificationOptIn) TextButton(onClick = askPermission) { Text("系统通知授权") }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(from, { from = it }, Modifier.weight(1f), label = { Text("静音开始") }, singleLine = true)
        OutlinedTextField(until, { until = it }, Modifier.weight(1f), label = { Text("静音结束") }, singleLine = true)
    }
    OutlinedTextField(budget, { budget = it }, Modifier.fillMaxWidth(), label = { Text("每日通知上限（0–5）") }, singleLine = true)
    Button(enabled = !busy && start != null && end != null && limit != null, onClick = {
        if (start != null && end != null && limit != null)
            save(value.copy(quietFrom = start, quietUntil = end, dailyBudget = limit))
    }) { Text("保存提示偏好") }
    value.mutedUntil?.takeIf { it > Instant.now() }?.let { Hint("已静音至 " + lifeDate(it)) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(enabled = !busy, onClick = { save(value.copy(mutedUntil = Instant.now().plus(1, ChronoUnit.HOURS))) }) {
            Text("静音一小时")
        }
        if (value.mutedUntil != null) TextButton(enabled = !busy, onClick = { save(value.copy(mutedUntil = null)) }) {
            Text("恢复提示")
        }
    }
    value.disabled.forEach { kind ->
        TextButton(enabled = !busy, onClick = { save(value.copy(disabled = value.disabled - kind)) }) {
            Text("恢复" + kind.preferenceLabel())
        }
    }
}

private fun LifeFindingKind.preferenceLabel() = when (this) {
    LifeFindingKind.TIME_DEVIATION -> "时间偏离建议"
    LifeFindingKind.VALUE_DEVIATION -> "数值偏离建议"
    LifeFindingKind.JOINT_DEVIATION -> "多维变化建议"
    LifeFindingKind.TREND_CHANGE -> "趋势变化建议"
    LifeFindingKind.GOAL_CONFLICT -> "目标冲突建议"
    LifeFindingKind.ENVIRONMENT_CONDITION -> "外部条件建议"
    LifeFindingKind.OPPORTUNITY -> "生活机会建议"
}
