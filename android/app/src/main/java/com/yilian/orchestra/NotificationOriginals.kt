package com.yilian.orchestra

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.os.bundleOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal data class NotificationOriginalRequest(val sourcePackage: String? = null, val statusOnly: Boolean = false) {
    val sourceName: String?
        get() = when (sourcePackage) {
            "com.tencent.mobileqq" -> "QQ"
            "com.tencent.mm" -> "微信"
            else -> null
        }
}

internal val notificationRequestSaver = Saver<NotificationOriginalRequest?, Bundle>(
    save = { request -> request?.let { bundleOf("source" to it.sourcePackage, "status" to it.statusOnly) } },
    restore = { NotificationOriginalRequest(it.getString("source"), it.getBoolean("status")) },
)

private const val MESSAGE_APP = "(QQ|微信|WeChat)"
private const val RECENT_MESSAGE = """(?:(?:当前|最近|最新|新|刚收到)的?)?\s*(?:消息|通知)"""
private const val DEVICE = """(?:你|助手|万象序|本机|这台手机)"""
private const val DEVICE_SCOPE = """(?:(?:我的?|这台)?(?:手机|设备)(?:上|里|中)?的?|我的|系统)"""
private const val NOTIFICATION_PERMISSION = """(?:通知(?:读取|访问|监听)?|消息读取|读取通知)权限"""
private val capabilityQuestion = Regex(
    """(?:请问\s*)?(?:${DEVICE}\s*)?(?:现在\s*)?(?:能否|能不能|是否能|能|可否|可不可以|可以|有没有权限|有权限|是否有权限|支持不支持|是否支持|支持)\s*(?:读取|查看|访问|获取|监听|读到|看到|读|看)\s*(?:${DEVICE_SCOPE}\s*)?(?:${MESSAGE_APP}\s*的?\s*)?${RECENT_MESSAGE}(?:吗|么)?""",
    RegexOption.IGNORE_CASE,
)
private val diagnoseQuestion = Regex(
    """(?:请问\s*)?(?:我(?:已|已经|明明)?(?:开了(?:通知)?权限|授权了)\s*)?(?:为什么|怎么)(?:还|还是|仍然|一直)?(?:读不到|读取不到|看不到|收不到|读取不了|无法读取|无法查看)\s*(?:${DEVICE_SCOPE}\s*)?(?:${MESSAGE_APP}\s*的?\s*)?${RECENT_MESSAGE}(?:呢|吗)?""",
    RegexOption.IGNORE_CASE,
)
private val missingBodyQuestion = Regex(
    """(?:请问\s*)?(?:为什么|怎么)\s*(?:查看|读取|看)?\s*(?:${MESSAGE_APP}\s*的?\s*)?${RECENT_MESSAGE}(?:时|里|中)?(?:没有|看不到|不显示|读不到)(?:正文|内容|原文)(?:呢|吗)?""",
    RegexOption.IGNORE_CASE,
)
private val permissionQuestion = Regex(
    """(?:请问\s*)?(?:${DEVICE}\s*)?(?:有|有没有|是否有|查看|检查|查一下|核对)\s*(?:${MESSAGE_APP}\s*的?\s*)?${NOTIFICATION_PERMISSION}(?:吗|么)?""",
    RegexOption.IGNORE_CASE,
)
private val permissionState = Regex(
    """(?:请问\s*)?(?:${DEVICE}\s*)?(?:${MESSAGE_APP}\s*的?\s*)?${NOTIFICATION_PERMISSION}\s*(?:状态|(?:是否)?(?:已|已经)?(?:授权|打开|开启|开)(?:了)?(?:吗|么)?|有没有开)""",
    RegexOption.IGNORE_CASE,
)
private val readRequest = Regex(
    """(?:请帮我|请|帮我|你能不能|你能|你)?\s*(?:打开|查看|读取|显示|返回|看看|给我看|看|读)(?:一下)?\s*(?:当前|最近|最新)?\s*(?:${MESSAGE_APP}\s*的?)?\s*(?:有没有|有什么|有哪些)?\s*${RECENT_MESSAGE}(?:的?(?:原文|正文|内容|原始(?:内容|文本)))?(?:给我|看看|吗)?""",
    RegexOption.IGNORE_CASE,
)
private val unreadQuestion = Regex(
    """(?:请问|帮我看看)?\s*${MESSAGE_APP}\s*(?:有|有没有|有什么|有哪些)\s*${RECENT_MESSAGE}(?:吗)?""",
    RegexOption.IGNORE_CASE,
)
private val observedNotificationQuestion = Regex(
    """(?:请问\s*)?(?:你\s*)?(?:刚才|刚刚|已经)?\s*(?:读取|读|查看|看|获取|收到)(?:到)?(?:了)?\s*(?:什么样的|什么|哪些|哪几条)\s*(?:$MESSAGE_APP\s*的?\s*)?$RECENT_MESSAGE(?:呢|吗)?""",
    RegexOption.IGNORE_CASE,
)
private val notificationShadeQuestion = Regex("""(?:系统)?通知栏(?:里|中)?\s*(?:有|有没有|有什么|有哪些|有啥)\s*$RECENT_MESSAGE(?:吗|呢)?""")
private val requestClause = Regex("[，,。！!？?；;\\n]")

