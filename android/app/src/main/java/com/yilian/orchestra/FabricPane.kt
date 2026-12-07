package com.yilian.orchestra

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.CalendarContract
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
internal fun FabricPane(session: Session?, busyWindow: TimeWindow?) {
    val context = LocalContext.current
    val device = remember(context) { FabricDevice(context) }
    val scope = rememberCoroutineScope()
    var notificationGranted by remember {
        mutableStateOf(device.remindersAllowedBySystem())
    }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notificationGranted = device.remindersAllowedBySystem()
    }
    val profile = session?.let { OrchestraSync.get(context).profile(it) }
    val journal = remember(profile) { profile?.let(device.dao::results) ?: flowOf(emptyList()) }
    val reports by journal.collectAsState(initial = emptyList())
    val agenda by device.dao.agenda().collectAsState(initial = emptyList())
    var messages by remember(profile) { mutableStateOf<List<JSONObject>>(emptyList()) }
    var runs by remember(profile) { mutableStateOf<List<JSONObject>>(emptyList()) }
    var definitions by remember(profile) { mutableStateOf<List<JSONObject>>(emptyList()) }
    var status by remember(profile) { mutableStateOf("") }
    var working by remember(profile) { mutableStateOf(false) }
    var bound by remember(profile) { mutableStateOf(session?.let(device::deviceId) != null) }
    var remindersBound by remember(profile) { mutableStateOf(session?.let(device::remindersGranted) == true) }
    var title by rememberSaveable { mutableStateOf("") }
    var start by rememberSaveable { mutableStateOf("") }
    var end by rememberSaveable { mutableStateOf("") }
    var proposal by remember { mutableStateOf<LocalAgenda?>(null) }

    fun perform(action: suspend () -> Unit) {
        if (working) return
        working = true
        scope.launch {
            try {
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                status = error.message ?: "操作暂未完成"
            } finally {
                working = false
            }
        }
    }

    fun refresh(active: Session) = perform {
        notificationGranted = device.remindersAllowedBySystem()
        if (remindersBound && !notificationGranted) {
            device.bind(active)
            remindersBound = false
        }
        device.flush(active)
        messages = device.inbox(active)
        runs = device.runs(active)
        definitions = device.definitions(active)
        status = if (messages.isEmpty()) "目前没有待评估的工作流节点" else "取回 ${messages.size} 个设备节点"
    }
    LaunchedEffect(profile) {
        if (session != null) refresh(session)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        notificationGranted = device.remindersAllowedBySystem()
        if (!notificationGranted && remindersBound && session != null) refresh(session)
    }
    LazyColumn(contentPadding = contentPadding, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Panel {
                SectionTitle("本机日程")
                Hint("检查本机忙碌时段，确认后把安排保存在设备。")
                OutlinedTextField(title, { title = it; proposal = null }, Modifier.fillMaxWidth(), label = { Text("日程名称") })
                OutlinedTextField(start, { start = it; proposal = null }, Modifier.fillMaxWidth(), label = { Text("开始时间") })
                OutlinedTextField(end, { end = it; proposal = null }, Modifier.fillMaxWidth(), label = { Text("结束时间") })
                Button(enabled = !working && title.isNotBlank() && start.isNotBlank() && end.isNotBlank(), onClick = {
                    perform {
                        val window = TimeWindow(parseLocalTime(start), parseLocalTime(end))
                        require(window.start.isBefore(window.end)) { "结束时间必须晚于开始时间" }
                        if (isLocallyAvailable(window, busyWindow)) {
                            proposal = LocalAgenda(UUID.nameUUIDFromBytes((title.trim() + "|" + apiTime(window.start) + "|" + apiTime(window.end)).toByteArray()).toString(),
                                title.trim(), apiTime(window.start), apiTime(window.end))
                            status = "时段可用，请确认保存"
                        } else status = "该时段与本机忙碌记录冲突"
                    }
                }) { Text("检查时段") }
                proposal?.let { item ->
                    Button(enabled = !working, onClick = {
                        perform { device.dao.saveAgenda(item); proposal = null; status = "日程已保存在本机" }
                    }) { Text("确认保存日程") }
                }
            }
        }
        items(agenda, key = { it.id }) { item ->
            Panel {
                Text(item.title)
                Hint(formatWindow(TimeWindow(OffsetDateTime.parse(item.startAt), OffsetDateTime.parse(item.endAt))))
                OutlinedButton(onClick = {
                    try {
                        context.startActivity(Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
                            .putExtra(CalendarContract.Events.TITLE, item.title)
                            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, OffsetDateTime.parse(item.startAt).toInstant().toEpochMilli())
                            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, OffsetDateTime.parse(item.endAt).toInstant().toEpochMilli()))
                    } catch (_: ActivityNotFoundException) {
                        status = "设备没有可打开的系统日历"
                    }
                }) { Text("在系统日历中打开") }
            }
        }
        item {
            Panel {
                SectionTitle("协作工作流")
                Hint("可以允许设备按本机忙碌时段评估候选。出发提醒需要单独开启。")
                if (BuildConfig.API_URL.isBlank()) {
                    Hint("云端工作流不可用。请使用已配置服务地址的安装包。")
                } else if (session == null) {
                    Hint("请先在账号页登录，再发现和使用云端工作流。")
                } else if (!bound) {
                    Button(enabled = !working, onClick = { perform {
                        device.bind(session)
                        bound = true
                        messages = device.inbox(session)
                        runs = device.runs(session)
                        definitions = device.definitions(session)
                        status = "设备已绑定"
                    } }) { Text("允许本机评估") }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(enabled = !working, onClick = { refresh(session) }) { Text("取回工作流") }
                        OutlinedButton(enabled = !working, onClick = { perform {
                            device.revoke(session); bound = false; remindersBound = false; messages = emptyList()
                            definitions = device.definitions(session)
                            status = "已撤销本机评估权限"
                        } }) { Text("撤销权限") }
                    }
                    if (!notificationGranted) {
                        Hint("出发提醒不可用。请打开系统设置并允许万象序通知。")
                        TextButton(onClick = {
                            if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                        }) { Text("开启系统通知") }
                    } else if (!remindersBound) {
                        OutlinedButton(enabled = !working, onClick = { perform {
                            device.bind(session, enableReminders = true)
                            remindersBound = true
                            definitions = device.definitions(session)
                            status = "此设备已授权接收出发提醒"
                        } }) { Text("授权出发提醒") }
                    } else Hint("此设备已授权接收出发提醒")
                }
                if (status.isNotEmpty()) Hint(status)
            }
        }
        items(definitions, key = { it.getString("id") + ":" + it.getInt("definition_version") }) { definition ->
            val availability = definition.optJSONObject("availability")
            Panel {
                SectionTitle(definition.getString("title"))
                if (availability?.optString("status") == "available") Hint("可按实际需求发起")
                else Hint(availability?.optString("reason")?.ifBlank { null } ?: "当前不可用")
            }
        }
        items(messages, key = { it.getString("dispatch_id") }) { dispatch ->
            val key = dispatch.getString("dispatch_id")
            val entry = reports.firstOrNull { it.id == key }
            val args = dispatch.getJSONObject("args")
            if (dispatch.getString("capability") == FABRIC_REMINDER_CAPABILITY) {
                Panel {
                    SectionTitle("出发提醒")
                    Hint(args.getString("message"))
                    if (entry == null && session != null) {
                        if (!notificationGranted || !remindersBound) {
                            Hint("开启系统通知并授权此设备后才能发送。")
                        } else {
                            Button(enabled = !working, onClick = { perform {
                                device.postReminder(session, key)
                                status = "Android 已接收本机出发通知"
                            } }) { Text("发送本机提醒") }
                        }
                    } else if (entry != null) Hint(deviceReceiptDelivery(entry))
                }
                return@items
            }
            if (dispatch.getString("capability") != FABRIC_EVALUATION_CAPABILITY) return@items
            if (busyWindow == null && agenda.isEmpty()) return@items
            val range = TimeWindow(OffsetDateTime.parse(args.getString("start_at")), OffsetDateTime.parse(args.getString("end_at")))
            val available = isLocallyAvailable(range, busyWindow) && agenda.none {
                !isLocallyAvailable(range, TimeWindow(OffsetDateTime.parse(it.startAt), OffsetDateTime.parse(it.endAt)))
            }
            Panel {
                Text("评估候选时间")
                Hint(formatWindow(range))
                Hint(if (available) "本机日程未发现时段冲突" else "本机日程存在时段冲突")
                if (session != null && entry == null) {
                    Button(enabled = !working, onClick = { perform {
                        device.submit(session, dispatch, json("acceptable" to available), "DEVICE_OBSERVED")
                        runs = device.runs(session)
                        status = "已登记设备回执"
                    } }) { Text("提交本机评估") }
                } else if (entry != null) Hint(deviceReceiptDelivery(entry))
            }
        }
        items(runs, key = { it.getString("run_id") }) { run ->
            val nodes = run.getJSONArray("nodes")
            val rows = List(nodes.length(), nodes::getJSONObject)
            val approvals = rows.filter { it.optBoolean("can_vote") }
            Panel {
                SectionTitle(run.getString("title"))
                val phase = mapOf("WAITING" to "等待参与", "SUCCEEDED" to "流程已结束", "BLOCKED" to "待处理",
                    "RUNNING" to "运行中", "PAUSED" to "已暂停", "CANCELLED" to "已取消")
                val state = run.getString("state")
                Hint((phase[state] ?: state) + " · 图版本 " + run.getInt("graph_revision"))
                fabricProvenanceLabel(run.optString("provenance"))?.let { Hint(it) }
                for (node in rows) {
                    fabricReceiptLabel(node.optString("receipt_kind"))?.let { Hint(it) }
                    if (!node.isNull("detail")) node.optString("detail").takeIf(String::isNotBlank)?.let { Hint(it) }
                    if (session != null && node.optBoolean("can_evaluate")) {
                        val window = node.getJSONObject("window")
                        val range = TimeWindow(OffsetDateTime.parse(window.getString("start_at")), OffsetDateTime.parse(window.getString("end_at")))
                        Hint(formatWindow(range))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for ((label, available) in listOf("报告可参加" to true, "报告不可参加" to false)) {
                                TextButton(enabled = !working, onClick = { perform {
                                    device.evaluateManually(session, run, node, available)
                                    runs = device.runs(session)
                                    messages = device.inbox(session)
                                    status = "已保存本人提交的可行性报告"
                                } }) { Text(label) }
                            }
                        }
                    }
                }
                if (session != null) approvals.forEach { node ->
                    Text(node.getString("summary"))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(enabled = !working, onClick = { perform {
                            device.vote(session, run, node, "approved")
                            runs = device.runs(session)
                            status = "已批准工作流安排"
                        } }) { Text("批准工作流安排") }
                        OutlinedButton(enabled = !working, onClick = { perform {
                            device.vote(session, run, node, "rejected")
                            runs = device.runs(session)
                            status = "已拒绝工作流安排"
                        } }) { Text("拒绝安排") }
                    }
                }
            }
        }
        item {
            val sent = reports.count { it.status == "sent" }
            val queued = reports.count { it.status == "pending" }
            val rejected = reports.count { it.status == "rejected" }
            if (sent + queued + rejected > 0) {
                Panel { Hint("设备回执 · 已同步 $sent · 待同步 $queued · 已失效 $rejected") }
            }
        }
    }
}

private fun deviceReceiptDelivery(result: DeviceResult): String = when (result.status) {
    "sent" -> "回执已同步"
    "rejected" -> "服务未接收此回执，请取回最新节点"
    else -> "回执已保存在本机，等待同步"
}
