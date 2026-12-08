package com.yilian.orchestra

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
internal fun ServiceStatusPane() {
    LazyColumn(contentPadding = contentPadding, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { ServiceBuildPanel() }
    }
}

@Composable
internal fun ServiceBuildPanel() {
    val context = LocalContext.current.applicationContext
    val api = remember(context) { OrchestraSync.get(context).remote }
    val scope = rememberCoroutineScope()
    val problem = remember { serviceAddressProblem(BuildConfig.API_URL, isOrchestraEmulator()) }
    var checking by remember { mutableStateOf(false) }
    var service by remember { mutableStateOf<JSONObject?>(null) }
    var failure by remember { mutableStateOf("") }
    Panel {
        SectionTitle("应用与服务")
        Text("Android " + BuildConfig.VERSION_NAME + "（" + BuildConfig.VERSION_CODE + "）")
        Hint("构建环境 " + BuildConfig.BUILD_ENVIRONMENT + " · API 协议 " + BuildConfig.API_PROTOCOL)
        SelectionContainer { Text(BuildConfig.BUILD_SHA.takeUnless { it == "unmarked" } ?: "构建提交未标记") }
        if (BuildConfig.API_URL.isNotBlank()) SelectionContainer { Hint(BuildConfig.API_URL) }
        if (problem != null) {
            Hint(problem.message)
            return@Panel
        }
        OutlinedButton(enabled = !checking, onClick = {
            checking = true
            service = null
            failure = ""
            scope.launch {
                try { service = api.publicGet("/build-info") }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) {
                    failure = when (error) {
                        is ServiceAddressUnavailable, is ServiceConnectionFailed -> error.message.orEmpty()
                        else -> "服务未返回可核对的版本信息。请确认服务已启动，并检查地址后重试。"
                    }
                } finally { checking = false }
            }
        }) { Text(if (checking) "正在检查连接" else "检查服务连接") }
        if (failure.isNotBlank()) Hint(failure)
        service?.let { remote ->
            val version = remote.optString("version")
            val sha = remote.optString("commit_sha")
            val protocol = remote.optJSONObject("protocol")
            Text("服务端 " + version + " · " + remote.optString("environment"))
            SelectionContainer { Text(sha.takeIf { it.length == 40 } ?: "服务构建提交未标记") }
            when {
                protocol == null -> Hint("服务端未提供协议范围。")
                BuildConfig.API_PROTOCOL !in protocol.optInt("min")..protocol.optInt("max") ->
                    Hint("客户端协议与当前服务不兼容，请更新客户端或服务。")
                version != BuildConfig.VERSION_NAME || (sha.length == 40 && BuildConfig.BUILD_SHA.length == 40 && sha != BuildConfig.BUILD_SHA) ->
                    Hint("已连接，客户端与服务端构建不同。请核对所需功能对应的服务版本。")
                else -> Hint("连接正常。")
            }
        }
    }
}
