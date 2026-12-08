package com.yilian.orchestra

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

@Composable
internal fun AssistantPlansPane(session: Session?, openAccount: () -> Unit, openBridge: (String) -> Unit, openFabric: () -> Unit) {
    val context = LocalContext.current
    val api = remember(context) { OrchestraSync.get(context).remote }
    val scope = rememberCoroutineScope()
    var intent by remember(session?.userId) { mutableStateOf("") }
    var consent by remember(session?.userId) { mutableStateOf(false) }
    var tools by remember(session?.userId) { mutableStateOf(emptyList<JSONObject>()) }
    var plans by remember(session?.userId) { mutableStateOf(emptyList<JSONObject>()) }
    var selected by remember(session?.userId) { mutableStateOf<String?>(null) }
    var draft by remember(session?.userId) { mutableStateOf(emptyList<String>()) }
    var generation by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val path = "/assistant/plans"
    fun run(action: suspend (Session) -> Unit) {
        if (session == null || busy) return
        busy = true
        error = ""
        scope.launch {
            try { action(session) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: "操作暂未完成" }
            finally { busy = false }
        }
    }
    fun refresh() = run { actor ->
        tools = JSONArray(api.fabricGet(actor, "/assistant/tools")).planObjects().filter { it.getString("id") != "bridge.render" }
        plans = JSONArray(api.fabricGet(actor, path)).planObjects()
    }
    fun save(value: JSONObject) {
        selected = value.getString("id")
        plans = listOf(value) + plans.filter { it.getString("id") != selected }
        generation++
    }
    fun draftSteps() = JSONArray(draft.map { json("tool" to it, "arguments" to JSONObject()) })
    fun toolLabel(id: String) = tools.find { it.getString("id") == id }?.getString("label") ?: id
    fun revise(mode: String) {
        val id = selected ?: return
        run { actor ->
            val latest = JSONObject(api.fabricGet(actor, "$path/$id"))
            save(JSONObject(api.fabricPost(actor, "$path/$id/revise", json("expected_revision" to latest.getInt("revision"),
                "steps" to draftSteps(), "mode" to mode), UUID.randomUUID().toString())))
            draft = emptyList()
        }
    }
    LaunchedEffect(session?.userId) { refresh() }
    LazyColumn(contentPadding = contentPadding, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (session == null) {
            item { Panel { Button(onClick = openAccount) { Text("登录以保存和执行计划") } } }
        } else {
            item {
                Panel {
                    OutlinedTextField(intent, { intent = it.take(1000) }, label = { Text("本次目标") }, modifier = Modifier.fillMaxWidth())
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = consent, onCheckedChange = { consent = it })
                        Text("允许把本次描述发给 DeepSeek")
                    }
                    Button(enabled = !busy && consent && intent.trim().length >= 2, onClick = {
                        run { actor ->
                            save(JSONObject(api.fabricPost(actor, path, json("intent" to intent, "model_consent" to true), UUID.randomUUID().toString())))
                            consent = false
                        }
                    }) { Text("生成待审计划") }
                    tools.forEach { tool ->
                        val id = tool.getString("id")
                        if (tool.getString("availability") == "unavailable") Hint("${tool.getString("label")} · ${tool.optString("reason")}")
                        else OutlinedButton(enabled = draft.size < 6, onClick = { draft = draft + id }) { Text("添加${tool.getString("label")}") }
                    }
                    if (draft.isNotEmpty()) {
                        Hint(draft.joinToString(" → ", transform = ::toolLabel))
                        OutlinedButton(enabled = !busy, onClick = { draft = draft.dropLast(1) }) { Text("移除末步") }
                        Button(enabled = !busy && intent.trim().length >= 2, onClick = {
                            run { actor ->
                                save(JSONObject(api.fabricPost(actor, path, json("intent" to intent, "steps" to draftSteps()), UUID.randomUUID().toString())))
                                draft = emptyList()
                            }
                        }) { Text("保存待审计划") }
                    }
                    if (error.isNotEmpty()) Hint(error)
                }
            }
            item { OutlinedButton(enabled = !busy, onClick = ::refresh) { Text("刷新计划列表") } }
            items(plans, key = { it.getString("id") }) { row ->
                OutlinedButton(onClick = { selected = row.getString("id") }) { Text(row.getString("intent")) }
            }
            val id = selected
            if (id != null) item {
                key(id, generation) { AssistantPlanCard(session, id, openBridge, openFabric) }
                if (draft.isNotEmpty()) {
                    OutlinedButton(enabled = !busy, onClick = { revise("append") }) { Text("追加步骤") }
                    OutlinedButton(enabled = !busy, onClick = { revise("replace_pending") }) { Text("替换尚未派发的步骤") }
                }
            }
        }
    }
}
