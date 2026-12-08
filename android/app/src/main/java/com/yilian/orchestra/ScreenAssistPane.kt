package com.yilian.orchestra

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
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
    dailyDraft: (String) -> Unit,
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
                Hint("系统每次单独确认，万象序只在本机识别一帧。识别其他应用时，可先打开该应用，再使用悬浮窗。")
                Button(enabled = !scan.running, onClick = { selected = null; CurrentScreen.start(context) }) {
                    Text(if (scan.running) "正在处理当前屏幕" else "识别当前屏幕")
                }
                if (scan.stage == ScreenScanStage.Failed) Hint(scan.content)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { CurrentScreen.clear(); picker.launch(arrayOf("image/*")) }) { Text("从本机选择图片") }
                    if (selected != null) TextButton(onClick = { selected = null }) { Text("清除") }
                }
            }
        }
        if (scan.stage == ScreenScanStage.Ready && selected == null) item(key = scan.content) {
            var text by remember { mutableStateOf(scan.content) }
            Panel {
                SectionTitle("屏幕识别结果")
                OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), label = { Text("识别结果，可编辑") }, minLines = 3, maxLines = 10)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = text.isNotBlank(), onClick = {
                        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("屏幕识别文字", text))
                    }) { Text("复制文字") }
                    Button(enabled = text.isNotBlank(), onClick = { CurrentScreen.clear(); fillDraft(text) }) { Text("填入助手草稿") }
                }
                TextButton(enabled = text.isNotBlank(), onClick = { CurrentScreen.clear(); lifeDraft(text) }) { Text("核对并加入生活孪生") }
                TextButton(enabled = text.isNotBlank(), onClick = { CurrentScreen.clear(); dailyDraft(text) }) { Text("整理为事务") }
                TextButton(onClick = CurrentScreen::clear) { Text("清除识别结果") }
            }
        }
        selected?.let { source ->
            item(key = source.id) { ScreenImageReview(source, fillDraft, lifeDraft, dailyDraft) }
        }
    }
}

@Composable
private fun ScreenImageReview(selection: ScreenImageSelection, fillDraft: (String) -> Unit, lifeDraft: (String) -> Unit, dailyDraft: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var preview by remember { mutableStateOf<Bitmap?>(null) }
    var text by remember { mutableStateOf("") }
    var completed by remember { mutableStateOf(false) }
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
            if (!completed) {
                Button(enabled = !busy, onClick = {
                    busy = true
                    error = ""
                    scope.launch {
                        try {
                            text = recognizeScreenText(bitmap)
                            completed = true
                            if (text.isBlank()) notice = "未识别到文字。可换一张较清晰的截图。"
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
        if (completed) {
            OutlinedTextField(text, { text = it; notice = "" }, Modifier.fillMaxWidth(),
                label = { Text("识别结果，可编辑") }, minLines = 3, maxLines = 10)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = text.isNotBlank(), onClick = {
                    context.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("截图识别文字", text))
                    notice = "已复制识别文字。"
                }) { Text("复制文字") }
                Button(enabled = text.isNotBlank(), onClick = { fillDraft(text) }) { Text("填入助手草稿") }
            }
            TextButton(enabled = text.isNotBlank(), onClick = { lifeDraft(text) }) { Text("核对并加入生活孪生") }
            TextButton(enabled = text.isNotBlank(), onClick = { dailyDraft(text) }) { Text("整理为事务") }
        }
        if (notice.isNotBlank()) Hint(notice)
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
    }
}
