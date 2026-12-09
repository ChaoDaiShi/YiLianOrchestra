package com.yilian.orchestra

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.NotificationCompat
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun Context.hasDailyNotificationAccess(): Boolean {
    return if (Build.VERSION.SDK_INT >= 27) {
        getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(
            ComponentName(this, DailyNotificationListener::class.java),
        )
    } else packageName in NotificationManagerCompat.getEnabledListenerPackages(this)
}

internal object DailyListenerConnection {
    private val value = MutableStateFlow(false)
    val connected = value.asStateFlow()
    private var listener: DailyNotificationListener? = null

    fun attach(service: DailyNotificationListener) {
        listener = service
        value.value = true
    }

    fun detach(service: DailyNotificationListener) {
        if (listener === service) {
            listener = null
            value.value = false
        }
    }

    fun requestReconnect(context: Context): Boolean {
        if (listener != null || !context.hasDailyNotificationAccess()) return false
        return try {
            NotificationListenerService.requestRebind(ComponentName(context, DailyNotificationListener::class.java))
            true
        } catch (_: SecurityException) {
            false
        }
    }

    suspend fun originals(context: Context, profile: String, query: NotificationOriginalRequest): NotificationOriginals =
        withContext(Dispatchers.Main.immediate) {
            if (!context.hasDailyNotificationAccess()) {
                return@withContext NotificationOriginals(
                    explanation = "Android 通知读取尚未授权。请在系统设置中允许万象序读取通知。",
                    next = NotificationNextStep.SYSTEM_PERMISSION,
                )
            }
            val service = listener ?: return@withContext NotificationOriginals(
                explanation = "Android 通知读取已授权，通知监听尚未连接。",
                next = NotificationNextStep.RECONNECT,
            )
            val store = DailyStore(context)
            val sources = store.dao.sources(profile).first().filter {
                it.enabledAt != null && (query.sourcePackage == null || it.sourcePackage == query.sourcePackage)
            }.associateBy(DailySource::sourcePackage)
            if (profile != store.currentProfile() || listener !== service || !context.hasDailyNotificationAccess()) {
                return@withContext NotificationOriginals(explanation = "档案或通知权限已变化，请重新查看。")
            }
            if (sources.isEmpty()) {
                val source = query.sourceName ?: "要读取的应用"
                return@withContext NotificationOriginals(
                    explanation = "Android 通知权限已开启。请选择并启用$source，再接收一条新通知。",
                    next = NotificationNextStep.SELECT_SOURCE,
                )
            }
            if (query.statusOnly) {
                val source = query.sourceName?.let { "${it}来源已启用。" } ?: "已启用 ${sources.size} 个通知来源。"
                return@withContext NotificationOriginals(
                    explanation = "Android 通知读取已授权，通知监听已连接。$source 可查看仍在通知栏的授权后新通知。",
                    next = NotificationNextStep.PREVIEW,
                )
            }
            val active = try {
                service.activeNotifications.orEmpty()
            } catch (_: SecurityException) {
                return@withContext NotificationOriginals(explanation = "Android 拒绝了本次通知读取。刷新后可以重新检查当前状态。")
            }
            val matching = active.filter { it.packageName in sources }
            val items = matching.mapNotNull { sbn ->
                val source = sources[sbn.packageName] ?: return@mapNotNull null
                val enabledAt = source.enabledAt ?: return@mapNotNull null
                if (sbn.postTime < enabledAt) return@mapNotNull null
                val content = sbn.notification.content(sbn.postTime) ?: return@mapNotNull null
                if (content.time < enabledAt) return@mapNotNull null
                NotificationOriginal(source.label, content.title, content.text, Instant.ofEpochMilli(content.time),
                    sender = content.sender, bodyNote = content.bodyNote)
            }.sortedByDescending(NotificationOriginal::time)
            val source = query.sourceName ?: "已启用应用"
            val explanation = when {
                matching.isEmpty() -> "通知监听已连接。系统当前没有向万象序提供${source}的有效通知。接收新通知后可以刷新。"
                items.isEmpty() -> "检测到${source}的通知，目前只有启用来源前的通知或分组摘要。接收新通知后可以刷新。"
                else -> "共 ${items.size} 条通知，按消息时间排序。原文仅在本机显示。"
            }
            val shown = items.take(20)
            NotificationOriginals(shown, explanation = if (shown.size < items.size) {
                "共 ${items.size} 条通知，显示最近 ${shown.size} 条。原文仅在本机显示。"
            } else explanation)
        }
}

internal data class NotificationContent(
    val title: String,
    val text: String,
    val time: Long,
    val messaging: Boolean,
    val sender: String? = null,
    val bodyNote: String? = null,
)

