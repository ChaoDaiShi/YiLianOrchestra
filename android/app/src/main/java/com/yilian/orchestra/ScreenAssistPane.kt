package com.yilian.orchestra

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ScreenAssistPane(
    shared: ScreenImageSelection?, consumeShared: () -> Unit, fillDraft: (String) -> Unit, lifeDraft: (String) -> Unit,
    dailyDraft: (String) -> Unit, reviewSchedule: (DailyDocument) -> Unit,
) {
    val context = LocalContext.current
    val scan by CurrentScreen.state.collectAsStateWithLifecycle()
    var selected by remember { mutableStateOf<ScreenImageSelection?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) selected = ScreenImageSelection(uri)
    }
    LaunchedEffect(shared?.id) {
        if (shared != null) {
            selected = shared
            consumeShared()
        }
    }
    LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Panel {
                SectionTitle("当前屏幕")
                Hint("每次经系统授权后在本机识别一帧，整理待办、日程和网址线索。画面在其他应用时，可以使用悬浮窗发起识别。")
                Button(enabled = !scan.running, onClick = { selected = null; CurrentScreen.start(context) }) {
                    Text(if (scan.running) "正在处理当前屏幕" else "识别当前屏幕")
                }
                if (scan.stage == ScreenScanStage.Failed) Hint(scan.content)
                ScreenActions {
                    OutlinedButton(onClick = { CurrentScreen.clear(); picker.launch(arrayOf("image/*")) }) { Text("从本机选择图片") }
                    if (selected != null) TextButton(onClick = { selected = null }) { Text("清除") }
                }
            }
        }
        val recognized = scan.recognition
        if (scan.stage == ScreenScanStage.Ready && selected == null && recognized != null) item(key = scan.content) {
            ScreenReview(
                recognized,
                fillDraft = { CurrentScreen.clear(); fillDraft(it) },
                dailyDraft = { CurrentScreen.clear(); dailyDraft(it) },
                lifeDraft = { CurrentScreen.clear(); lifeDraft(it) },
                reviewSchedule = { CurrentScreen.clear(); reviewSchedule(it) },
                clear = CurrentScreen::clear,
            )
        }
        selected?.let { source ->
            item(key = source.id) { ScreenImageReview(source, fillDraft, lifeDraft, dailyDraft, reviewSchedule) }
        }
    }
}

@Composable
private fun ScreenImageReview(
    selection: ScreenImageSelection, fillDraft: (String) -> Unit, lifeDraft: (String) -> Unit,
    dailyDraft: (String) -> Unit, reviewSchedule: (DailyDocument) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var preview by remember { mutableStateOf<Bitmap?>(null) }
    var recognized by remember { mutableStateOf<ScreenRecognition?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }

    LaunchedEffect(selection.id) {
        val uri = selection.uri
        if (uri == null || uri.scheme != "content") {
            error = "未收到可读取的图片，请重新选择。"
            return@LaunchedEffect
        }
        try {
            preview = loadScreenPreview(context, uri)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = "无法预览此图片，请重新选择。"
        }
    }

    Panel {
        val bitmap = preview
        if (bitmap == null && error.isBlank()) Hint("正在载入图片预览。")
        if (bitmap != null) {
            SectionTitle("图片预览")
            Image(bitmap.asImageBitmap(), contentDescription = "待识别的图片预览",
                modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp), contentScale = ContentScale.Fit)
            if (recognized?.text.isNullOrBlank()) {
                Button(enabled = !busy, onClick = {
                    busy = true
                    error = ""
                    scope.launch {
                        try {
                            val result = recognizeScreenReview(bitmap)
                            recognized = result
                            notice = if (result.text.isBlank()) "未识别到文字。可换一张较清晰的截图。" else ""
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            error = "本机文字识别失败，请重试。"
                        } finally {
                            busy = false
                        }
                    }
                }) { Text(if (busy) "正在本机识别" else "确认在本机识别") }
            }
        }
        if (notice.isNotBlank()) Hint(notice)
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
    }
    recognized?.takeIf { it.text.isNotBlank() }?.let {
        ScreenReview(it, fillDraft, dailyDraft, lifeDraft, reviewSchedule)
    }
}

