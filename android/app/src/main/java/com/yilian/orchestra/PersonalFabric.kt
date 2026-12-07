package com.yilian.orchestra

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow
import org.json.JSONObject

@Entity(tableName = "fabric_personal_runs")
data class PersonalFabricRun(
    @PrimaryKey val id: String,
    val profile: String,
    val findingId: String,
    val effect: String,
    val title: String,
    val targetAt: Long,
    val endAt: Long?,
    val entryId: String?,
    val originalStart: String?,
    val originalEnd: String?,
    val createdAt: Long,
    val status: String = "WAITING_APPROVAL",
    val approvedAt: Long? = null,
    val receiptAt: Long? = null,
) {
    val authority: String get() = "personal"
    val definitionId: String get() = when (effect) {
        "REMINDER" -> "life.reminder"
        "BRIDGE_PREVIEW" -> "life.bridge.preview"
        else -> "life.reschedule"
    }
    val approvalDeadline: Long get() = createdAt + TimeUnit.DAYS.toMillis(1)

    internal fun matchesOriginal(entry: AssistantEntry) =
        entry.id == entryId && entry.title == title && entry.status == "active" &&
            entry.startAt == originalStart && entry.endAt == originalEnd

    internal fun changedEntry(entry: AssistantEntry) =
        entry.copy(startAt = targetAt.asScheduleTime(), endAt = requireNotNull(endAt).asScheduleTime())
}

private fun Long.asScheduleTime() = Instant.ofEpochMilli(this).atOffset(ZoneOffset.UTC).toString()

internal fun personalReminderRun(
    profile: String, findingId: String, title: String, at: Instant, now: Instant,
): PersonalFabricRun {
    require(!at.isBefore(now.minusSeconds(60))) { "请选择之后的提醒时间" }
    val id = personalRunId(profile, findingId, "REMINDER", at.toString(), title)
    return PersonalFabricRun(id, profile, findingId, "REMINDER", title, at.toEpochMilli(),
        null, null, null, null, now.toEpochMilli())
}

internal fun personalRescheduleRun(
    profile: String, findingId: String, entry: AssistantEntry, start: Instant, end: Instant, now: Instant,
): PersonalFabricRun {
    require(entry.status == "active" && entry.type in setOf("agenda", "task") &&
        start >= now && end > start) { "请选择尚未完成的本机计划和有效时段" }
    val id = personalRunId(profile, findingId, "RESCHEDULE", entry.id, entry.startAt.orEmpty(),
        entry.endAt.orEmpty(), start.toString(), end.toString())
    return PersonalFabricRun(id, profile, findingId, "RESCHEDULE", entry.title, start.toEpochMilli(),
        end.toEpochMilli(), entry.id, entry.startAt, entry.endAt, now.toEpochMilli())
}

internal fun personalBridgeRun(profile: String, eventId: String, requestId: String, filename: String, now: Instant) =
    PersonalFabricRun(requestId, profile, eventId, "BRIDGE_PREVIEW", filename, now.toEpochMilli(), null,
        null, null, null, now.toEpochMilli(), "BRIDGE_QUEUED", now.toEpochMilli())

internal fun PersonalFabricRun.bridgeProgress(taskId: String, status: BridgeStatus, at: Instant) = copy(
    entryId = taskId,
    status = "BRIDGE_" + status.name,
    receiptAt = if (status == BridgeStatus.VERIFIED) at.toEpochMilli() else null,
)

private fun personalRunId(vararg fields: String): String =
    UUID.nameUUIDFromBytes(fields.joinToString("") { "${it.length}:$it" }.toByteArray(Charsets.UTF_8)).toString()

@Dao
interface PersonalFabricDao {
    @Query("SELECT * FROM fabric_personal_runs WHERE profile = :profile ORDER BY createdAt DESC")
    fun observe(profile: String): Flow<List<PersonalFabricRun>>

    @Query("SELECT * FROM fabric_personal_runs WHERE profile = :profile")
    suspend fun list(profile: String): List<PersonalFabricRun>