private const val NOTIFICATION_COUNT = """(?:(?:\p{Nd}+|[零一二两三四五六七八九十百]+)\s*条?\s*)"""
private val notificationPlaceholder = Regex(
    """(?:(?:你|您)?(?:收到|有)\s*$NOTIFICATION_COUNT?新?|$NOTIFICATION_COUNT?新)(?:消息|通知)[。！!]?|内容(?:已)?隐藏[。！!]?|(?:\p{Nd}+\s+)?new messages?\.?""",
    RegexOption.IGNORE_CASE,
)

internal fun Notification.content(postedAt: Long): NotificationContent? {
    if (flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
    val latest = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(this)
        ?.messages?.asReversed()?.maxByOrNull { it.timestamp }
    val title = sequenceOf(Notification.EXTRA_CONVERSATION_TITLE, Notification.EXTRA_TITLE_BIG, Notification.EXTRA_TITLE)
        .mapNotNull { extras.getCharSequence(it)?.toString()?.takeIf(String::isNotBlank) }.firstOrNull().orEmpty()
    val time = latest?.timestamp?.takeIf { it > 0 && it <= postedAt } ?: postedAt
    if (latest != null) {
        val text = latest.text?.toString().orEmpty()
        val note = when {
            latest.dataMimeType != null -> "附件可在原应用中查看。"
            text.isBlank() -> "这条通知没有提供正文。"
            else -> null
        }
        return NotificationContent(title, text, time, messaging = true,
            sender = latest.person?.name?.toString()?.trim()?.takeIf { it.isNotEmpty() && it != title }, bodyNote = note)
    }

    val expanded = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
    val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES).orEmpty().filterNotNull().map(CharSequence::toString)
    val collapsed = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
    fun isPlaceholder(text: String) = notificationPlaceholder.matches(text.trim())
    val text = expanded.takeIf { it.isNotBlank() && !isPlaceholder(it) }
        ?: lines.filter { it.isNotBlank() && !isPlaceholder(it) }.joinToString("\n").ifEmpty {
            collapsed.takeUnless(::isPlaceholder).orEmpty()
        }
    val note = when {
        text.isNotBlank() -> null
        (listOf(expanded, collapsed) + lines).any(::isPlaceholder) -> "这条通知只提供了提示，正文未公开。"
        else -> "这条通知没有提供正文。"
    }
    return NotificationContent(title, text, time, messaging = false, bodyNote = note)
}

class DailyNotificationListener : NotificationListenerService() {
    private data class Event(val profile: String, val notification: StatusBarNotification, val removed: Boolean)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<Event>(128)
    private val store by lazy { DailyStore(applicationContext) }

    override fun onCreate() {
        super.onCreate()
        scope.launch {
            for (event in queue) {
                try { process(event) } catch (_: IllegalStateException) {
                    // An account switch or a source disabled between delivery and the Room transaction invalidates this event.
                }
            }
        }
    }

    override fun onListenerConnected() {
        DailyListenerConnection.attach(this)
        if (!hasDailyNotificationAccess()) return
        // Android exposes the currently active notifications. The Room grant time excludes notifications posted before opt-in.
        activeNotifications?.sortedBy { it.postTime }?.forEach { enqueue(it, removed = false) }
    }

    override fun onListenerDisconnected() {
        DailyListenerConnection.detach(this)
        if (hasDailyNotificationAccess()) requestRebind(ComponentName(this, DailyNotificationListener::class.java))
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) = enqueue(sbn, removed = false)
    override fun onNotificationRemoved(sbn: StatusBarNotification) = enqueue(sbn, removed = true)

    private fun enqueue(sbn: StatusBarNotification, removed: Boolean) {
        if (sbn.packageName == packageName || !hasDailyNotificationAccess()) return
        queue.trySend(Event(store.currentProfile(), sbn, removed))
    }

    private suspend fun process(event: Event) {
        val sbn = event.notification
        if (event.profile != store.currentProfile() || !hasDailyNotificationAccess()) return
        val source = store.dao.source(event.profile, sbn.packageName) ?: return
        val enabledAt = source.enabledAt ?: return
        if (sbn.postTime < enabledAt) return
        if (event.removed) {
            store.dao.notificationState(event.profile, sbn.packageName, sbn.key, "NOTIFICATION_REMOVED")
            return
        }
        val content = sbn.notification.content(sbn.postTime) ?: return
        if (content.time < enabledAt) return
        // The notification key identifies updates; a messaging-style message carries a separate actual posted timestamp.
        val reference = sbn.key + if (content.messaging) ":${content.time}" else ""
        store.importText(event.profile, IntakeText(source.label, sbn.packageName, reference, content.title, content.text.trim().take(8000),
            Instant.ofEpochMilli(sbn.postTime), "ANDROID_NOTIFICATION", sbn.key, messageTime = Instant.ofEpochMilli(content.time)))
    }

    override fun onDestroy() {
        DailyListenerConnection.detach(this)
        queue.close()
        scope.cancel()
        super.onDestroy()
    }
}
