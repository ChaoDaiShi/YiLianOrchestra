package com.yilian.orchestra

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal fun JSONArray?.planObjects(): List<JSONObject> = if (this == null) emptyList() else List(length(), ::getJSONObject)

private val taskStates = mapOf(
    "WAITING_APPROVAL" to "等待批准", "WAITING_PARAMETERS" to "等待参数", "WAITING_DEPENDENCIES" to "等待前置步骤",
    "SUBMITTED" to "已提交给执行器", "VERIFIED" to "结果已核验", "INTERNAL_COMPLETED" to "本次计算已完成",
    "FAILED" to "执行失败", "CANCELLED" to "已取消", "UNKNOWN" to "结果未知", "BLOCKED" to "待处理",
)
private val executorStates = mapOf("CREATED" to "等待电脑接收", "LOCATING" to "查找工程中", "APPROVAL_REQUIRED" to "待选择工程",
    "AUTHORIZED" to "已批准渲染", "DISPATCHED" to "已派发", "ACKNOWLEDGED" to "设备已接收", "VERIFIED" to "PNG 已核验")
private val editableTypes = setOf("string", "integer", "number", "boolean")

private fun JSONObject.formType(): String = optString("type").ifBlank {
    optJSONArray("anyOf").planObjects().firstOrNull { it.optString("type") != "null" }?.optString("type").orEmpty()
}

private fun JSONObject?.strings(): List<String> {
    val values = this?.optJSONArray("enum") ?: this?.optJSONArray("anyOf").planObjects().firstNotNullOfOrNull { it.optJSONArray("enum") }
    return if (values == null) emptyList() else List(values.length(), values::getString)
}

private data class QuoteInput(val name: String = "", val price: String = "", val minutes: String = "")

