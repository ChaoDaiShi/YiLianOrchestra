package com.yilian.orchestra

import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.time.OffsetDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private enum class AccountAction(val route: String, val title: String) {
    Login("login", "登录"),
    Register("register", "注册"),
    Recover("recover", "找回账号"),
}

private data class AccountDevice(val id: String, val name: String, val active: Boolean, val current: Boolean, val expires: String)

@Composable
internal fun AccountPane(session: Session?, model: OrchestraViewModel, openPersonalModel: () -> Unit) {
    var microRippleOpen by rememberSaveable { mutableStateOf(false) }
    if (microRippleOpen) {
        MicroRipplePane(session) { microRippleOpen = false }
        return
    }
    val context = LocalContext.current
    val sync = remember(context) { OrchestraSync.get(context) }
    val api = sync.remote
    val scope = rememberCoroutineScope()
    var action by remember { mutableStateOf(AccountAction.Login) }
    var handle by remember { mutableStateOf("") }
    var displayName by remember(session?.userId) { mutableStateOf(session?.displayName.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var recoveryInput by remember { mutableStateOf("") }
    var recoveryOutput by remember { mutableStateOf<String?>(null) }
    var allowTrial by remember { mutableStateOf(false) }
    var retainTrial by remember(session?.userId) { mutableStateOf(true) }
    var working by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var submitted by remember(action) { mutableStateOf(false) }
    val issue = validateAccountInput(action.route, handle, password, displayName, recoveryInput).takeIf { submitted }
    var serviceBuild by remember { mutableStateOf<JSONObject?>(null) }
    var devices by remember(session?.sessionId) { mutableStateOf<List<AccountDevice>>(emptyList()) }
    var accountName by remember(session?.sessionId) { mutableStateOf("") }
    var pendingExport by remember { mutableStateOf<String?>(null) }
    var confirmRemoval by remember { mutableStateOf(false) }

    fun perform(operation: suspend () -> Unit) {
        if (working) return
        working = true
        message = ""
        scope.launch {
            try {
                operation()
            } catch (error: CancellationException) {
                throw error
            } catch (error: ApiException) {
                message = error.detail.ifBlank { "账号服务暂不可用（${error.status}）。" }
            } catch (error: IOException) {
                message = error.message ?: "无法连接账号服务。"
            } finally {
                working = false
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val export = pendingExport
        pendingExport = null
        if (uri != null && export != null) perform {
            withContext(Dispatchers.IO) {
                val stream = context.contentResolver.openOutputStream(uri) ?: throw IOException("无法保存导出文件。")
                stream.bufferedWriter(Charsets.UTF_8).use { it.write(export) }
            }
            message = "已保存账号导出。"
        }
    }

    suspend fun loadDevices(active: Session) {
        val result = JSONObject(api.fabricGet(active, "/accounts/sessions"))
        accountName = result.getString("handle")
        val entries = result.getJSONArray("sessions")
        devices = List(entries.length()) { index ->
            val row = entries.getJSONObject(index)
            AccountDevice(row.getString("id"), row.getString("name"), row.getBoolean("active"),
                row.getString("id") == result.optString("current_session_id"), row.getString("expires_at"))
        }
    }

    LaunchedEffect(Unit) {
        try {
            allowTrial = sync.allowTrial()
        } catch (error: IOException) {
            message = error.message ?: "无法获取账号服务状态。"
        }
    }
    LaunchedEffect(session?.sessionId) {
        if (session?.isAccount == true) {
            try {
                loadDevices(session)
            } catch (error: IOException) {
                message = error.message ?: "无法加载设备会话。"
            }
        }
    }

    LazyColumn(Modifier.imePadding(), contentPadding = contentPadding, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Panel {
                SectionTitle(if (session?.isAccount == true) session.displayName else "协作账号")
                if (session?.isAccount == true) {
                    if (accountName.isNotBlank()) Hint(accountName)
                    Button(onClick = openPersonalModel, enabled = !working) { Text("个人模型") }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(enabled = !working && pendingExport == null, onClick = {
                            perform {
                                pendingExport = api.fabricGet(session, "/accounts/export")
                                filePicker.launch("orchestra-account.json")
                            }
                        }) { Text("导出数据") }
                        TextButton(enabled = !working, onClick = {
                            perform {
                                api.revokeAccountSession(session, requireNotNull(session.sessionId))
                                model.expireSession()
                            }
                        }) { Text("退出登录") }
                    }
                    TextButton(enabled = !working, onClick = { confirmRemoval = true }) { Text("删除账号") }
                } else {
                    session?.let { Hint("当前临时身份 · ${it.displayName}。注册可保留此身份的共享目标和涟桥设备。") }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (option in AccountAction.entries) {
                            FilterChip(selected = action == option, onClick = {
                                action = option
                                password = ""
                                recoveryInput = ""
                            }, enabled = !working, label = { Text(option.title) })
                        }
                    }
                    OutlinedTextField(handle, { handle = it }, Modifier.fillMaxWidth(),
                        label = { Text("登录账号名") }, singleLine = true, enabled = !working,
                        isError = issue?.field == "handle", supportingText = {
                            Text(if (issue?.field == "handle") issue.message else "字母或数字开头，可用下划线、点和连字符。")
                        })
                    if (action == AccountAction.Register) {
                        OutlinedTextField(displayName, { displayName = it }, Modifier.fillMaxWidth(),
                            label = { Text("协作显示名称") }, singleLine = true, enabled = !working,
                            isError = issue?.field == "display_name", supportingText = {
                                Text(if (issue?.field == "display_name") issue.message else "可填写中文。")
                            })
                        if (session != null) Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = retainTrial, onCheckedChange = { retainTrial = it }, enabled = !working)
                            Text("保留当前临时身份的协作数据")
                        }
                    }
                    if (action == AccountAction.Recover) {
                        OutlinedTextField(recoveryInput, { recoveryInput = it }, Modifier.fillMaxWidth(),
                            label = { Text("恢复码") }, singleLine = true, enabled = !working,
                            isError = issue?.field == "recovery_code",
                            supportingText = { if (issue?.field == "recovery_code") Text(issue.message) },
                            visualTransformation = PasswordVisualTransformation())
                    }
                    OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(if (action == AccountAction.Recover) "新密码" else "密码") },
                        isError = issue?.field == "password",
                        supportingText = { if (issue?.field == "password") Text(issue.message) else if (action != AccountAction.Login) Text("至少 12 位。") },
                        enabled = !working, visualTransformation = PasswordVisualTransformation())
                    Button(enabled = !working, onClick = {
                        submitted = true
                        validateAccountInput(action.route, handle, password, displayName, recoveryInput)?.let {
                            message = it.message
                            return@Button
                        }
                        perform {
                            val trial = session?.takeIf { action == AccountAction.Register && retainTrial }
                            val body = json("handle" to handle.trim(), "password" to password,
                                "device_name" to "Android · ${Build.MODEL}".take(96))
                            if (action == AccountAction.Register) {
                                body.put("display_name", displayName.trim()).put("adopt_trial", trial != null)
                            }
                            if (action == AccountAction.Recover) body.put("recovery_code", recoveryInput.trim())
                            val result = api.accountLogin(action.route, body, trial)
                            password = ""
                            recoveryInput = ""
                            recoveryOutput = result.recoveryCode
                            model.adoptSession(result.session)
                        }
                    }) { Text(action.title) }
                    if (allowTrial && session == null) {
                        if (action != AccountAction.Register) {
                            OutlinedTextField(displayName, { displayName = it }, Modifier.fillMaxWidth(),
                                label = { Text("临时身份显示名称") }, singleLine = true, enabled = !working)
                        }
                        TextButton(enabled = !working && displayName.isNotBlank(), onClick = {
                            perform { model.adoptSession(sync.startSession(displayName.trim())) }
                        }) { Text("使用临时身份") }
                    }
                }
                if (message.isNotBlank()) Hint(message)
            }
        }
        item { OutlinedButton(onClick = { microRippleOpen = true }, enabled = !working) { Text("微涟行为辅助") } }
        if (session?.isAccount == true) {
            item { SectionTitle("登录设备") }
            items(devices, key = AccountDevice::id) { device ->
                Panel {
                    Text(device.name)
                    if (device.active) {
                        Hint("有效至 ${formatTime(OffsetDateTime.parse(device.expires))}" +
                            if (device.current) " · 本机" else "")
                        if (!device.current) OutlinedButton(enabled = !working, onClick = {
                            perform {
                                api.revokeAccountSession(session, device.id)
                                loadDevices(session)
                            }
                        }) { Text("撤销会话") }
                    } else Hint("已失效")
                }
            }
        }
        item {
            Panel {
                SectionTitle("版本信息")
                Text("Android ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）· ${BuildConfig.BUILD_ENVIRONMENT}")
                Hint("客户端 API 协议 ${BuildConfig.API_PROTOCOL}")
                SelectionContainer { Text(BuildConfig.BUILD_SHA.takeUnless { it == "unmarked" } ?: "构建提交未标记") }
                if (BuildConfig.API_URL.isBlank()) {
                    Hint("云端服务未连接。请使用已配置服务地址的安装包。")
                } else {
                    OutlinedButton(enabled = !working, onClick = {
                        perform {
                            serviceBuild = null
                            serviceBuild = api.publicGet("/build-info")
                        }
                    }) { Text("核对云端版本") }
                    serviceBuild?.let {
                        Text("服务端 ${it.getString("version")} · ${it.getString("environment")}")
                        val serverSha = it.optString("commit_sha", "")
                        SelectionContainer { Text(serverSha.takeUnless { sha -> sha.isBlank() || sha == "null" } ?: "服务构建提交未标记") }
                        val protocol = it.optJSONObject("protocol")
                        when {
                            protocol == null -> Hint("服务端未提供协议范围。")
                            BuildConfig.API_PROTOCOL !in protocol.optInt("min")..protocol.optInt("max") ->
                                Hint("客户端协议与当前服务不兼容，请更新客户端或服务。")
                            !it.optString("version").equals(BuildConfig.VERSION_NAME) ||
                                (serverSha.length == 40 && BuildConfig.BUILD_SHA.length == 40 && serverSha != BuildConfig.BUILD_SHA) ->
                                Hint("当前客户端与服务端构建不同，API 协议兼容。")
                        }
                    }
                }
            }
        }
    }

    recoveryOutput?.let { code ->
        AlertDialog(onDismissRequest = {}, title = { Text("保存恢复码") },
            text = { SelectionContainer { Text("此恢复码只显示一次。\n\n$code") } },
            confirmButton = { TextButton(onClick = { recoveryOutput = null }) { Text("已保存") } })
    }
    if (confirmRemoval && session?.isAccount == true) {
        AlertDialog(onDismissRequest = { confirmRemoval = false; password = "" },
            title = { Text("删除账号及共享数据") },
            text = { OutlinedTextField(password, { password = it }, singleLine = true,
                label = { Text("输入账号密码") }, visualTransformation = PasswordVisualTransformation()) },
            confirmButton = {
                TextButton(enabled = !working && password.isNotEmpty(), onClick = {
                    perform {
                        api.removeAccount(session, password)
                        password = ""
                        confirmRemoval = false
                        model.expireSession()
                    }
                }) { Text("确认删除") }
            },
            dismissButton = { TextButton(onClick = { confirmRemoval = false; password = "" }) { Text("取消") } })
    }
}
