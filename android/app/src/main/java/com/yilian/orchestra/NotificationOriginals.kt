package com.yilian.orchestra

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.time.Instant
import java.time.ZoneId

internal data class NotificationOriginalRequest(val sourcePackage: String? = null, val statusOnly: Boolean = false) {
    val sourceName: String?
        get() = when (sourcePackage) {
            "com.tencent.mobileqq" -> "QQ"
            "com.tencent.mm" -> "微信"
            else -> null
        }
}

private const val MESSAGE_APP = "(QQ|微信|WeChat)"
private const val RECENT_MESSAGE = """(?:(?:当前|最近|最新|新|刚收到)的?)?\s*(?:消息|通知)"""
private const val DEVICE = """(?:你|助手|万象序|本机|这台手机)"""
private const val NOTIFICATION_PERMISSION = """(?:通知(?:读取|访问|监听)?|消息读取|读取通知)权限"""
private val capabilityQuestion = Regex(
    """(?:请问\s*)?(?:${DEVICE}\s*)?(?:现在\s*)?(?:能否|能不能|是否能|能|可否|可不可以|可以|有没有权限|有权限|是否有权限|支持不支持|是否支持|支持)\s*(?:读取|查看|访问|获取|监听|读|看)\s*(?:${MESSAGE_APP}\s*的?\s*)?${RECENT_MESSAGE}(?:吗|么)?""",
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
    """(?:请帮我|请|帮我|你能不能|你能|你)?\s*(?:查看|读取|显示|返回|看看|给我看|看|读)(?:一下)?\s*(?:当前|最近|最新)?\s*(?:${MESSAGE_APP}的?)?\s*(?:有没有|有什么|有哪些)?\s*${RECENT_MESSAGE}(?:的?(?:原文|原始(?:内容|文本)))?(?:给我|看看|吗)?""",
    RegexOption.IGNORE_CASE,
)
private val unreadQuestion = Regex(
    """(?:请问|帮我看看)?\s*${MESSAGE_APP}\s*(?:有|有没有|有什么|有哪些)\s*${RECENT_MESSAGE}(?:吗)?""",
    RegexOption.IGNORE_CASE,
)
private val requestClause = Regex("[，,。！!？?；;\\n]")

internal fun notificationOriginalRequest(text: String): NotificationOriginalRequest? {
    val clause = text.split(requestClause).lastOrNull { it.isNotBlank() }?.trim() ?: return null
    val status = capabilityQuestion.matchEntire(clause) ?: permissionQuestion.matchEntire(clause)
        ?: permissionState.matchEntire(clause)
    val match = status ?: readRequest.matchEntire(clause) ?: unreadQuestion.matchEntire(clause) ?: return null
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
    val postedAt: Instant,
)

internal data class NotificationOriginals(
    val items: List<NotificationOriginal> = emptyList(),
    val explanation: String = "",
    val needsSources: Boolean = false,
    val canPreview: Boolean = false,
)

@Composable
internal fun NotificationOriginalsDialog(
    profile: String,
    request: NotificationOriginalRequest,
    openSources: (() -> Unit)? = null,
    openOriginals: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var result by remember(profile, request) { mutableStateOf<NotificationOriginals?>(null) }
    LaunchedEffect(profile, request) {
        result = DailyListenerConnection.originals(context, profile, request)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { onDismiss() }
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
                    Hint("来自当前仍可读取的系统通知。原文仅在本机此处显示。")
                    for ((index, item) in current.items.withIndex()) {
                        if (index > 0) HorizontalDivider()
                        Hint(item.label + " · " + formatTime(item.postedAt.atZone(ZoneId.systemDefault()).toOffsetDateTime()))
                        SelectionContainer {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (item.title.isNotBlank()) Text(item.title)
                                Text(item.text.ifBlank { "Android 未提供正文。" })
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        dismissButton = {
            if (openSources != null && result?.needsSources == true) {
                TextButton(onClick = { onDismiss(); openSources() }) { Text("打开来源与提醒") }
            } else if (openOriginals != null && result?.canPreview == true) {
                TextButton(onClick = openOriginals) { Text("查看原文") }
            }
        },
    )
}
