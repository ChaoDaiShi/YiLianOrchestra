package com.yilian.orchestra

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.CalendarContract
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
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
    val notifications = context.getSystemService(NotificationManager::class.java)
    var notificationGranted by remember {
        mutableStateOf(Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
    }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notificationGranted = it
    }
    val profile = session?.let { OrchestraSync.get(context).profile(it) }
    val journal = remember(profile) { profile?.let(device.dao::results) ?: flowOf(emptyList()) }
    val reports by journal.collectAsState(initial = emptyList())
    val agenda by device.dao.agenda().collectAsState(initial = emptyList())
    var messages by remember(profile) { mutableStateOf<List<JSONObject>>(emptyList()) }
    var runs by remember(profile) { mutableStateOf<List<JSONObject>>(emptyList()) }
    var status by remember(profile) { mutableStateOf("") }
    var working by remember(profile) { mutableStateOf(false) }
    var bound by remember(profile) { mutableStateOf(session?.let(device::deviceId) != null) }
    var title by rememberSaveable { mutableStateOf("") }
    var start by rememberSaveable { mutableStateOf(formatInputTime(OffsetDateTime.now().plusHours(1))) }
    var end by rememberSaveable { mutableStateOf(formatInputTime(OffsetDateTime.now().plusHours(2))) }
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
        device.flush(active)
        messages = device.inbox(active)
        runs = device.runs(active)
        status = if (messages.isEmpty()) "目前没有待评估的工作流节点" else "取回 ${messages.size} 个设备节点"
    }
    LaunchedEffect(profile) {
        if (session != null) refresh(session)
    }
    LazyColumn(contentPadding = contentPadding, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Panel {
                SectionTitle("本机日程")
                Hint("检查本机忙碌时段，确认后把安排保存在设备。")
                OutlinedTextField(title, { title = it; proposal = null }, Modifier.fillMaxWidth(), label = { Text("日程名称") })
                OutlinedTextField(start, { start = it; proposal = null }, Modifier.fillMaxWidth(), label = { Text("开始时间") })
                OutlinedTextField(end, { end = it; proposal = null }, Modifier.fillMaxWidth(), label = { Text("结束时间") })
                Button(enabled = !working && title.isNotBlank(), onClick = {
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
                Hint("允许后，设备可根据本机忙碌时段判断候选，也可接收出发提醒。")
                if (session == null) {
                    Hint("请先在目标页建立协作身份")
                } else if (!bound) {
                    Button(enabled = !working, onClick = { perform {
                        device.bind(session)
                        bound = true
                        messages = device.inbox(session)
                        runs = device.runs(session)
                        status = "设备已绑定"
                    } }) { Text("允许本机评估") }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(enabled = !working, onClick = { refresh(session) }) { Text("取回工作流") }
                        OutlinedButton(enabled = !working, onClick = { perform {
                            device.revoke(session); bound = false; messages = emptyList()
                            status = "已撤销本机评估权限"
                        } }) { Text("撤销权限") }
                    }
                }
                if (status.isNotEmpty()) Hint(status)
            }
        }
        items(messages, key = { it.getString("dispatch_id") }) { dispatch ->
            val key = dispatch.getString("dispatch_id")
            val entry = reports.firstOrNull { it.id == key }
            val args = dispatch.getJSONObject("args")
            if (dispatch.getString("capability") == "local.notice.remind@1") {
                Panel {
                    SectionTitle("出发提醒")
                    Hint(args.getString("message"))
                    if (entry == null && session != null) {
                        if (!notificationGranted && Build.VERSION.SDK_INT >= 33) {
                            Button(onClick = { notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                                Text("允许通知")
                            }
                        } else {
                            Button(enabled = !working, onClick = { perform {
                                check(notifications.areNotificationsEnabled()) { "请先在系统设置中开启应用通知" }
                                val channel = "fabric.departure"
                                notifications.createNotificationChannel(NotificationChannel(channel, "出发提醒", NotificationManager.IMPORTANCE_DEFAULT))
                                val notice = Notification.Builder(context, channel).setSmallIcon(R.drawable.ic_launcher)
                                    .setContentTitle("忆涟·万象序").setContentText(args.getString("message")).setAutoCancel(true).build()
                                notifications.notify(key.hashCode(), notice)
                                device.submit(session, dispatch, json("receipt_ref" to key))
                                status = "设备通知已发送"
                            } }) { Text("发送本机提醒") }
                        }
                    } else Hint("提醒回执已登记")
                }
                return@items
            }
            val range = TimeWindow(OffsetDateTime.parse(args.getString("start_at")), OffsetDateTime.parse(args.getString("end_at")))
            val available = isLocallyAvailable(range, busyWindow)
            Panel {
                Text("评估候选时间")
                Hint(formatWindow(range))
                Hint(if (available) "本机判断：可参加" else "本机判断：与忙碌时段冲突")
                if (session != null && entry == null) {
                    Button(enabled = !working, onClick = { perform {
                        device.submit(session, dispatch, json("acceptable" to available))
                        runs = device.runs(session)
                        status = "已登记设备回执"
                    } }) { Text("提交本机评估") }
                } else {
                    Hint(if (entry?.status == "rejected") "回执已过期，请取回最新节点" else "回执已登记")
                }
            }
        }
        items(runs, key = { it.getString("run_id") }) { run ->
            val nodes = run.getJSONArray("nodes")
            val approvals = List(nodes.length()) { nodes.getJSONObject(it) }.filter { it.optBoolean("can_vote") }
            Panel {
                SectionTitle(run.getString("title"))
                val phase = mapOf("WAITING" to "等待参与", "SUCCEEDED" to "已完成", "BLOCKED" to "待处理",
                    "RUNNING" to "运行中", "PAUSED" to "已暂停", "CANCELLED" to "已取消")
                val state = run.getString("state")
                Hint((phase[state] ?: state) + " · 图版本 " + run.getInt("graph_revision"))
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