private fun minorUnits(value: String) =
    runCatching { value.toBigDecimal().movePointRight(2).longValueExact() }.getOrNull()?.takeIf { it >= 0 }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AssistantPlanCard(session: Session, planId: String, openBridge: (String) -> Unit,
    openFabric: () -> Unit, eager: Boolean = true) {
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    val api = remember(context) { OrchestraSync.get(context).remote }
    val bridge = remember(api) { TaskBridgeApi(api) }
    val scope = rememberCoroutineScope()
    val path = "/assistant/plans/$planId"
    var plan by remember(session.userId, planId) { mutableStateOf<JSONObject?>(null) }
    var devices by remember(session.userId, planId) { mutableStateOf<List<BridgeDevice>>(emptyList()) }
    var selected by remember(planId) { mutableStateOf<Int?>(null) }
    var expandedKnowledge by remember(planId) { mutableStateOf<Set<Int>>(emptySet()) }
    var error by remember(planId) { mutableStateOf("") }
    var busy by remember(planId) { mutableStateOf(false) }
    var preview by remember(session.userId, planId) { mutableStateOf<Pair<String, Bitmap>?>(null) }

    fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = ""
        scope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: "服务暂不可用。" }
            finally { busy = false }
        }
    }

    fun receive(value: JSONObject) {
        plan = value
        val steps = value.getJSONArray("steps").planObjects()
        if (selected?.let { steps.getOrNull(it)?.has("form") } == false) selected = null
    }

    fun refresh() = run {
        val value = JSONObject(api.fabricGet(session, path))
        receive(value)
        if (value.getJSONArray("steps").planObjects().any { it.getString("tool") == "bridge.lookup" && it.has("form") }) {
            devices = bridge.devices(session).filter { it.online && it.canLookup }
        }
    }

    LaunchedEffect(session.userId, planId) { if (eager) refresh() }
    val current = plan
    val steps = current?.optJSONArray("steps").planObjects()
    val ready = steps.indexOfFirst { it.has("form") }.takeIf { it >= 0 }
    val canApprove = current != null && !current.optBoolean("paused") && !current.optBoolean("cancelled")
    val awaiting = steps.any { it.optString("state") == "SUBMITTED" }
    LaunchedEffect(planId, awaiting, eager) {
        while (awaiting && eager) { delay(5000); refresh() }
    }

    Panel {
        if (error.isNotBlank()) Hint(error)
        if (canApprove && ready != null) {
            Button(enabled = !busy, onClick = { selected = ready }) { Text("核对并批准") }
        }
        OutlinedButton(onClick = ::refresh, enabled = !busy) { Text(if (current == null) "查看任务状态" else "刷新执行状态") }
        if (current != null) {
            val paused = current.optBoolean("paused")
            val cancelled = current.optBoolean("cancelled")
            SectionTitle(current.getString("intent"))
            if (cancelled) Hint("已停止未派发步骤。") else if (paused) Hint("后续批准已暂停。")
            steps.forEachIndexed { index, item ->
                Spacer(Modifier.height(8.dp))
                val state = item.getString("state")
                val title = item.optString("label", item.getString("tool"))
                Text("$title · ${taskStates[state] ?: state}")
                if (!item.isNull("error")) Hint(item.getString("error"))
                item.optJSONObject("result")?.let { result ->
                    val executor = result.optString("executor_state")
                    if (executor.isNotBlank()) Hint(executorStates[executor] ?: executor)
                    result.optJSONArray("items")?.let { rows ->
                        if (rows.length() == 0) Hint("没有匹配的知识条目。")
                        val articles = rows.planObjects()
                        if (articles.isNotEmpty()) {
                            TextButton(onClick = {
                                expandedKnowledge = if (index in expandedKnowledge) expandedKnowledge - index else expandedKnowledge + index
                            }) { Text(if (index in expandedKnowledge) "收起知识来源" else "查看知识来源（${articles.size}）") }
                        }
                        (if (index in expandedKnowledge) articles else articles.take(2)).forEach { article ->
                            Text(article.getString("title"))
                            if (index !in expandedKnowledge) return@forEach
                            val summary = if (article.has("summary")) article.optString("summary") else article.optString("prompt")
                            if (summary.isNotBlank()) Hint(summary)
                            for (source in article.optJSONArray("sources").planObjects()) {
                                TextButton(onClick = { uri.openUri(source.getString("url")) }) { Text(source.getString("publisher")) }
                            }
                            for (related in article.optJSONArray("articles").planObjects()) {
                                Hint(related.getString("title") + if (related.getString("availability") == "available") " · 可用" else " · 待核验")
                            }
                        }
                    }
                    result.optJSONArray("ranking")?.planObjects()?.forEach { ranked ->
                        val minutes = if (ranked.isNull("minutes")) "" else " · ${ranked.getInt("minutes")} 分钟"
                        Text("${ranked.getString("name")} · ¥${BigDecimal.valueOf(ranked.getLong("price_minor"), 2)} · ${if (ranked.getBoolean("within_budget")) "满足预算" else "超过预算"}$minutes")
                    }
                    if (result.has("distance_meters")) Hint("${result.optString("provider")} · ${result.getLong("distance_meters")} 米 · ${result.optInt("minutes")} 分钟")
                    val task = result.optString("task_id")
                    if (task.isNotBlank()) {
                        result.optJSONObject("receipt")?.optJSONObject("output")?.let { proof ->
                            Button(enabled = !busy, onClick = { run {
                                val bytes = bridge.artifact(session,task)
                                val digest = withContext(Dispatchers.Default) { MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) } }
                                require(bytes.size.toLong() == proof.getLong("size_bytes") && digest == proof.getString("sha256")) { "下载内容与执行回执不一致。" }
                                val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)) { "无法显示 PNG 预览。" }
                                preview = task to bitmap
                            } }) { Text("读取并核验 PNG") }
                            preview?.takeIf { it.first == task }?.second?.let { Image(it.asImageBitmap(), "已核验的 PNG 预览", Modifier.fillMaxWidth()) }
                        }
                        TextButton(onClick = { openBridge(task) }) { Text("查看关联的电脑任务") }
                    }
                    if (result.has("run_id")) TextButton(onClick = openFabric) { Text("查看共享工作流") }
                }
                if (item.getString("tool") == "choices.compare" && state == "INTERNAL_COMPLETED" &&
                    !paused && !cancelled && steps.size < 6) OutlinedButton(enabled = !busy, onClick = { run {
                    val copied = json("tool" to "choices.compare", "arguments" to item.getJSONObject("arguments"),
                        "depends_on" to JSONArray(listOf(index)))
                    val body = json("expected_revision" to current.getInt("revision"), "mode" to "append",
                        "steps" to JSONArray(listOf(copied)))
                    receive(JSONObject(api.fabricPost(session, "$path/revise", body, UUID.randomUUID().toString())))
                    selected = steps.size
                } }) { Text("调整预算或报价") }
                if (canApprove && index != ready && item.has("form")) {
                    OutlinedButton(enabled = !busy, onClick = { selected = index }) { Text("核对第 " + (index + 1) + " 步") }
                }
            }
            if (!cancelled) {
                TextButton(enabled = !busy, onClick = { run {
                    receive(JSONObject(api.fabricPost(session, "$path/pause", json("expected_revision" to current.getInt("revision"), "paused" to !paused), UUID.randomUUID().toString())))
                } }) { Text(if (paused) "恢复后续步骤" else "暂停后续步骤") }
                TextButton(enabled = !busy, onClick = { run {
                    receive(JSONObject(api.fabricPost(session, "$path/cancel", json("expected_revision" to current.getInt("revision")), UUID.randomUUID().toString())))
                } }) { Text("停止未派发步骤") }
            }
        }
    }
    val selectedIndex = selected
    val step = selectedIndex?.let(steps::getOrNull)
    val form = step?.optJSONObject("form")
    if (canApprove && current != null && selectedIndex != null && step != null && form != null) {
        ModalBottomSheet(
            onDismissRequest = { if (!busy) selected = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionTitle(form.optString("title", "核对执行参数"))
                if (error.isNotBlank()) Hint(error)
                key(planId, selectedIndex, current.getInt("revision")) {
                    TaskApprovalForm(step, form, devices, busy, openFabric) { arguments ->
                        run {
                            val body = json("expected_revision" to current.getInt("revision"), "step_index" to selectedIndex,
                                "approve" to true, "arguments" to arguments)
                            val prefs = context.getSharedPreferences("assistant-plan-approvals", android.content.Context.MODE_PRIVATE)
                            val key = "${session.userId}:$planId"
                            val digest = MessageDigest.getInstance("SHA-256").digest(body.toString().toByteArray()).joinToString("") { "%02x".format(it) }
                            val stored = prefs.getString(key, "").orEmpty()
                            val requestId = stored.substringAfter(':').takeIf { stored.substringBefore(':') == digest } ?: UUID.randomUUID().toString()
                            prefs.edit().putString(key, "$digest:$requestId").apply()
                            body.put("request_id", requestId)
                            receive(JSONObject(api.fabricPost(session, "$path/advance", body, requestId)))
                            prefs.edit().remove(key).apply()
                            selected = null
                        }
                    }
                }
                TextButton(enabled = !busy, onClick = { selected = null }) { Text("暂不批准") }
            }
        }
    }
}

