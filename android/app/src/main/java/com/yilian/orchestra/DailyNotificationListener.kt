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
import kotlinx.coroutines.launch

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
    fun update(connected: Boolean) { value.value = connected }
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
        DailyListenerConnection.update(true)
        if (!hasDailyNotificationAccess()) return
        // Android exposes the currently active notifications. The Room grant time excludes notifications posted before opt-in.
        activeNotifications?.sortedBy { it.postTime }?.forEach { enqueue(it, removed = false) }
    }

    override fun onListenerDisconnected() {
        DailyListenerConnection.update(false)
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
        val notification = sbn.notification
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val extras = notification.extras
        val latest = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)?.messages?.maxByOrNull { it.timestamp }
        val plain = latest?.text?.toString() ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val hidden = Regex("(?:你?收到|有)\\s*\\d*\\s*(?:条)?\\s*(?:新)?(?:消息|通知)[。！! ]*|内容已隐藏|内容隐藏|New message", RegexOption.IGNORE_CASE)
        val body = plain.trim().take(8000).takeUnless { hidden.matches(it) }.orEmpty()
        val title = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val time = latest?.timestamp?.takeIf { it > 0 && it <= sbn.postTime } ?: sbn.postTime
        // The notification key identifies updates; a messaging-style message carries a separate actual posted timestamp.
        val reference = sbn.key + if (latest != null) ":$time" else ""
        store.importText(event.profile, IntakeText(source.label, sbn.packageName, reference, title, body,
            Instant.ofEpochMilli(sbn.postTime), "ANDROID_NOTIFICATION", sbn.key, messageTime = Instant.ofEpochMilli(time)))
    }

    override fun onDestroy() {
        DailyListenerConnection.update(false)
        queue.close()
        scope.cancel()
        super.onDestroy()
    }
}
