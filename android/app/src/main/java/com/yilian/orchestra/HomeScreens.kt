package com.yilian.orchestra

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp

@Composable
internal fun GoalsHome(state: OrchestraState, model: OrchestraViewModel) {
    var dialog by rememberSaveable { mutableStateOf<String?>(null) }
    var draftId by rememberSaveable { mutableStateOf<String?>(null) }
    val selectedDraft = state.drafts.firstOrNull { it.id == draftId }

    LazyColumn(contentPadding = contentPadding, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item { GoalOverview(state.goals.size) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = { draftId = null; dialog = "draft" },
                    enabled = !state.busy,
                    modifier = Modifier.weight(1f),
                ) { Text("写下目标") }
                OutlinedButton(
                    onClick = { dialog = if (state.session == null) "session" else "join" },
                    enabled = !state.busy,
                    modifier = Modifier.weight(1f),
                ) { Text("加入协作") }
            }
        }
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionTitle("共享目标")
                state.session?.let { Hint(it.displayName) }
            }
        }
        if (state.session == null) {
            item {
                Panel {
                    Hint("创建临时协作身份后，可以发布共享目标或接受邀请。")
                    OutlinedButton(onClick = { dialog = "session" }, enabled = !state.busy) { Text("设置协作身份") }
                }
            }
        } else if (state.goals.isEmpty()) {
            item { Panel { Hint("暂无共享目标。可以从本机草稿发起协作。") } }
        }
        if (state.commands.isNotEmpty()) {
            item { SectionTitle("同步记录") }
            items(state.commands, key = { it.id }) { command ->
                SyncCommandCard(command, state.busy, model::discardFailure)
            }
        }
        items(state.goals, key = { it.id }) { goal ->
            Surface(
                modifier = Modifier.fillMaxWidth().clickable(enabled = !state.busy) { model.openGoal(goal) },
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surface,
            ) {
                Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusTag(goal.status)
                    Text(goal.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Hint("${goal.participants.size} 位参与者")
                }
            }
        }
        item { SectionTitle("私有草稿") }
        if (state.drafts.isEmpty()) item { Panel { Hint("写下想完成的事。草稿原文保存在这台设备。") } }
        items(state.drafts, key = { it.id }) { draft ->
            Panel {
                Text(draft.original, maxLines = 4, style = MaterialTheme.typography.bodyLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        enabled = !state.busy,
                        onClick = { draftId = draft.id; dialog = "draft" },
                    ) { Text("编辑草稿") }
                    if (draft.sharedGoalId == null) {
                        TextButton(
                            onClick = {
                                draftId = draft.id
                                dialog = if (state.session == null) "session-share" else "share"
                            },
                            enabled = !state.busy && state.commands.none { it.draftId == draft.id },
                        ) { Text("分享目标") }
                    } else {
                        Hint("已发布共享目标")
                    }
                }
            }
        }
    }

    when (dialog) {
        "draft" -> EntryDialog(
            title = if (selectedDraft == null) "写下目标" else "编辑私有草稿",
            body = "把你的目标和私有细节写在这里。",
            label = "私有目标原文",
            initial = selectedDraft?.original.orEmpty(),
            confirmLabel = "保存草稿",
            multiline = true,
            enabled = !state.busy,
            close = { dialog = null },
        ) { original ->
            model.saveDraft(original, selectedDraft)
            dialog = null
        }
        "session", "session-share" -> {
            val forShare = dialog == "session-share"
            EntryDialog(
                title = "设置协作身份",
                body = "参与者可以看到这个昵称。",
                label = "协作昵称",
                confirmLabel = "创建身份",
                close = { dialog = null },
                enabled = !state.busy,
            ) { name ->
                model.startSession(name)
                dialog = if (forShare) "share" else null
            }
        }
        "share" -> selectedDraft?.let { draft ->
            EntryDialog(
                title = "分享目标",
                body = "参与者将看到下方填写的标题。私有目标原文留在本机。",
                label = "共享标题",
                confirmLabel = "发布共享目标",
                close = { dialog = null },
                enabled = !state.busy && state.session != null,
            ) { title ->
                model.publish(draft, title)
                dialog = null
            }
        }
        "join" -> JoinDialog(!state.busy, { dialog = null }) { id, code ->
            model.join(id, code)
            dialog = null
        }
    }
}