@Composable
private fun TaskApprovalForm(step: JSONObject, form: JSONObject, devices: List<BridgeDevice>, busy: Boolean,
    openFabric: () -> Unit, approve: (JSONObject) -> Unit) {
    val values = remember { mutableStateMapOf<String, String>() }
    val original = step.getJSONObject("arguments")
    val fields = form.getJSONArray("fields").planObjects()
    val options = form.getJSONObject("choices")
    var quotes by remember { mutableStateOf(original.optJSONArray("offers").planObjects().map {
        QuoteInput(it.getString("name"),BigDecimal.valueOf(it.getLong("price_minor"),2).toPlainString(),
            if (it.isNull("minutes")) "" else it.getInt("minutes").toString())
    }.ifEmpty { listOf(QuoteInput(), QuoteInput()) }) }
    var issue by remember { mutableStateOf("") }
    val complex = fields.any { it.getString("name") != "offers" && it.getJSONObject("schema").formType() !in editableTypes }
    Hint(form.getString("verification"))
    for (field in fields) {
        val name = field.getString("name")
        val label = field.getString("label")
        val schema = field.getJSONObject("schema")
        val type = schema.formType()
        val value = values[name] ?: argumentText(original,name)
        val pairs = when {
            name == "device_id" -> devices.map { it.id to it.name }
            options.has(name) -> options.optJSONArray(name).planObjects().map { it.getString("value") to
                "${it.getString("label")} · ${it.optLong("size_bytes")} 字节 · ${it.optString("sha256").take(12)}" }
            type == "boolean" -> listOf("true" to "是", "false" to "否")
            else -> schema.strings().map { it to it }
        }
        when {
            name == "offers" -> {
                Text(label)
                quotes.forEachIndexed { index, quote ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(quote.name, { name -> quotes = quotes.toMutableList().apply { this[index] = quote.copy(name = name) } },
                            modifier = Modifier.weight(1f), label = { Text("候选名称") }, singleLine = true)
                        OutlinedTextField(quote.price, { price -> quotes = quotes.toMutableList().apply { this[index] = quote.copy(price = price) } },
                            modifier = Modifier.weight(1f), label = { Text("到手价（元）") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                    }
                    OutlinedTextField(quote.minutes, { minutes -> quotes = quotes.toMutableList().apply { this[index] = quote.copy(minutes = minutes) } },
                        modifier = Modifier.fillMaxWidth(), label = { Text("耗时（分钟，选填）") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    if (quotes.size > 2) TextButton(onClick = { quotes = quotes.filterIndexed { i,_ -> i != index } }) { Text("移除候选") }
                }
                if (quotes.size < 12) TextButton(onClick = { quotes = quotes + QuoteInput() }) { Text("添加候选") }
            }
            name in setOf("device_id", "candidate_id") || pairs.isNotEmpty() -> {
                Text(label)
                Column {
                    pairs.forEach { (id, title) -> FilterChip(selected = value == id, onClick = { values[name] = id }, label = { Text(title) }) }
                }
                if (pairs.isEmpty()) Hint(if (name == "device_id") "请启动支持工程查找的 Windows 代理，再刷新状态。" else "当前没有可批准的工程候选。")
            }
            type in editableTypes -> OutlinedTextField(value, { values[name] = it }, Modifier.fillMaxWidth(), label = { Text(label) },
                keyboardOptions = KeyboardOptions(keyboardType = when {
                    name == "budget_minor" || type == "number" -> KeyboardType.Decimal
                    type == "integer" -> KeyboardType.Number
                    else -> KeyboardType.Text
                }), singleLine = true)
        }
    }
    if (issue.isNotBlank()) Hint(issue)
    if (complex) {
        Hint("此工具的复杂参数需要在对应工作台核对。")
        if (step.getString("tool") == "fabric.start") OutlinedButton(onClick = openFabric) { Text("打开共享工作流") }
    }
    val hasRequiredDevice = step.getString("tool") != "bridge.lookup" || devices.isNotEmpty()
    val hasRequiredCandidate = step.getString("tool") != "bridge.render" || (options.optJSONArray("candidate_id")?.length() ?: 0) > 0
    Button(enabled = !busy && !complex && hasRequiredDevice && hasRequiredCandidate, onClick = {
        val arguments = JSONObject(form.getJSONObject("defaults").toString())
        for (field in fields) {
            val name = field.getString("name")
            if (name == "offers") {
                if (quotes.any { it.name.isBlank() || minorUnits(it.price) == null ||
                    it.minutes.isNotBlank() && it.minutes.toIntOrNull()?.let { duration -> duration >= 0 } != true }) {
                    issue = "请填写真实的候选名称和到手价。"; return@Button
                }
                arguments.put(name, JSONArray(quotes.map { row ->
                    json("name" to row.name.trim(), "price_minor" to requireNotNull(minorUnits(row.price)))
                        .apply { row.minutes.toIntOrNull()?.let { put("minutes", it) } }
                }))
                continue
            }
            val input = values[name]?.trim() ?: argumentText(original,name)
            if (input.isBlank()) {
                if (field.getBoolean("required")) { issue = "请填写${field.getString("label")}。"; return@Button }
                continue
            }
            val typed = when (field.getJSONObject("schema").formType()) {
                "integer" -> if (name == "budget_minor") minorUnits(input) else input.toLongOrNull()
                "number" -> input.toDoubleOrNull()?.takeIf(Double::isFinite)
                "boolean" -> input.toBooleanStrictOrNull()
                else -> input
            }
            if (typed == null) { issue = "请核对${field.getString("label")}的格式。"; return@Button }
            arguments.put(name, typed)
        }
        issue = ""
        approve(arguments)
    }) { Text("批准并执行此步") }
}

private fun argumentText(arguments: JSONObject, name: String) = when {
    arguments.isNull(name) -> ""
    name == "budget_minor" -> BigDecimal.valueOf(arguments.getLong(name), 2).toPlainString()
    else -> arguments.optString(name)
}