internal fun notificationOriginalRequest(text: String): NotificationOriginalRequest? {
    val clause = text.split(requestClause).lastOrNull { it.isNotBlank() }?.trim() ?: return null
    if (clause == "通知读取状态") return NotificationOriginalRequest(statusOnly = true)
    if (notificationShadeQuestion.matches(clause)) return NotificationOriginalRequest()
    val status = capabilityQuestion.matchEntire(clause) ?: permissionQuestion.matchEntire(clause)
        ?: permissionState.matchEntire(clause) ?: diagnoseQuestion.matchEntire(clause)
    val match = status ?: readRequest.matchEntire(clause) ?: unreadQuestion.matchEntire(clause)
        ?: observedNotificationQuestion.matchEntire(clause) ?: missingBodyQuestion.matchEntire(clause) ?: return null
    return NotificationOriginalRequest(when (match.groupValues[1].lowercase()) {
        "qq" -> "com.tencent.mobileqq"
        "微信", "wechat" -> "com.tencent.mm"
        else -> null
    }, statusOnly = status != null)
}

internal data class NotificationOriginal(
    val label: String,
    val title: String,
    val text: String,
    val time: Instant,
    val sender: String? = null,
    val bodyNote: String? = null,
)

internal data class NotificationOriginals(
    val items: List<NotificationOriginal> = emptyList(),
    val explanation: String = "",
    val next: NotificationNextStep = NotificationNextStep.REFRESH,
)

internal enum class NotificationNextStep { SYSTEM_PERMISSION, RECONNECT, SELECT_SOURCE, PREVIEW, REFRESH }

internal fun Context.dailyNotificationApps(): List<Pair<String, String>> =
    packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        .map { it.activityInfo.packageName to it.loadLabel(packageManager).toString() }
        .filter { it.first != packageName }.distinctBy { it.first }.sortedBy { it.second }

