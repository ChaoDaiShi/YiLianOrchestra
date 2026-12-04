package com.yilian.orchestra

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.ZoneId

@Composable
internal fun GoalDetail(goal: Goal, state: OrchestraState, model: OrchestraViewModel) {
    val owner = goal.owns(state.session?.userId)
    val outstanding = state.commands.firstOrNull { it.goalId == goal.id }
    val canWrite = !state.busy && outstanding == null
    val proposed = goal.status == GoalStatus.PROPOSED
    val canInvite = (goal.status == GoalStatus.CREATED || proposed) &&
        goal.candidates.none { it.acceptedCount > 0 || it.rejectedCount > 0 }
    val canPlan = owner && goal.status in setOf(GoalStatus.CREATED, GoalStatus.REPLANNING)
    val canReport = owner && (proposed || goal.status == GoalStatus.APPROVED)
    val canRecord = owner && goal.status == GoalStatus.APPROVED
    val active = goal.candidates.firstOrNull { it.id == goal.activeCandidateId }
    var dialog by rememberSaveable(goal.id) { mutableStateOf<String?>(null) }
    var candidateId by rememberSaveable(goal.id) { mutableStateOf<String?>(null) }
    val selection = goal.candidates.firstOrNull { it.id == candidateId }

    LazyColumn(contentPadding = contentPadding, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Panel {
                StatusTag(goal.status)
                Text(goal.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                val members = goal.participants.joinToString("、") { person ->
                    if (person.role == "owner") "${person.name}（发起人）" else person.name
                }
                Hint("参与者 · $members")
                if (active != null) {
                    SectionTitle("已确认时间")
                    Text(formatWindow(active.time), style = MaterialTheme.typography.bodyMedium)
                }
                if (canRecord && active != null) {
                    Button(onClick = { dialog = "receipt" }, enabled = canWrite) { Text("登记履约回执") }
                }
            }
        }
        if (outstanding != null) {
            item { SyncCommandCard(outstanding, state.busy, model::discardFailure) }
        }
        if (canInvite && goal.inviteCode != null) {
            item { Invitation(goal.id, goal.inviteCode) }
        }
        if (canPlan) {
            item { Proposal(goal, !canWrite) { a, b, c, d -> model.propose(goal, a, b, c, d) } }
        }
        if (goal.candidates.isNotEmpty()) {
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    SectionTitle("候选时间")
                    Hint("方案第 ${goal.planRevision} 版")
                }
            }
        }
        itemsIndexed(goal.candidates, key = { _, candidate -> candidate.id }) { index, candidate ->
            val canEvaluate = !candidate.invalidated && proposed
            val canApprove = canEvaluate && candidate.acceptedCount == goal.participants.size
            Panel {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    SectionTitle("候选 ${index + 1}")
                    if (candidate.invalidated) Hint("已失效")
                }
                Text(formatWindow(candidate.time), style = MaterialTheme.typography.bodyLarge)
                if (!candidate.invalidated) {
                    Hint("可行 ${candidate.acceptedCount}/${goal.participants.size} · 不可行 ${candidate.rejectedCount} · 确认 ${candidate.approvalCount}")
                    candidate.myEvaluation?.let { evaluation ->
                        Hint(if (evaluation) "我的反馈 · 可行" else "我的反馈 · 不可行")
                    }
                    if (candidate.myApproved) Hint("我已确认此候选")
                }
                if (canEvaluate || (canReport && !candidate.invalidated)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (canEvaluate) {
                            FilledTonalButton(enabled = canWrite, onClick = {
                                candidateId = candidate.id
                                dialog = "evaluate"
                            }) { Text("本机评估") }
                        }
                        if (canApprove && !candidate.myApproved) {
                            Button(enabled = canWrite, onClick = {
                                candidateId = candidate.id
                                dialog = "approve"
                            }) { Text("确认时间") }
                        }
                    }
                    if (canReport && !candidate.invalidated) {
                        TextButton(enabled = canWrite, onClick = {
                            candidateId = candidate.id
                            dialog = "event"
                        }) { Text("报告时间变化") }
                    }
                }
            }
        }
        goal.receipt?.let { receipt ->
            item {
                Panel {
                    SectionTitle("履约回执")
                    Text(receipt.note, style = MaterialTheme.typography.bodyLarge)
                    val actor = goal.participants.firstOrNull { it.id == receipt.actorId }
                    Hint("用户报告 · ${actor?.name ?: "发起人"} · ${formatTime(receipt.recordedAt)}")
                }
            }
        }
        if (goal.events.isNotEmpty()) {
            item { SectionTitle("活动记录") }
            itemsIndexed(goal.events.asReversed()) { _, event ->
                Panel {
                    Text(event.description)
                    Hint(formatTime(event.createdAt))
                }
            }
        }
    }

    val close = { dialog = null }
    when (dialog) {
        "evaluate" -> selection?.let { candidate ->
            EvaluationDialog(candidate, state.busyWindow, canWrite, close) { acceptable ->
                model.evaluate(goal, candidate, acceptable)
                close()
            }
        }
        "approve" -> selection?.let { candidate ->
            AlertDialog(
                onDismissRequest = close,
                title = { Text("确认此时间") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(formatWindow(candidate.time))
                        Hint("所有参与者确认同一个候选后，活动时间才会确定。")
                    }
                },
                confirmButton = {
                    TextButton(enabled = canWrite, onClick = { model.approve(goal, candidate); close() }) {
                        Text("提交确认")
                    }
                },
                dismissButton = { TextButton(onClick = close) { Text("取消") } },
            )
        }
        "event" -> selection?.let { candidate ->
            EntryDialog(
                title = "报告时间变化",
                body = "参与者将看到你填写的原因。提交后，此候选时间将失效。",
                label = "变化原因",
                confirmLabel = "报告变化",
                close = close,
                enabled = canWrite,
            ) { reason ->
                model.reportChange(goal, candidate, reason)
                close()
            }
        }
        "receipt" -> EntryDialog(
            title = "登记履约回执",
            body = "参与者可以查看这条用户报告和登记时间。",
            label = "履约说明",
            confirmLabel = "提交回执",
            close = close,
            enabled = canWrite,
            multiline = true,
        ) { note ->
            model.recordReceipt(goal, note)
            close()
        }
    }
}

