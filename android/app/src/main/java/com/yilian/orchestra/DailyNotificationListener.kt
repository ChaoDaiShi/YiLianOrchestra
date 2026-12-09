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

    suspend fun originals(context: Context, profile: String, query: NotificationOriginalRequest): NotificationOriginals =
        withContext(Dispatchers.Main.immediate) {
            if (!context.hasDailyNotificationAccess()) {
                return@withContext NotificationOriginals(
                    explanation = "Android 通知读取尚未授权。请在来源与提醒中打开系统授权。",
                    needsSources = true,
                )
            }
            val service = listener ?: return@withContext NotificationOriginals(
                explanation = "Android 通知读取已授权，通知监听服务尚未连接。请稍后重试。",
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
                    explanation = "Android 通知权限已开启。请在来源与提醒中选择并启用$source，再接收一条新通知。",
                    needsSources = true,
                )
            }
            if (query.statusOnly) {
                val source = query.sourceName?.let { "${it}来源已启用。" } ?: "已启用 ${sources.size} 个通知来源。"
                return@withContext NotificationOriginals(
                    explanation = "Android 通知读取已授权，通知监听已连接。$source 可查看仍在通知栏的授权后新通知。",
                    canPreview = true,
                )
            }
            val active = try {
                service.activeNotifications.orEmpty()
            } catch (_: SecurityException) {
                return@withContext NotificationOriginals(explanation = "当前无法读取 Android 通知，请检查通知权限。")
            }
            val items = active.asSequence().sortedByDescending(StatusBarNotification::getPostTime).mapNotNull { sbn ->
                val source = sources[sbn.packageName] ?: return@mapNotNull null
                val enabledAt = source.enabledAt ?: return@mapNotNull null
                if (sbn.postTime < enabledAt) return@mapNotNull null
                val content = sbn.notification.content(sbn.postTime) ?: return@mapNotNull null
                if (content.time < enabledAt) return@mapNotNull null
                NotificationOriginal(source.label, content.title, content.text, Instant.ofEpochMilli(sbn.postTime))
            }.take(5).toList()
            val source = query.sourceName ?: "已启用应用"
            NotificationOriginals(items, explanation = "通知监听已连接。当前没有可读取的${source}新通知，请确认通知仍在系统通知栏。")
        }
}

private data class NotificationContent(val title: String, val text: String, val time: Long, val messaging: Boolean)

private fun Notification.content(postedAt: Long): NotificationContent? {
    if (flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
    val latest = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(this)?.messages?.maxByOrNull { it.timestamp }
    val text = latest?.text?.toString() ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
    val title = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
        ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
    val time = latest?.timestamp?.takeIf { it > 0 && it <= postedAt } ?: postedAt
    return NotificationContent(title, text, time, latest != null)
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
        if (source.enabledAt == null || sbn.postTime < source.enabledAt) return
        if (event.removed) {
            store.dao.notificationState(event.profile, sbn.packageName, sbn.key, "NOTIFICATION_REMOVED")
            return
        }
        val content = sbn.notification.content(sbn.postTime) ?: return
        val hidden = Regex("(?:你?收到|有)\\s*\\d*\\s*(?:条)?\\s*(?:新)?(?:消息|通知)[。！! ]*|内容已隐藏|内容隐藏|New message", RegexOption.IGNORE_CASE)
        val body = content.text.trim().take(8000).takeUnless { hidden.matches(it) }.orEmpty()
        // The notification key identifies updates; a messaging-style message carries a separate actual posted timestamp.
        val reference = sbn.key + if (content.messaging) ":${content.time}" else ""
        store.importText(event.profile, IntakeText(source.label, sbn.packageName, reference, content.title, body,
            Instant.ofEpochMilli(sbn.postTime), "ANDROID_NOTIFICATION", sbn.key, messageTime = Instant.ofEpochMilli(content.time)))
    }

    override fun onDestroy() {
        DailyListenerConnection.detach(this)
        queue.close()
        scope.cancel()
        super.onDestroy()
    }
}
