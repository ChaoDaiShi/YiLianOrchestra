package com.yilian.orchestra

import android.content.Context
import androidx.room.Dao
import androidx.room.ColumnInfo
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

internal const val LOCAL_ASSISTANT_PROFILE = "device-local"
internal fun assistantProfile(session: Session?): String = session?.let(::lifeTwinProfile) ?: LOCAL_ASSISTANT_PROFILE
internal fun assistantEntryProfile(twinProfile: String): String =
    if (twinProfile == lifeTwinProfile(null)) LOCAL_ASSISTANT_PROFILE else twinProfile

@Entity(tableName = "assistant_entries")
data class AssistantEntry(
    @PrimaryKey val id: String,
    val type: String,
    val title: String,
    val startAt: String? = null,
    val endAt: String? = null,
    val details: String = "",
    val status: String = "active",
    @ColumnInfo(defaultValue = "'device-local'") val profile: String = LOCAL_ASSISTANT_PROFILE,
    @ColumnInfo(defaultValue = "'UNKNOWN_PROVENANCE'") val provenance: String = "USER_CREATED",
)

internal fun assistantEntryStatus(entry: AssistantEntry): String = when {
    entry.status == "reported_done" || entry.status == "done" && entry.type == "task" -> "用户报告已完成"
    entry.status == "system_accepted" -> "系统已接收通知"
    entry.status == "done" && entry.type == "reminder" -> "旧通知记录 · 系统状态未核验"
    entry.status == "permission" -> "待开启通知权限"
    entry.status == "canceled" -> "已取消"
    entry.status == "archived" -> "已归档"
    entry.status == "preparing" -> "等待准备"
    entry.status == "executing" -> "正在执行"
    entry.status == "submitted" -> "用户报告已提交"
    entry.status == "unknown" -> "结果未知"
    entry.status == "failed" -> "已失败"
    entry.status == "expired" -> "错过提醒时点"
    else -> "已保存"
}

@Dao
interface AssistantDao {
    @Query("SELECT * FROM assistant_entries WHERE profile = :profile ORDER BY COALESCE(startAt, '9999'), title")
    fun entries(profile: String = LOCAL_ASSISTANT_PROFILE): Flow<List<AssistantEntry>>

    @Query("SELECT * FROM assistant_entries WHERE id = :id")
    suspend fun find(id: String): AssistantEntry?

    @Query("SELECT * FROM assistant_entries WHERE id = :id AND profile = :profile")
    fun observe(profile: String, id: String): Flow<AssistantEntry?>

    @Upsert
    suspend fun save(entry: AssistantEntry)

    @Query("DELETE FROM assistant_entries WHERE profile = :profile AND id = :id")
    suspend fun delete(profile: String, id: String)
}

internal object AssistantReminder {
    fun workName(id: String) = "assistant-reminder-$id"

    fun update(context: Context, entry: AssistantEntry) {
        val work = WorkManager.getInstance(context)
        val name = workName(entry.id)
        if (entry.status != "active") {
            work.cancelUniqueWork(name)
            cancelDailyAlarm(context, entry.id)
            context.getSystemService(android.app.NotificationManager::class.java).cancel(entry.id.hashCode())
            return
        }
        val start = entry.startAt ?: return
        val delay = Duration.between(OffsetDateTime.now(), OffsetDateTime.parse(start)).toMillis().coerceAtLeast(0)
        val request = OneTimeWorkRequestBuilder<AssistantReminderWorker>().setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf("id" to entry.id)).build()
        work.enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, request)
        if (entry.dailyTarget() != null) updateDailyAlarm(context, entry)
    }
}

class AssistantReminderWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val id = inputData.getString("id") ?: return Result.failure()
        deliverAssistantReminder(applicationContext, id)
        return Result.success()
    }
}
