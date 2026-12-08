package com.yilian.orchestra

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun PermissionCenter(openScreenTools: () -> Unit, openDailySources: () -> Unit, openLifeTwin: () -> Unit) {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    val scan by CurrentScreen.state.collectAsStateWithLifecycle()
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh++ }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh++ }

    val (notifications, microphone, calendar, usage) = remember(refresh) {
        listOf(context.getSystemService(NotificationManager::class.java).areNotificationsEnabled(),
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
            context.lifeCalendarAllowed(), context.lifeUsageAllowed())
    }
    val appSettings = { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))) }

    LazyColumn(contentPadding = contentPadding, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            PermissionItem("当前屏幕", if (scan.running) "本次识别进行中" else "每次由系统确认",
                "只采集一帧并在本机识字。识别结果由你决定是否转用。", "打开屏幕识别", openScreenTools)
        }
        item { AssistantOverlaySettings() }
        item {
            PermissionItem("通知读取", if (context.hasDailyNotificationAccess()) "系统已允许" else "未允许",
                "只有选择允许的应用后，新的系统通知才进入本机事务收件箱。", "管理采集来源", openDailySources)
        }
        item {
            PermissionItem("通知", if (notifications) "已允许" else "未允许", "用于待办提醒和悬浮窗停止入口。", "管理通知") {
                if (!notifications && Build.VERSION.SDK_INT >= 33) request.launch(Manifest.permission.POST_NOTIFICATIONS)
                else context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            }
        }
        item {
            PermissionItem("麦克风", if (microphone) "已允许" else "未允许", "点按语音按钮后才开始录音。", if (microphone) "撤回或管理" else "申请权限") {
                if (microphone) appSettings() else request.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
        item {
            PermissionItem("系统日历", if (calendar) "已允许读取" else "未允许", "日历授权和生活孪生的数据来源开关分别管理。", if (calendar) "撤回或管理" else "申请权限") {
                if (calendar) appSettings() else request.launch(Manifest.permission.READ_CALENDAR)
            }
        }
        item {
            PermissionItem("使用情况访问", if (usage) "已允许" else "未允许", "生活孪生仅使用你在来源设置中启用的本机使用情况。", "打开系统授权") {
                context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            }
        }
        item { OutlinedButton(onClick = openLifeTwin) { Text("管理生活孪生数据来源") } }
    }
}

@Composable
private fun PermissionItem(title: String, status: String, description: String, action: String, onClick: () -> Unit) {
    Panel {
        SectionTitle(title)
        Text(status)
        Hint(description)
        OutlinedButton(onClick = onClick) { Text(action) }
    }
}