@Composable
internal fun NotificationOriginalsDialog(
    profile: String,
    request: NotificationOriginalRequest,
    openSources: (() -> Unit)? = null,
    openOriginals: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(context) { DailyStore(context) }
    val connected by DailyListenerConnection.connected.collectAsStateWithLifecycle()
    var refresh by remember(profile, request) { mutableIntStateOf(0) }
    var result by remember(profile, request, connected, refresh) { mutableStateOf<NotificationOriginals?>(null) }
    var openingSettings by rememberSaveable { mutableStateOf(false) }
    var choosing by remember(profile, request) { mutableStateOf(false) }
    var filter by remember(profile, request) { mutableStateOf("") }
    var savingSource by remember(profile, request) { mutableStateOf(false) }
    var feedback by remember(profile, request) { mutableStateOf("") }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        openingSettings = false
        refresh++
    }
    LaunchedEffect(profile, request, connected, refresh) {
        result = DailyListenerConnection.originals(context, profile, request)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { if (!openingSettings) onDismiss() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(request.sourceName.orEmpty() + if (request.statusOnly) "通知读取状态" else "通知原文") },
        text = {
            Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val current = result
                if (current == null) {
                    Text(if (request.statusOnly) "正在检查本机通知读取状态…" else "正在读取当前通知…")
                } else if (current.items.isEmpty()) {
                    Text(current.explanation)
                } else {
                    Hint(current.explanation)
                    for ((index, item) in current.items.withIndex()) {
                        if (index > 0) HorizontalDivider()
                        Hint(item.label + " · " + formatTime(item.time.atZone(ZoneId.systemDefault()).toOffsetDateTime()))
                        SelectionContainer {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (item.title.isNotBlank()) Text(item.title)
                                item.sender?.let { Hint("发送人 $it") }
                                if (item.text.isNotBlank()) Text(item.text)
                                item.bodyNote?.let { Hint(it) }
                            }
                        }
                    }
                }
                if (current?.next == NotificationNextStep.SELECT_SOURCE && (choosing || request.sourcePackage != null)) {
                    Hint("允许后，该应用新投递的通知可在本机查看，并按事务规则采集。")
                    val apps = remember(request.sourcePackage) {
                        context.dailyNotificationApps().filter { request.sourcePackage == null || it.first == request.sourcePackage }
                    }
                    if (request.sourcePackage == null) {
                        OutlinedTextField(filter, { filter = it }, label = { Text("搜索应用") }, singleLine = true)
                    }
                    val shown = apps.filter { (pkg, label) -> label.contains(filter.trim(), true) || pkg.contains(filter.trim(), true) }
                    if (shown.isEmpty()) Hint(if (request.sourcePackage != null) "此档案中未找到${request.sourceName ?: "该应用"}。" else "未找到匹配的应用。")
                    for ((pkg, label) in shown) {
                        TextButton(enabled = !savingSource, onClick = {
                            savingSource = true
                            scope.launch {
                                try {
                                    val days = store.dao.source(profile, pkg)?.retentionDays ?: 7
                                    store.source(profile, pkg, label, true, days)
                                    feedback = "已允许$label。接收一条新通知后可刷新查看。"
                                    choosing = false
                                    filter = ""
                                    refresh++
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: IllegalStateException) {
                                    feedback = failure.message ?: "来源设置未保存，请重新选择。"
                                } finally {
                                    savingSource = false
                                }
                            }
                        }) { Text("允许 $label") }
                    }
                }
                if (feedback.isNotBlank()) Hint(feedback)
                if (openSources != null && current?.next in setOf(NotificationNextStep.SYSTEM_PERMISSION, NotificationNextStep.SELECT_SOURCE)) {
                    TextButton(onClick = { onDismiss(); openSources() }) { Text("打开来源与提醒") }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        dismissButton = {
            when (result?.next) {
                NotificationNextStep.SYSTEM_PERMISSION -> TextButton(onClick = {
                    openingSettings = true
                    try {
                        settings.launch(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    } catch (_: ActivityNotFoundException) {
                        openingSettings = false
                        feedback = "请在系统设置中搜索「通知使用权」并允许万象序。"
                    }
                }) { Text("去系统授权") }
                NotificationNextStep.RECONNECT -> TextButton(onClick = {
                    if (DailyListenerConnection.requestReconnect(context)) {
                        feedback = "已请求系统重新连接。"
                    }
                    refresh++
                }) { Text("重新连接") }
                NotificationNextStep.SELECT_SOURCE -> if (request.sourcePackage == null && !choosing) {
                    TextButton(onClick = { choosing = true }) { Text("选择应用") }
                }
                NotificationNextStep.PREVIEW -> if (openOriginals != null) TextButton(onClick = openOriginals) { Text("查看原文") }
                NotificationNextStep.REFRESH -> TextButton(onClick = { refresh++ }) { Text("刷新") }
                null -> Unit
            }
        },
    )
}