    @Query("SELECT * FROM fabric_personal_runs WHERE id = :id")
    suspend fun find(id: String): PersonalFabricRun?

    @Query("""SELECT * FROM fabric_personal_runs WHERE profile = :profile AND effect = 'BRIDGE_PREVIEW'
        AND entryId IS NOT NULL AND status NOT IN ('BRIDGE_VERIFIED', 'BRIDGE_CANCELLED')""")
    suspend fun bridgeRuns(profile: String): List<PersonalFabricRun>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun add(run: PersonalFabricRun)

    @Update
    suspend fun save(run: PersonalFabricRun)

    @Query("DELETE FROM fabric_personal_runs WHERE profile = :profile")
    suspend fun purge(profile: String)

    @Query("""UPDATE fabric_personal_runs SET status = 'CANCELLED' WHERE profile = :profile
        AND findingId IN (:findings) AND status IN ('WAITING_APPROVAL', 'SCHEDULED', 'PERMISSION_REQUIRED')""")
    suspend fun invalidate(profile: String, findings: List<String>)
}

internal fun createPersonalFabricTable(db: SupportSQLiteDatabase) {
    db.execSQL("""CREATE TABLE fabric_personal_runs (
        id TEXT NOT NULL PRIMARY KEY, profile TEXT NOT NULL, findingId TEXT NOT NULL,
        effect TEXT NOT NULL, title TEXT NOT NULL, targetAt INTEGER NOT NULL, endAt INTEGER,
        entryId TEXT, originalStart TEXT, originalEnd TEXT, createdAt INTEGER NOT NULL,
        status TEXT NOT NULL, approvedAt INTEGER, receiptAt INTEGER
    )""")
}

internal fun personalCapability(context: Context, run: PersonalFabricRun): String {
    val definition = context.assets.open("${run.definitionId}.json").bufferedReader().use { JSONObject(it.readText()) }
    check(definition.getString("authority") == run.authority && definition.getInt("definition_version") == 1)
    val nodes = definition.getJSONArray("nodes")
    return (0 until nodes.length()).asSequence().map(nodes::getJSONObject)
        .single { it.getString("kind") == "call" && it.optString("approval") == "approve" }
        .getString("capability")
}

internal class PersonalFabric(context: Context) {
    private val app = context.applicationContext
    private val sync = OrchestraSync.get(app)
    private val database = sync.privateDatabase
    private val dao = database.personalFabricDao()
    private val assistant = sync.assistantDao
    private val notifications = app.getSystemService(NotificationManager::class.java)

    fun runs(profile: String) = dao.observe(profile)

    suspend fun proposeReminder(profile: String, findingId: String, title: String, at: Instant): PersonalFabricRun =
        propose(personalReminderRun(profile, findingId, title.trim(), at, Instant.now()))

    suspend fun proposeReschedule(
        profile: String, findingId: String, entry: AssistantEntry, start: Instant, end: Instant,
    ): PersonalFabricRun = propose(personalRescheduleRun(profile, findingId, entry, start, end, Instant.now()))

    private suspend fun propose(run: PersonalFabricRun): PersonalFabricRun = database.withTransaction {
        require(database.lifeTwinDao().record(run.profile, "prediction", run.findingId) != null) {
            "方案依据已有变化，请刷新后重新核对"
        }
        personalCapability(app, run)
        dao.add(run)
        requireNotNull(dao.find(run.id))
    }