@Composable
private fun GoalOverview(count: Int) {
    Surface(color = Color(0xFF204C3F), contentColor = Color(0xFFF2F6EA), shape = RoundedCornerShape(24.dp)) {
        Box(Modifier.fillMaxWidth().padding(20.dp)) {
            Canvas(Modifier.align(Alignment.CenterEnd).size(82.dp)) {
                val line = 1.dp.toPx()
                val mint = Color(0xFF91B8A5)
                drawCircle(mint, radius = size.width * 0.47f, style = Stroke(line))
                drawCircle(mint, radius = size.width * 0.28f, style = Stroke(line))
                drawCircle(Color(0xFFEABB79), radius = 3.dp.toPx(), center = Offset(size.width * 0.73f, size.height * 0.34f))
                drawCircle(mint, radius = 4.dp.toPx())
            }
            Column(Modifier.padding(end = 82.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("目标工作台", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Text("已有 $count 个共享目标", style = MaterialTheme.typography.bodyMedium, color = Color(0xFFC4DCCF))
            }
        }
    }
}

@Composable
internal fun StatusTag(status: GoalStatus) {
    Surface(
        color = if (status == GoalStatus.REPLANNING) MaterialTheme.colorScheme.secondaryContainer
        else MaterialTheme.colorScheme.primaryContainer,
        shape = RoundedCornerShape(32.dp),
    ) {
        Text(status.label, Modifier.padding(horizontal = 9.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun EntryDialog(
    title: String,
    body: String,
    label: String,
    confirmLabel: String,
    close: () -> Unit,
    enabled: Boolean,
    initial: String = "",
    multiline: Boolean = false,
    submit: (String) -> Unit,
) {
    var value by rememberSaveable(title, label, initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Hint(body)
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(label) },
                    singleLine = !multiline,
                    minLines = if (multiline) 3 else 1,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                )
            }
        },
        confirmButton = { TextButton(enabled = enabled && value.isNotBlank(), onClick = { submit(value) }) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = close) { Text("取消") } },
    )
}

@Composable
private fun JoinDialog(enabled: Boolean, close: () -> Unit, submit: (String, String) -> Unit) {
    var id by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("加入协作") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(id, { id = it }, label = { Text("目标 ID") }, singleLine = true)
                OutlinedTextField(code, { code = it }, label = { Text("邀请码") }, singleLine = true)
            }
        },
        confirmButton = {
            TextButton(enabled = enabled && id.isNotBlank() && code.isNotBlank(), onClick = { submit(id, code) }) {
                Text("加入目标")
            }
        },
        dismissButton = { TextButton(onClick = close) { Text("取消") } },
    )
}

@Composable
internal fun LocalSchedule(state: OrchestraState, model: OrchestraViewModel) {
    val window = state.busyWindow
    var start by rememberSaveable(window) { mutableStateOf(window?.start?.let(::formatInputTime).orEmpty()) }
    var end by rememberSaveable(window) { mutableStateOf(window?.end?.let(::formatInputTime).orEmpty()) }
    LazyColumn(contentPadding = contentPadding, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Text("本机设置", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        }
        item { AssistantOverlaySettings() }
        item {
            Panel {
                SectionTitle("私人忙碌时段")
                Hint("此时段保存在本机，用来判断候选时间是否冲突。提交时只共享你选择的可行性。")
                TimeField("忙碌开始", start) { start = it }
                TimeField("忙碌结束", end) { end = it }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = !state.busy && start.isNotBlank() && end.isNotBlank(),
                        onClick = { model.saveBusyWindow(start, end) },
                    ) { Text("保存忙碌时段") }
                    if (window != null) {
                        TextButton(enabled = !state.busy, onClick = model::clearBusyWindow) { Text("清除时段") }
                    }
                }
            }
        }
    }
}

@Composable
internal fun TimeField(label: String, value: String, change: (String) -> Unit) {
    OutlinedTextField(
        value, change,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        placeholder = { Text("YYYY-MM-DD HH:mm") },
        singleLine = true,
    )
}

@Composable
internal fun SyncCommandCard(command: PendingCommand, busy: Boolean, discard: (String) -> Unit) {
    Panel {
        Text(command.label, style = MaterialTheme.typography.titleSmall)
        val failure = command.failure
        if (failure == null) {
            Hint("待同步 · 联网后提交")
        } else {
            Text("同步未完成", color = MaterialTheme.colorScheme.error)
            Hint(failure)
            TextButton(enabled = !busy, onClick = { discard(command.id) }) { Text("移除失败记录") }
        }
    }
}
