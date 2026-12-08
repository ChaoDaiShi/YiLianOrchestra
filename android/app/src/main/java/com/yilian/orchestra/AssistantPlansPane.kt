package com.yilian.orchestra

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private fun JSONArray.rows(): List<JSONObject> = List(length(), ::getJSONObject)

private val planStepLabels = mapOf(
    "WAITING_APPROVAL" to "等待批准", "SUBMITTED" to "已提交给执行器", "VERIFIED" to "结果已核验",
    "INTERNAL_COMPLETED" to "流程已结束", "FAILED" to "执行失败", "CANCELLED" to "已取消", "UNKNOWN" to "结果未知",
)

@Composable
internal fun AssistantPlansPane(session: Session?, openAccount: () -> Unit, openBridge: () -> Unit, openFabric: () -> Unit) {
    val context = LocalContext.current
    val api = remember(context) { OrchestraSync.get(context).remote }
    val scope = rememberCoroutineScope()
    var intent by remember(session?.userId) { mutableStateOf("") }
    var consent by remember(session?.userId) { mutableStateOf(false) }
    var tools by remember(session?.userId) { mutableStateOf(emptyList<JSONObject>()) }
    var devices by remember(session?.userId) { mutableStateOf(emptyList<JSONObject>()) }
    var plans by remember(session?.userId) { mutableStateOf(emptyList<JSONObject>()) }
    var selected by remember(session?.userId) { mutableStateOf<String?>(null) }
    var draft by remember(session?.userId) { mutableStateOf(emptyList<String>()) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val path = "/assistant/plans"

    fun run(action: suspend (Session) -> Unit) {
        if (session == null || busy) return
        scope.launch {
            busy = true
            error = ""
            try { action(session) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: "操作暂未完成" }
            finally { busy = false }
        }
    }

    fun refresh() = run { actor ->
        tools = JSONArray(api.fabricGet(actor, "/assistant/tools")).rows()
        plans = JSONArray(api.fabricGet(actor, path)).rows()
        devices = JSONArray(api.fabricGet(actor, "/taskbridge/devices")).rows().filter {
            it.optBoolean("online") && !it.optBoolean("revoked") && it.optJSONObject("capabilities")
                ?.optJSONArray("actions")?.let { actions -> List(actions.length(), actions::getString).contains("blend.lookup") } == true
        }
    }

    fun save(value: JSONObject) {
        selected = value.getString("id")
        plans = listOf(value) + plans.filter { it.getString("id") != selected }
    }

    fun draftSteps() = JSONArray(draft.map { json("tool" to it, "arguments" to JSONObject()) })
    fun toolLabel(id: String) = tools.find { it.getString("id") == id }?.getString("label") ?: id
    val plan = plans.firstOrNull { it.getString("id") == selected }
    val steps = plan?.getJSONArray("steps")?.rows().orEmpty()
    val next = steps.firstOrNull { it.getString("state") !in setOf("VERIFIED", "INTERNAL_COMPLETED") }
    var arguments by remember(selected, plan?.optInt("revision")) { mutableStateOf(next?.getJSONObject("arguments")?.toString(2) ?: "{}") }

    LaunchedEffect(session?.userId) { refresh() }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (session == null) {
            item { Panel { Button(onClick = openAccount) { Text("登录以保存和执行计划") } } }
        } else {
            item {
                Panel {
                    OutlinedTextField(value = intent, onValueChange = { intent = it.take(1000) },
                        label = { Text("本次目标") }, modifier = Modifier.fillMaxWidth())
                    ToggleRow("允许把本次描述发给 DeepSeek", consent) { consent = it }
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
            item { OutlinedButton(enabled = !busy, onClick = ::refresh) { Text("刷新执行状态") } }
            items(plans, key = { it.getString("id") }) { row ->
                OutlinedButton(onClick = { selected = row.getString("id") }) { Text(row.getString("intent")) }
            }
            if (plan != null) item {
                Panel {
                    steps.forEach { step ->
                        val state = step.getString("state")
                        SectionTitle("${toolLabel(step.getString("tool"))} · ${planStepLabels[state] ?: state}")
                        if (!step.isNull("error")) Hint(step.getString("error"))
                        step.optJSONObject("result")?.let { result ->
                            when {
                                result.has("task_id") -> OutlinedButton(onClick = openBridge) { Text("打开涟桥 · ${result.optString("executor_state")}") }
                                result.has("run_id") -> OutlinedButton(onClick = openFabric) { Text("打开工作流 · ${result.optString("executor_state")}") }
                                else -> Text(result.toString(2))
                            }
                        }
                    }
                    fun command(operation: String, body: JSONObject) = run { actor ->
                        body.put("expected_revision", plan.getInt("revision"))
                        save(JSONObject(api.fabricPost(actor, "$path/${plan.getString("id")}/$operation", body, UUID.randomUUID().toString())))
                    }
                    if (!plan.getBoolean("cancelled")) {
                        if (!plan.optBoolean("paused") && next?.getString("state") in setOf("WAITING_APPROVAL", "FAILED")) {
                            val tool = tools.find { it.getString("id") == next?.getString("tool") }
                            Hint(tool?.getString("verification") ?: "请重新加载工具契约。")
                            val required = tool?.getJSONObject("schema")?.optJSONArray("required")
                            if (required != null) Hint("必填参数 ${List(required.length(), required::getString).joinToString("、")}")
                            if (next?.getString("tool") == "bridge.lookup") devices.forEach { device ->
                                OutlinedButton(onClick = {
                                    val current = runCatching { JSONObject(arguments) }.getOrDefault(JSONObject())
                                    arguments = current.put("device_id", device.getString("id")).toString(2)
                                }) { Text("选择 ${device.getString("name")}") }
                            }
                            OutlinedTextField(value = arguments, onValueChange = { arguments = it },
                                label = { Text("工具参数（JSON）") }, modifier = Modifier.fillMaxWidth())
                            Button(enabled = !busy, onClick = {
                                val inputs = runCatching { JSONObject(arguments) }.getOrNull()
                                if (inputs == null) error = "请输入有效的 JSON 对象。"
                                else command("advance", json("approve" to true, "arguments" to inputs))
                            }) { Text("批准并执行此步") }
                        }
                        if (draft.isNotEmpty()) OutlinedButton(enabled = !busy, onClick = {
                            command("revise", json("steps" to draftSteps(), "mode" to "append"))
                        }) { Text("追加步骤") }
                        OutlinedButton(enabled = !busy, onClick = {
                            command("pause", json("paused" to !plan.optBoolean("paused")))
                        }) { Text(if (plan.optBoolean("paused")) "恢复后续步骤" else "暂停后续步骤") }
                        OutlinedButton(enabled = !busy, onClick = { command("cancel", JSONObject()) }) { Text("停止未派发步骤") }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, toggle: (Boolean) -> Unit) {
    androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = toggle)
        Text(label)
    }
}
