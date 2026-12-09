package com.yilian.orchestra

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.room.withTransaction
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONObject

internal const val OPEN_DAILY_TASK = "com.yilian.orchestra.OPEN_DAILY_TASK"
private const val DAILY_ALARM = "com.yilian.orchestra.DAILY_ALARM"
private const val DAILY_CHANNEL = "daily.private.reminders"
private const val LEGACY_CHANNEL = "assistant.reminders"

internal fun AssistantEntry.dailyTarget(): String? =
    if (type != "reminder" || !details.startsWith('{')) null
    else runCatching { JSONObject(details).dailyText("daily_entry_id") }.getOrNull()

internal fun Context.dailyReminderSettings(profile: String) = getSharedPreferences("daily-policy-" + lifeStableId(profile), Context.MODE_PRIVATE)
internal fun Context.canUseDailyExactAlarm() = Build.VERSION.SDK_INT < 31 ||
    getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

private fun alarmIntent(context: Context, id: String, flags: Int): PendingIntent? =
    PendingIntent.getBroadcast(context, 0, Intent(context, DailyReminderReceiver::class.java).setAction(DAILY_ALARM)
        .setData(Uri.Builder().scheme("orchestra").authority("daily-alarm").appendPath(id).build()),
        flags or PendingIntent.FLAG_IMMUTABLE)

internal fun cancelDailyAlarm(context: Context, id: String) {
    alarmIntent(context, id, PendingIntent.FLAG_NO_CREATE)?.let { operation ->
        context.getSystemService(AlarmManager::class.java).cancel(operation)
    }
}

internal fun updateDailyAlarm(context: Context, entry: AssistantEntry) {
    cancelDailyAlarm(context, entry.id)
    if (!context.dailyReminderSettings(entry.profile).getBoolean("exact", false) || !context.canUseDailyExactAlarm()) return
    val at = entry.startAt?.let(OffsetDateTime::parse)?.toInstant()?.toEpochMilli() ?: return
    val operation = alarmIntent(context, entry.id, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
    val manager = context.getSystemService(AlarmManager::class.java)
    try {
        manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation)
    } catch (_: SecurityException) {
        // WorkManager was persisted before asking AlarmManager. Permission can be revoked between the two calls.
    }
}