    suspend fun approve(run: PersonalFabricRun) {
        val scheduled = database.withTransaction {
            val current = dao.find(run.id) ?: return@withTransaction null
            if (current.profile != run.profile || current.status !in setOf("WAITING_APPROVAL", "PERMISSION_REQUIRED"))
                return@withTransaction null
            val now = System.currentTimeMillis()
            if (current.status == "WAITING_APPROVAL" && now > current.approvalDeadline) {
                dao.save(current.copy(status = "PLAN_CHANGED"))
                return@withTransaction null
            }
            val effect = personalCapability(app, current)
            if (effect == "local.life.reminder@1") {
                val status = if (notificationAllowed()) "SCHEDULED" else "PERMISSION_REQUIRED"
                val updated = current.copy(status = status, approvedAt = now)
                dao.save(updated)
                return@withTransaction updated.takeIf { status == "SCHEDULED" }
            }
            check(effect == "local.life.reschedule@1")
            val entry = current.entryId?.let { assistant.find(it) }
            if (entry == null || !current.matchesOriginal(entry) || current.targetAt < now) {
                dao.save(current.copy(status = "PLAN_CHANGED"))
                return@withTransaction null
            }
            assistant.save(current.changedEntry(entry))
            dao.save(current.copy(status = "EXECUTED", approvedAt = now, receiptAt = now))
            null
        }
        scheduled?.let(::enqueue)
    }

    suspend fun resume(profile: String) {
        dao.list(profile).filter { it.status == "SCHEDULED" }.forEach(::enqueue)
    }

    suspend fun cancel(run: PersonalFabricRun) {
        val cancelled = database.withTransaction {
            val current = dao.find(run.id) ?: return@withTransaction false
            if (current.profile != run.profile || current.status == "CANCELLED") return@withTransaction false
            if (current.status == "EXECUTED") {
                if (current.effect != "RESCHEDULE") return@withTransaction false
                val entry = current.entryId?.let { assistant.find(it) }
                if (entry == null || entry.status != "active" || entry.title != current.title ||
                    current.changedEntry(entry) != entry) {
                    dao.save(current.copy(status = "PLAN_CHANGED"))
                    return@withTransaction false
                }
                assistant.save(entry.copy(startAt = current.originalStart, endAt = current.originalEnd))
            }
            dao.save(current.copy(status = "CANCELLED"))
            true
        }
        if (cancelled) clearWork(run.id)
    }

    suspend fun purge(profile: String) {
        val runs = database.withTransaction {
            val current = dao.list(profile)
            dao.purge(profile)
            current
        }
        runs.forEach { clearWork(it.id) }
    }

    private fun enqueue(run: PersonalFabricRun) {
        val delay = (run.targetAt - System.currentTimeMillis()).coerceAtLeast(0)
        val request = OneTimeWorkRequestBuilder<PersonalFabricReminderWorker>()
            .setInitialDelay(delay, TimeUnit.MILLISECONDS).setInputData(workDataOf("run" to run.id)).build()
        WorkManager.getInstance(app).enqueueUniqueWork("fabric-personal-${run.id}", ExistingWorkPolicy.KEEP, request)
    }

    private fun clearWork(id: String) {
        WorkManager.getInstance(app).cancelUniqueWork("fabric-personal-$id")
        notifications.cancel(id, 0)
    }

    private fun notificationAllowed() = notifications.areNotificationsEnabled() &&
        notifications.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    internal suspend fun postReminder(id: String) = database.withTransaction {
        val run = dao.find(id) ?: return@withTransaction
        if (run.status != "SCHEDULED" || run.effect != "REMINDER") return@withTransaction
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "生活孪生提醒", NotificationManager.IMPORTANCE_DEFAULT))
        if (!notificationAllowed()) {
            dao.save(run.copy(status = "PERMISSION_REQUIRED"))
            return@withTransaction
        }
        val notice = Notification.Builder(app, CHANNEL).setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("生活孪生提醒").setContentText(run.title).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true).setAutoCancel(true).build()
        notifications.notify(id, 0, notice)
        dao.save(run.copy(status = "EXECUTED", receiptAt = System.currentTimeMillis()))
    }

    companion object { private const val CHANNEL = "fabric.personal.reminders" }
}

class PersonalFabricReminderWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val id = inputData.getString("run") ?: return Result.failure()
        PersonalFabric(applicationContext).postReminder(id)
        return Result.success()
    }
}
