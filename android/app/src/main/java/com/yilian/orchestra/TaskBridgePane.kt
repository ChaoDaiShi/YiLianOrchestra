package com.yilian.orchestra

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import java.io.IOException
import java.security.MessageDigest
import java.time.OffsetDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private data class BridgePreview(val taskId: String, val png: ByteArray, val bitmap: Bitmap, val sha256: String)

@Composable
internal fun TaskBridgePane(
    session: Session?,
    sessionBusy: Boolean,
    share: TaskBridgeShare?,
    consumeShare: () -> Unit,
    openAccount: () -> Unit,
    adoptSession: (Session) -> Unit,
    submitLookup: (Session, String, BlendClue, String?) -> Unit,
    requestedTaskId: String? = null,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current
    val sync = remember(context) { OrchestraSync.get(context) }
    val api = remember(sync) { TaskBridgeApi(sync.remote) }
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    var filename by rememberSaveable { mutableStateOf("") }
    var sizeText by rememberSaveable { mutableStateOf("") }
    var lifeEventId by rememberSaveable(session?.userId) { mutableStateOf<String?>(null) }
    var lifeFilename by rememberSaveable(session?.userId) { mutableStateOf<String?>(null) }
    var clueError by rememberSaveable { mutableStateOf<String?>(null) }
    var accountCode by rememberSaveable { mutableStateOf("") }
    var confirmSwitch by rememberSaveable { mutableStateOf(false) }
    var selectedDevice by rememberSaveable(session?.userId) { mutableStateOf<String?>(null) }
    val (devices, tasks, lookups) = key(session?.userId) {
        val deviceFlow = remember(session) { session?.let(sync::bridgeDevices) ?: flowOf(emptyList()) }
        val taskFlow = remember(session) { session?.let(sync::bridgeTasks) ?: flowOf(emptyList()) }
        val lookupFlow = remember(session) { session?.let(sync::bridgeCommands) ?: flowOf(emptyList()) }
        Triple(deviceFlow.collectAsStateWithLifecycle(emptyList()).value,
            taskFlow.collectAsStateWithLifecycle(emptyList()).value,
            lookupFlow.collectAsStateWithLifecycle(emptyList()).value)
    }
    var windowsPairing by remember(session) { mutableStateOf<BridgePairing?>(null) }
    var accountPairing by remember(session) { mutableStateOf<BridgePairing?>(null) }
    var confirmRevoke by remember { mutableStateOf<BridgeDevice?>(null) }
    var working by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var loadError by remember(session) { mutableStateOf("") }
    var devicesCurrent by remember(session) { mutableStateOf(false) }
    var preview by remember(session) { mutableStateOf<BridgePreview?>(null) }
    var shareTaskId by rememberSaveable(session?.userId) { mutableStateOf<String?>(null) }

    val parsedSize = sizeText.trim().toLongOrNull()?.takeIf { it >= 0 }
    val clue = blendClue(filename.trim(), parsedSize)
    val device = devices.firstOrNull { it.id == selectedDevice && !it.revoked }

    fun report(error: Exception): String {
        return error.message?.takeIf { it.isNotBlank() } ?: "操作暂未完成，请刷新后重试。"
    }

    fun perform(action: suspend () -> Unit) {
        if (working) return
        working = true
        message = ""
        scope.launch {
            try {
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                message = report(error)
            } finally {
                working = false
            }
        }
    }

    suspend fun refresh(active: Session) {
        sync.refreshBridge(active)
        loadError = ""
        devicesCurrent = true
    }

    fun connectAccount() = perform {
        val linked = api.pairAccount(accountCode.trim())
        accountCode = ""
        adoptSession(linked)
        message = "已接续「${linked.displayName}」。"
    }

    val savePng = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        val value = preview
        if (uri != null && value != null) perform {
            withContext(Dispatchers.IO) {
                val output = context.contentResolver.openOutputStream(uri)
                    ?: throw IOException("无法打开所选保存位置。")
                output.use { it.write(value.png) }
            }
            message = "已保存 PNG。"
        }
    }

    val openSource = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val task = tasks.firstOrNull { it.id == shareTaskId && it.canRetryLookup }
        shareTaskId = null
        if (uri != null && task != null) perform {
            val source = readBlendClue(context, uri)
            if (source == null || !matchesBridgeSource(source, task.filename, task.size)) {
                throw IOException("请选择任务中的原件「${task.filename}」。")
            }
            val send = Intent(Intent.ACTION_SEND).apply {
                type = context.contentResolver.getType(uri) ?: "application/octet-stream"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newUri(context.contentResolver, source.filename, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(send, "选择工程接收端"))
        }
    }

    LaunchedEffect(share?.id) {
        if (share != null) {
            clueError = share.error
            lifeEventId = share.lifeEventId
            lifeFilename = share.clue?.filename
            share.clue?.let {
                filename = it.filename
                sizeText = it.size?.toString().orEmpty()
            }
            consumeShare()
        }
    }

    LaunchedEffect(session, working, lifecycle) {
        if (session == null || working) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                try {
                    refresh(session)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    devicesCurrent = false
                    loadError = report(error)
                }
                delay(3_000)
            }
        }
    }

    LazyColumn(Modifier.fillMaxSize().imePadding(), state = list, contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Panel {
                SectionTitle("涟桥")
                Hint("在配对的 Windows 上查找 Blender 工程，确认工程与帧号后取回 PNG。")
                session?.let { Hint("当前身份 · ${it.displayName}") }
                OutlinedTextField(
                    value = accountCode, onValueChange = { accountCode = it },
                    modifier = Modifier.fillMaxWidth(), label = { Text("另一端的身份接续码") }, singleLine = true,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = !working && !sessionBusy && accountCode.isNotBlank(), onClick = {
                        if (session == null) connectAccount() else confirmSwitch = true
                    }) { Text("接续身份") }
                    if (session != null) OutlinedButton(enabled = !working, onClick = {
                        perform { accountPairing = api.pairing(session, "account") }
                    }) { Text("生成接续码") }
                }
                accountPairing?.let { BridgeCode(it, "在另一端输入此码以接续当前身份", "复制接续码") }
                if (session == null) {
                    Button(enabled = !sessionBusy && !working, onClick = openAccount) { Text("打开账号") }
                }
            }
        }
        item {
            Panel {
                SectionTitle("Windows 设备")
                if (session != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(enabled = !working, onClick = {
                            perform { windowsPairing = api.pairing(session, "windows") }
                        }) { Text("生成配对码") }
                        OutlinedButton(enabled = !working, onClick = { perform { refresh(session) } }) { Text("刷新") }
                    }
                    windowsPairing?.let { BridgeCode(it, "在 Windows 涟桥配对命令中输入此码", "复制配对码") }
                    if (devices.isEmpty()) Hint("暂无已配对的 Windows 设备。")
                    for (item in devices) {
                        if (item.revoked) {
                            Hint("${item.name} · 已撤销")
                            continue
                        }
                        BridgeChoice(item.id == selectedDevice, !working, { selectedDevice = item.id }) {
                            Text(item.name)
                            val status = when {
                                !devicesCurrent -> "上次同步"
                                item.online -> "在线"
                                else -> "离线"
                            }
                            val lastSeen = item.lastSeenAt?.let { " · 最近在线 ${bridgeTime(it)}" }.orEmpty()
                            Hint(status + lastSeen)
                            if (!item.canLookup) Hint("查找不可用。请运行并连接最新版 Windows 涟桥代理。")
                            else if (!item.canRenderPreview) Hint("渲染不可用。请在 Windows 代理中配置 Blender。")
                        }
                        TextButton(enabled = !working, onClick = { confirmRevoke = item }) { Text("撤销 ${item.name}") }
                    }
                } else if (BuildConfig.API_URL.isBlank()) Hint("云端服务未连接。请使用已配置服务地址的安装包。")
                else Hint("接续或建立协作身份后，可以管理 Windows 设备。")
            }
        }
        item {
            Panel {
                SectionTitle("查找 Blender 工程")
                Hint("可从文件管理器共享 .blend 工程，也可手动填写文件名。涟桥只发送查找线索。")
                clueError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                OutlinedTextField(filename, { filename = it; clueError = null }, Modifier.fillMaxWidth(),
                    label = { Text("工程文件名") }, singleLine = true,
                    isError = filename.isNotBlank() && clue == null,
                    supportingText = { Text("填写要查找的 .blend 文件名") })
                OutlinedTextField(sizeText, { sizeText = it }, Modifier.fillMaxWidth(),
                    label = { Text("文件大小（字节，选填）") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = sizeText.isNotBlank() && parsedSize == null)
                when {
                    device == null -> Hint("请选择接收任务的 Windows 设备。")
                    !device.canLookup -> Hint("请在 Windows 运行最新版代理，回到这里刷新设备后再查找。")
                    !devicesCurrent -> Hint("当前无法确认设备在线状态，查找请求将在联网后提交。")
                    !device.online -> Hint("${device.name} 当前离线。任务将在设备上线后查找。")
                }
                if (session != null) {
                    Button(enabled = !working && device?.canLookup == true && clue != null &&
                        (sizeText.isBlank() || parsedSize != null), onClick = {
                        if (device == null || clue == null) return@Button
                        submitLookup(session, device.id, clue, lifeEventId.takeIf { clue.filename == lifeFilename })
                        lifeEventId = null
                        lifeFilename = null
                        filename = ""
                        sizeText = ""
                        scope.launch { list.animateScrollToItem(3) }
                    }) { Text(device?.let { "在 ${it.name} 查找" } ?: "查找工程") }
                }
            }
        }
        item {
            Column(Modifier.padding(horizontal = 2.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionTitle("任务")
                if (message.isNotBlank()) Hint(message)
                if (loadError.isNotBlank()) Text(loadError, color = MaterialTheme.colorScheme.error)
                if (tasks.isEmpty() && lookups.isEmpty() && session != null && loadError.isBlank()) Hint("尚无 Blender 任务。")
            }
        }
        if (session != null) items(lookups, key = { "lookup/${it.id}" }) { lookup ->
            val deviceId = JSONObject(lookup.payload).getString("device_id")
            Panel {
                SectionTitle(lookup.label)
                devices.firstOrNull { it.id == deviceId }?.let { Hint(it.name) }
                val failure = lookup.failure
                if (failure == null) {
                    Text("已保存在本机，等待提交")
                } else {
                    Text("查找未提交", color = MaterialTheme.colorScheme.error)
                    Hint(failure)
                }
                TextButton(enabled = !working, onClick = {
                    perform { sync.removeBridgeLookup(session, lookup.id) }
                }) { Text(if (failure == null) "取消待发" else "清除失败记录") }
            }
        }
        if (session != null) items(tasks.sortedBy { it.id != requestedTaskId }, key = BridgeTask::id) { task ->
            BridgeTaskCard(
                task, devices.firstOrNull { it.id == task.deviceId }, working,
                preview?.takeIf { it.taskId == task.id },
                refresh = { perform { sync.cacheBridgeTask(session, api.task(session, task.id)) } },
                approve = { candidate, frame ->
                    perform { sync.cacheBridgeTask(session, api.approve(session, task, candidate, frame)) }
                },
                cancel = { perform { sync.cacheBridgeTask(session, api.cancel(session, task)) } },
                shareSource = {
                    shareTaskId = task.id
                    openSource.launch(arrayOf("*/*"))
                },
                retryLookup = {
                    perform {
                        try {
                            sync.cacheBridgeTask(session, api.retryLookup(session, task))
                            message = "已请求 Windows 重新查找。找到工程后仍需选择候选与帧号并批准。"
                        } catch (error: ApiException) {
                            if (error.status != 409) throw error
                            sync.cacheBridgeTask(session, api.task(session, task.id))
                            message = error.detail.ifBlank { "已刷新当前任务状态。" }
                        }
                    }
                },
                download = {
                    perform {
                        val bytes = api.artifact(session, task.id)
                        preview = decodeBridgePreview(task, bytes)
                    }
                },
                save = { savePng.launch(task.filename.dropLast(".blend".length) + "-${task.frame}.png") },
            )
        }
    }

    if (confirmSwitch && session != null) AlertDialog(
        onDismissRequest = { confirmSwitch = false },
        title = { Text("切换协作身份") },
        text = { Text("当前身份为「${session.displayName}」。接续后将显示另一端的协作目标、设备和任务。本机私有记录仍保存在此设备。") },
        confirmButton = {
            TextButton(onClick = { confirmSwitch = false; connectAccount() }) { Text("确认切换") }
        },
        dismissButton = { TextButton(onClick = { confirmSwitch = false }) { Text("返回") } },
    )
    confirmRevoke?.let { item ->
        if (session != null) AlertDialog(
            onDismissRequest = { confirmRevoke = null },
            title = { Text("撤销 Windows 配对") },
            text = { Text("「${item.name}」撤销后需重新配对才能承接任务。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRevoke = null
                    perform { api.revoke(session, item.id); refresh(session) }
                }) { Text("撤销配对") }
            },
            dismissButton = { TextButton(onClick = { confirmRevoke = null }) { Text("返回") } },
        )
    }
}

