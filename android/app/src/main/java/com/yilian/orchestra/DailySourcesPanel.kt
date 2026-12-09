package com.yilian.orchestra

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun DailySourcesPanel(
    store: DailyStore, profile: String, busy: Boolean,
    action: (suspend () -> String) -> Unit, download: () -> Unit,
) {
    val context = LocalContext.current
    val sources by remember(profile) { store.dao.sources(profile) }.collectAsStateWithLifecycle(initialValue = emptyList())
    val connected by DailyListenerConnection.connected.collectAsStateWithLifecycle()
    var refresh by remember { mutableIntStateOf(0) }
    var pick by remember { mutableStateOf(false) }
    var previewOriginals by remember(profile) { mutableStateOf(false) }
    var cleanup by remember { mutableStateOf<DailySource?>(null) }
    val access = remember(refresh, connected) { context.hasDailyNotificationAccess() }
    val installed = remember(refresh, pick) {
        val pm = context.packageManager
        pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .filter { it.first != context.packageName }.distinctBy { it.first }.sortedBy { it.second }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh++ }

    Panel {
        SectionTitle("按应用授权采集")
        Text(when { !access -> "Android 通知读取未授权"; connected -> "通知监听已连接"; else -> "系统已授权，等待通知监听连接" })
        Hint("只能收集所选应用由 Android 投递并公开给监听器的通知。未投递的消息、历史聊天及未随通知提供的附件不可读取。")
        OutlinedButton(onClick = { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }) { Text("打开系统通知读取授权") }
        OutlinedButton(onClick = { previewOriginals = true }) { Text("查看通知原文") }
        if (sources.isEmpty()) Hint("尚未允许任何应用。")
        OutlinedButton(onClick = { pick = !pick }, enabled = !busy) { Text(if (pick) "收起应用选择" else "选择允许的应用") }
        if (pick) {
            for ((pkg, label) in installed.filter { app -> sources.none { it.sourcePackage == app.first } }) {
                TextButton(enabled = !busy, onClick = {
                    action { store.source(profile, pkg, label, true, 7); pick = false; "已允许 $label。新通知仍需系统授权后才能接收。" }
                }) { Text(label + " · " + pkg) }
            }
        }
        for (source in sources) {
            val enabled = source.enabledAt != null
            Text(source.label + " · " + if (enabled) "采集已开启" else "已关闭")
            Hint(source.sourcePackage)
            OutlinedButton(enabled = !busy, onClick = {
                action {
                    store.source(profile, source.sourcePackage, source.label, !enabled, source.retentionDays)
                    if (enabled) "已停止采集。" else "已允许该来源的新通知。"
                }
            }) { Text(if (enabled) "关闭采集并保留历史" else "开启采集") }
            var days by remember(source.sourcePackage, source.retentionDays) { mutableStateOf(source.retentionDays.toString()) }
            OutlinedTextField(days, { days = it }, Modifier.fillMaxWidth(), label = { Text("原文保留天数（1–30）") })
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                TextButton(enabled = !busy && days.toIntOrNull()?.let { it in 1..30 } == true, onClick = {
                    action {
                        store.source(profile, source.sourcePackage, source.label, enabled, days.toInt())
                        "已保存后续采集的保留期限。"
                    }
                }) { Text("保存期限") }
                TextButton(enabled = !busy, onClick = { cleanup = source }) { Text("清理来源") }
            }
        }
        OutlinedButton(onClick = download, enabled = !busy) { Text("导出本机事务") }
    }
    if (previewOriginals) {
        NotificationOriginalsDialog(profile, NotificationOriginalRequest(), onDismiss = { previewOriginals = false })
    }
    val settings = remember(profile) { context.dailyReminderSettings(profile) }
    var exact by remember(profile) { mutableStateOf(settings.getBoolean("exact", false)) }
    var preview by remember(profile) { mutableStateOf(settings.getString("preview", "SUMMARY") ?: "SUMMARY") }
    Panel {
        SectionTitle("锁屏提醒")
        Text("精确提醒")
        Switch(checked = exact, onCheckedChange = { enabled ->
            settings.edit().putBoolean("exact", enabled).apply()
            exact = enabled
            action { restoreDailyReminders(context); "提醒设置已保存。" }
        })
        val allowed = remember(refresh, exact) { context.canUseDailyExactAlarm() }
        Hint(if (exact && allowed) "精确闹钟权限已允许。" else "由系统后台任务调度，可能晚于设定时刻。")
        if (exact && !allowed && Build.VERSION.SDK_INT >= 31) OutlinedButton(onClick = {
            context.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + context.packageName)))
        }) { Text("允许精确提醒") }
        Hint("锁屏预览设置")
        for ((value, label) in listOf("SUMMARY" to "简要提醒", "HIDDEN" to "隐藏敏感内容", "FULL" to "显示事务名称")) {
            FilterChip(preview == value, { settings.edit().putString("preview", value).apply(); preview = value }, label = { Text(label) })
        }
    }
    cleanup?.let { source ->
        AlertDialog(onDismissRequest = { cleanup = null }, title = { Text("清理「" + source.label + "」？") },
            text = { Text("清理后该来源会关闭。你可以保留已确认的事务，或同时删除仅由该来源产生的事务。") },
            confirmButton = {
                TextButton(onClick = {
                    cleanup = null
                    action { store.deleteSource(profile, source.sourcePackage, false); "已清理来源并保留已确认事务。" }
                }) { Text("清理来源") }
            },
            dismissButton = {
                TextButton(onClick = {
                    cleanup = null
                    action { store.deleteSource(profile, source.sourcePackage, true); "已清理来源及其独立派生事务。" }
                }) { Text("清理来源及相关事务") }
            })
    }
}
