package com.yilian.orchestra

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.time.Duration
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "assistant_entries")
data class AssistantEntry(
    @PrimaryKey val id: String,
    val type: String,
    val title: String,
    val startAt: String? = null,
    val endAt: String? = null,
    val details: String = "",
    val status: String = "active",
)

@Dao
interface AssistantDao {
    @Query("SELECT * FROM assistant_entries ORDER BY COALESCE(startAt, '9999'), title")
    fun entries(): Flow<List<AssistantEntry>>

    @Query("SELECT * FROM assistant_entries WHERE id = :id")
    suspend fun find(id: String): AssistantEntry?

    @Upsert
    suspend fun save(entry: AssistantEntry)
}

internal object AssistantReminder {
    fun workName(id: String) = "assistant-reminder-$id"

    fun update(context: Context, entry: AssistantEntry) {
        val work = WorkManager.getInstance(context)
        val name = workName(entry.id)
        if (entry.status != "active") {
            work.cancelUniqueWork(name)
            context.getSystemService(NotificationManager::class.java).cancel(entry.id.hashCode())
            return
        }
        val start = entry.startAt ?: return
        val delay = Duration.between(OffsetDateTime.now(), OffsetDateTime.parse(start)).toMillis().coerceAtLeast(0)
        val request = OneTimeWorkRequestBuilder<AssistantReminderWorker>().setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf("id" to entry.id)).build()
        work.enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, request)
    }
}

class AssistantReminderWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val id = inputData.getString("id") ?: return Result.failure()
        val dao = OrchestraSync.get(applicationContext).assistantDao
        val entry = dao.find(id) ?: return Result.success()
        if (entry.status != "active" || entry.type != "reminder") return Result.success()
        val notifications = applicationContext.getSystemService(NotificationManager::class.java)
        if (!notifications.areNotificationsEnabled()) {
            dao.save(entry.copy(status = "permission"))
            return Result.success()
        }
        val channel = "assistant.reminders"
        notifications.createNotificationChannel(NotificationChannel(channel, "万象序提醒", NotificationManager.IMPORTANCE_DEFAULT))
        notifications.notify(entry.id.hashCode(), Notification.Builder(applicationContext, channel)
            .setSmallIcon(R.drawable.ic_launcher).setContentTitle("万象序提醒").setContentText(entry.title).setAutoCancel(true).build())
        dao.save(entry.copy(status = "done"))
        return Result.success()
    }
}
