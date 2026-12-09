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

internal data class NotificationOriginalRequest(val sourcePackage: String? = null) {
    val sourceName: String?
        get() = when (sourcePackage) {
            "com.tencent.mobileqq" -> "QQ"
            "com.tencent.mm" -> "微信"
            else -> null
        }
}

private const val MESSAGE_APP = "(QQ|微信|WeChat)"
private const val RECENT_MESSAGE = """(?:(?:当前|最近|最新|新|刚收到)的?)?\s*(?:消息|通知)"""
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
    val match = readRequest.matchEntire(clause) ?: unreadQuestion.matchEntire(clause) ?: return null
    return NotificationOriginalRequest(when (match.groupValues[1].lowercase()) {
        "qq" -> "com.tencent.mobileqq"
        "微信", "wechat" -> "com.tencent.mm"
        else -> null
    })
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
)

@Composable
internal fun NotificationOriginalsDialog(
    profile: String,
    request: NotificationOriginalRequest,
    openSources: (() -> Unit)? = null,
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
        title = { Text(request.sourceName?.let { "${it}通知原文" } ?: "通知原文") },
        text = {
            Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val current = result
                if (current == null) {
                    Text("正在读取当前通知…")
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
            }
        },
    )
}