@Composable
private fun Invitation(goalId: String, code: String) {
    val context = LocalContext.current
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    Panel {
        SectionTitle("邀请参与者")
        Hint("把目标 ID 和邀请码发给参加者。收到首份可行性反馈后，参与名单将锁定。")
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("目标 ID", style = MaterialTheme.typography.labelLarge)
                Text(goalId, style = MaterialTheme.typography.bodyMedium)
                Text("邀请码", style = MaterialTheme.typography.labelLarge)
                Text(code, style = MaterialTheme.typography.bodyMedium)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { clipboard.setPrimaryClip(ClipData.newPlainText("目标 ID", goalId)) }) { Text("复制目标 ID") }
            TextButton(onClick = { clipboard.setPrimaryClip(ClipData.newPlainText("邀请码", code)) }) { Text("复制邀请码") }
        }
    }
}

@Composable
private fun Proposal(goal: Goal, busy: Boolean, submit: (String, String, String, String) -> Unit) {
    val zone = ZoneId.systemDefault()
    val latest = goal.candidates.maxOfOrNull { it.time.end.atZoneSameInstant(zone).toLocalDate() }
    val day = maxOf(latest ?: LocalDate.now(zone), LocalDate.now(zone)).plusDays(1)
    var firstStart by rememberSaveable(goal.id, goal.planRevision) { mutableStateOf("$day 10:00") }
    var firstEnd by rememberSaveable(goal.id, goal.planRevision) { mutableStateOf("$day 11:00") }
    var secondStart by rememberSaveable(goal.id, goal.planRevision) { mutableStateOf("$day 14:00") }
    var secondEnd by rememberSaveable(goal.id, goal.planRevision) { mutableStateOf("$day 15:00") }
    val replan = goal.status == GoalStatus.REPLANNING
    Panel {
        SectionTitle(if (replan) "重新规划" else "提出候选时间")
        Hint(if (replan) "填写两个新候选。仍有效的候选及可行性反馈会保留。" else "与参与者共享两个可供选择的时间。")
        TimeField("候选一开始", firstStart) { firstStart = it }
        TimeField("候选一结束", firstEnd) { firstEnd = it }
        TimeField("候选二开始", secondStart) { secondStart = it }
        TimeField("候选二结束", secondEnd) { secondEnd = it }
        Button(
            enabled = !busy && listOf(firstStart, firstEnd, secondStart, secondEnd).all { it.isNotBlank() },
            onClick = { submit(firstStart, firstEnd, secondStart, secondEnd) },
        ) { Text(if (replan) "提交新方案" else "发布候选时间") }
    }
}

@Composable
private fun EvaluationDialog(candidate: Candidate, busy: TimeWindow?, enabled: Boolean, close: () -> Unit, submit: (Boolean) -> Unit) {
    val available = isLocallyAvailable(candidate.time, busy)
    AlertDialog(
        onDismissRequest = close,
        title = { Text("本机时间评估") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(formatWindow(candidate.time))
                Text(
                    if (available) "本机判断 · 未发现忙碌冲突" else "本机判断 · 与忙碌时段有重叠",
                    fontWeight = FontWeight.SemiBold,
                )
                Hint("请选择要提交给参与者的可行性。本机忙碌时段留在设备上。")
            }
        },
        confirmButton = {
            Row {
                TextButton(enabled = enabled, onClick = { submit(false) }) { Text("提交不可行") }
                TextButton(enabled = enabled, onClick = { submit(true) }) { Text("提交可行") }
            }
        },
        dismissButton = { TextButton(onClick = close) { Text("取消") } },
    )
}