@Composable
private fun BridgeCode(pairing: BridgePairing, instruction: String, copyLabel: String) {
    val context = LocalContext.current
    Hint(instruction)
    SelectionContainer { Text(pairing.code, style = MaterialTheme.typography.titleLarge) }
    Hint("有效至 ${bridgeTime(pairing.expiresAt)}")
    TextButton(onClick = {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(copyLabel, pairing.code))
    }) { Text(copyLabel) }
}

@Composable
private fun BridgeChoice(
    selected: Boolean,
    enabled: Boolean,
    choose: () -> Unit,
    content: @Composable () -> Unit,
) {
    Row(Modifier.fillMaxWidth().selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = choose)
        .padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(Modifier.weight(1f)) { content() }
    }
}

@Composable
private fun BridgeTaskCard(
    task: BridgeTask,
    device: BridgeDevice?,
    working: Boolean,
    preview: BridgePreview?,
    refresh: () -> Unit,
    approve: (String, Int) -> Unit,
    cancel: () -> Unit,
    shareSource: () -> Unit,
    retryLookup: () -> Unit,
    download: () -> Unit,
    save: () -> Unit,
) {
    var candidate by rememberSaveable(task.id, task.revision) { mutableStateOf<String?>(null) }
    var frameText by rememberSaveable(task.id, task.revision) { mutableStateOf("") }
    val frame = taskBridgeFrame(frameText)
    Panel {
        SectionTitle(task.filename)
        Text(task.status.label, style = MaterialTheme.typography.titleSmall)
        Hint(listOfNotNull(device?.name, task.size?.let { "$it 字节" }, "更新于 ${bridgeTime(task.updatedAt)}").joinToString(" · "))
        task.error?.takeIf { it.isNotBlank() }?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (task.canRetryLookup) {
            Hint("把原件复制到该 Windows 设备已授权的目录，再重新查找。")
            OutlinedButton(enabled = !working, onClick = shareSource) { Text("选取原件并系统分享") }
            Button(enabled = !working && device?.canLookup == true, onClick = retryLookup) { Text("已复制，重新查找") }
        }
        if (task.status == BridgeStatus.UNKNOWN) Hint("等待 Windows 结果核对，可刷新查看后续回执。")
        if (task.status == BridgeStatus.APPROVAL_REQUIRED) {
            for (option in task.candidates) {
                BridgeChoice(candidate == option.id, !working, { candidate = option.id }) {
                    Text(option.path)
                    Hint("${option.size} 字节")
                    Hint("SHA-256 ${option.sha256}")
                }
            }
            OutlinedTextField(frameText, { frameText = it }, Modifier.fillMaxWidth(),
                label = { Text("渲染帧号") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                isError = frameText.isNotBlank() && frame == null,
                supportingText = { Text("0–1048574 的整数") })
            val selected = candidate
            if (device?.online != true) Hint("Windows 代理离线。请启动代理后再批准渲染。")
            else if (!device.canRenderPreview) Hint("等待 Windows 涟桥代理报告可用的 Blender 后，可批准渲染。")
            Button(enabled = !working && device?.online == true && device.canRenderPreview && selected != null && frame != null, onClick = {
                if (selected != null && frame != null) approve(selected, frame)
            }) { Text("批准在 Windows 渲染") }
        }
        task.selected?.let { Text(listOfNotNull(it.path, task.frame?.let { value -> "第 $value 帧" }).joinToString(" · ")) }
        task.receipt?.let { receipt ->
            Hint("Windows 回执 · 第 ${receipt.frame} 帧 · 退出码 ${receipt.exitCode}")
            Hint("${receipt.outputPath} · ${receipt.width} × ${receipt.height} · ${receipt.outputSize} 字节")
            SelectionContainer { Hint("PNG SHA-256 ${receipt.outputSha256}") }
            SelectionContainer { Hint("工程 SHA-256 ${receipt.source.sha256}") }
        }
        if (task.status.canDownload) {
            if (preview == null) Button(enabled = !working, onClick = download) { Text("下载并查看 PNG") }
            else {
                Image(preview.bitmap.asImageBitmap(), "Blender 第 ${task.frame} 帧预览", Modifier.fillMaxWidth())
                SelectionContainer { Hint("已核对下载文件的 SHA-256 ${preview.sha256}") }
                OutlinedButton(enabled = !working, onClick = save) { Text("保存 PNG") }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(enabled = !working, onClick = refresh) { Text("刷新任务") }
            if (task.status.canCancel) TextButton(enabled = !working, onClick = cancel) { Text("取消任务") }
        }
    }
}

private fun bridgeTime(value: String): String = formatTime(OffsetDateTime.parse(value))

private suspend fun decodeBridgePreview(task: BridgeTask, png: ByteArray): BridgePreview = withContext(Dispatchers.IO) {
    val sha256 = MessageDigest.getInstance("SHA-256").digest(png).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    if (sha256 != task.receipt?.outputSha256) throw IOException("下载的 PNG 与 Windows 回执的 SHA-256 不一致。")
    val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size) ?: throw IOException("无法打开下载的 PNG。")
    BridgePreview(task.id, png, bitmap, sha256)
}