@Composable
private fun ScreenReview(
    recognition: ScreenRecognition, fillDraft: (String) -> Unit, dailyDraft: (String) -> Unit,
    lifeDraft: (String) -> Unit, reviewSchedule: (DailyDocument) -> Unit, clear: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    var selected by remember(recognition) { mutableStateOf<ScreenClue?>(null) }
    var text by remember(recognition) { mutableStateOf(recognition.text) }
    var showPassages by remember(recognition) { mutableStateOf(false) }
    var copied by remember(recognition) { mutableStateOf(false) }
    fun copy(label: String, content: String) {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, content))
        copied = true
    }

    if (selected == null && (recognition.clues.isNotEmpty() || recognition.scheduleTable != null)) {
        Panel {
            SectionTitle("可从画面整理的内容")
            Hint("请对照原文核对线索。相对日期需要确认原消息时间。")
            recognition.scheduleTable?.let { table ->
                Text("日程表片段")
                Hint(table.first().joinToString(" · "))
                OutlinedButton(onClick = {
                    reviewSchedule(DailyDocument("截图日程表", "SCREEN_TABLE", recognition.text, table, mustReviewLayout = true))
                }) { Text("核对并导入日程表") }
            }
            for (clue in recognition.clues) {
                OutlinedButton(onClick = { selected = clue; text = clue.source; copied = false }) {
                    Text(clue.kind.label + " · " + clue.title)
                }
            }
        }
    }

    Panel {
        SectionTitle(selected?.kind?.label ?: "识别原文")
        selected?.let { clue ->
            if (clue.timeClues.isNotEmpty()) Hint("时间 · " + clue.timeClues.joinToString("、"))
            if (clue.location.isNotBlank()) Hint("地点 · " + clue.location)
            if (clue.materials.isNotBlank()) Hint("材料 · " + clue.materials)
            if (clue.action == "CHANGE") Hint("原文可能涉及变更，请核对现有事务。")
            if (clue.action == "CANCEL") Hint("原文可能涉及取消，请核对现有事务。")
        }
        ScreenActions {
            if (recognition.passages.size > 1) TextButton(onClick = { showPassages = !showPassages }) {
                Text(if (showPassages) "收起段落" else "选取段落")
            }
            if (selected != null || text != recognition.text) TextButton(onClick = {
                selected = null; text = recognition.text; copied = false
            }) { Text("恢复全文") }
        }
        if (showPassages) {
            for (passage in recognition.passages) {
                TextButton(onClick = {
                    selected = null; text = passage; showPassages = false; copied = false
                }) { Text(passage.lineSequence().first().take(56), maxLines = 2) }
            }
        }
        OutlinedTextField(text, { text = it; copied = false }, Modifier.fillMaxWidth(),
            label = { Text("选用文字，可编辑") }, minLines = 3, maxLines = 10)
        ScreenActions {
            val clue = selected
            when (clue?.kind) {
                ScreenClueKind.OBLIGATION -> Button(enabled = text.isNotBlank(), onClick = { dailyDraft(text) }) {
                    Text("到收件箱核对")
                }
                ScreenClueKind.SCHEDULE -> Button(enabled = text.isNotBlank(), onClick = { fillDraft("安排 " + text) }) {
                    Text("准备日程草稿")
                }
                ScreenClueKind.LINK -> {
                    val urls = remember(text) { screenWebLinks(text) }
                    val url = urls.firstOrNull { it == clue.title } ?: urls.singleOrNull()
                    if (url != null) Button(onClick = { copy("识别出的链接", url) }) { Text("复制链接") }
                }
                null -> Unit
            }
            OutlinedButton(enabled = text.isNotBlank(), onClick = { copy("屏幕识别文字", text) }) { Text("复制文字") }
            TextButton(enabled = text.isNotBlank(), onClick = { fillDraft(text) }) { Text("填入助手草稿") }
            if (clue?.kind != ScreenClueKind.OBLIGATION) {
                TextButton(enabled = text.isNotBlank(), onClick = { dailyDraft(text) }) { Text("整理为事务") }
            }
            TextButton(enabled = text.isNotBlank(), onClick = { lifeDraft(text) }) { Text("核对并加入生活孪生") }
            if (clear != null) TextButton(onClick = clear) { Text("清除识别结果") }
        }
        if (copied) Hint("已复制到剪贴板。")
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScreenActions(content: @Composable () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        content()
    }
}