internal suspend fun deliverAssistantReminder(context: Context, id: String, now: Instant = Instant.now()) {
    val sync = OrchestraSync.get(context)
    val dao = sync.assistantDao
    val delayed = sync.privateDatabase.withTransaction {
        val entry = dao.find(id)?.takeIf { it.profile == assistantProfile(sync.sessions.load()) && it.status == "active" && it.type == "reminder" }
            ?: return@withTransaction null
        val whenDue = entry.startAt?.let(OffsetDateTime::parse)?.toInstant() ?: return@withTransaction null
        if (whenDue > now) return@withTransaction entry
        val task = entry.dailyTarget()?.let { dao.find(it)?.takeIf { task -> task.profile == entry.profile && task.status in obligationActionableStates } }
        if (entry.dailyTarget() != null && task == null) {
            dao.save(entry.copy(status = "canceled"))
            return@withTransaction null
        }
        if (task != null) {
            val limit = task.startAt?.let(OffsetDateTime::parse)?.toInstant()
            val meta = JSONObject(entry.details)
            val missed = !now.isBefore(whenDue.plus(Duration.ofHours(6)))
            if (missed) {
                dao.save(entry.copy(status = "expired"))
                return@withTransaction null
            }
            val session = sync.sessions.load()
            val policy = sync.lifeTwin(lifeTwinProfile(session), session).interventionSettings()
            val local = now.atZone(ZoneId.systemDefault())
            val quietFrom = policy.quietFrom
            val quietUntil = policy.quietUntil
            val time = local.toLocalTime()
            val quiet = if (quietFrom < quietUntil) time >= quietFrom && time < quietUntil
                else quietFrom > quietUntil && (time >= quietFrom || time < quietUntil)
            if (quiet) {
                val end = (if (time >= quietUntil) local.toLocalDate().plusDays(1) else local.toLocalDate()).atTime(quietUntil).atZone(local.zone)
                if (limit != null && !end.toInstant().isBefore(limit)) {
                    dao.save(entry.copy(status = "expired", details = meta.put("reason", "QUIET_WINDOW").toString()))
                    return@withTransaction null
                }
                return@withTransaction entry.copy(startAt = end.toOffsetDateTime().toString()).also { dao.save(it) }
            }
        }
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = if (task == null) LEGACY_CHANNEL else DAILY_CHANNEL
        manager.createNotificationChannel(NotificationChannel(channel, if (task == null) "万象序提醒" else "任务与日程提醒",
            NotificationManager.IMPORTANCE_DEFAULT))
        if (!manager.areNotificationsEnabled() || manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) {
            dao.save(entry.copy(status = "permission"))
            return@withTransaction null
        }
        val builder = Notification.Builder(context, channel).setSmallIcon(R.drawable.ic_launcher)
            .setAutoCancel(true).setContentTitle("万象序提醒").setContentText(entry.title)
        if (task != null) {
            val mode = context.dailyReminderSettings(entry.profile).getString("preview", "SUMMARY")
            val target = Intent(context, MainActivity::class.java).setAction(OPEN_DAILY_TASK)
                .setData(Uri.Builder().scheme("orchestra").authority("daily-task").appendPath(task.id).build())
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            builder.setCategory(Notification.CATEGORY_REMINDER).setGroup(DAILY_CHANNEL)
                .setContentIntent(PendingIntent.getActivity(context, 0, target, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
                .setVisibility(when (mode) {
                    "FULL" -> Notification.VISIBILITY_PUBLIC
                    "HIDDEN" -> Notification.VISIBILITY_SECRET
                    else -> Notification.VISIBILITY_PRIVATE
                })
                .setPublicVersion(Notification.Builder(context, channel).setSmallIcon(R.drawable.ic_launcher)
                    .setContentTitle("万象序提醒").setContentText("解锁后查看事务").build())
        }
        manager.notify(entry.id.hashCode(), builder.build())
        val details = if (task == null) entry.details else JSONObject(entry.details).put("system_accepted_at", now.toString()).toString()
        dao.save(entry.copy(status = "system_accepted", details = details))
        null
    }
    delayed?.let { AssistantReminder.update(context, it) }
}

internal suspend fun restoreDailyReminders(context: Context) {
    val sync = OrchestraSync.get(context)
    val profile = assistantProfile(sync.sessions.load())
    val manager = context.getSystemService(NotificationManager::class.java)
    val channelEnabled = manager.getNotificationChannel(DAILY_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    sync.assistantDao.entries(profile).first().filter { it.dailyTarget() != null }.forEach { reminder ->
        if (reminder.status == "active") AssistantReminder.update(context, reminder)
        if (reminder.status == "permission" && manager.areNotificationsEnabled() && channelEnabled) {
            val next = reminder.copy(status = "active")
            sync.assistantDao.save(next)
            AssistantReminder.update(context, next)
        }
    }
    sync.privateDatabase.dailyDao().expire(profile, Instant.now().toEpochMilli())
}

class DailyReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val token = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (intent.action == DAILY_ALARM) {
                    intent.data?.lastPathSegment?.let { deliverAssistantReminder(context, it) }
                } else restoreDailyReminders(context)
            } finally { token.finish() }
        }
    }
}

class DailyRetentionWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        OrchestraSync.get(applicationContext).privateDatabase.dailyDao().expireAll(Instant.now().toEpochMilli())
        return Result.success()
    }
}

internal fun requestDailyRetention(context: Context) {
    WorkManager.getInstance(context).enqueueUniquePeriodicWork("daily-retention", ExistingPeriodicWorkPolicy.KEEP,
        PeriodicWorkRequestBuilder<DailyRetentionWorker>(1, TimeUnit.DAYS).build())
}
