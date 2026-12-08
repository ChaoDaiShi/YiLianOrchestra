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
import androidx.work.await
import androidx.work.workDataOf
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

internal enum class FabricActionPhase {
    CREATED, WAITING_APPROVAL, AUTHORIZED, SCHEDULED, DISPATCHED, ACKNOWLEDGED, VERIFIED,
    FAILED, UNKNOWN, CANCELLED, EXPIRED, PLAN_CHANGED, REVERTED,
}

internal enum class PersonalFabricReceiptKind {
    SYSTEM_ACCEPTED, LOCAL_STATE_VERIFIED, BRIDGE_ARTIFACT_VERIFIED,
}

private val reminderLatenessMillis = TimeUnit.MINUTES.toMillis(5)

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
    val approvalDeadline: Long get() = minOf(targetAt, createdAt + TimeUnit.DAYS.toMillis(1))

    internal val phase: FabricActionPhase get() = when (status) {
        "EXECUTED" -> if (effect == "REMINDER") FabricActionPhase.ACKNOWLEDGED else FabricActionPhase.VERIFIED
        "CANCELLED" -> if (effect == "RESCHEDULE" && receiptAt != null) FabricActionPhase.REVERTED else FabricActionPhase.CANCELLED
        "PERMISSION_REQUIRED", "BRIDGE_APPROVAL_REQUIRED" -> FabricActionPhase.WAITING_APPROVAL
        "BRIDGE_QUEUED" -> FabricActionPhase.SCHEDULED
        "BRIDGE_LOCATING" -> FabricActionPhase.DISPATCHED
        else -> FabricActionPhase.valueOf(status.removePrefix("BRIDGE_"))
    }

    internal val receiptKind: PersonalFabricReceiptKind? get() = if (receiptAt == null) null else when (effect) {
        "REMINDER" -> PersonalFabricReceiptKind.SYSTEM_ACCEPTED
        "RESCHEDULE" -> PersonalFabricReceiptKind.LOCAL_STATE_VERIFIED
        "BRIDGE_PREVIEW" -> PersonalFabricReceiptKind.BRIDGE_ARTIFACT_VERIFIED.takeIf { phase == FabricActionPhase.VERIFIED }
        else -> null
    }

    internal val canApprove: Boolean get() = effect != "BRIDGE_PREVIEW" && phase == FabricActionPhase.WAITING_APPROVAL
    internal val canCancel: Boolean get() = effect != "BRIDGE_PREVIEW" && (
        canApprove || phase == FabricActionPhase.AUTHORIZED || phase == FabricActionPhase.SCHEDULED)
    internal val canUndo: Boolean get() = effect == "RESCHEDULE" && phase == FabricActionPhase.VERIFIED
    internal val canReportOutcome: Boolean get() = receiptKind != null &&
        phase in setOf(FabricActionPhase.ACKNOWLEDGED, FabricActionPhase.VERIFIED)

    internal fun approvalPhase(now: Long, planBlock: FabricActionPhase?): FabricActionPhase = when {
        !canApprove -> phase
        now >= approvalDeadline -> FabricActionPhase.EXPIRED
        planBlock != null -> planBlock
        else -> FabricActionPhase.AUTHORIZED
    }

    internal fun reminderDispatchPhase(
        now: Long, planBlock: FabricActionPhase?, notificationAllowed: Boolean,
    ): FabricActionPhase = when {
        phase !in setOf(FabricActionPhase.AUTHORIZED, FabricActionPhase.SCHEDULED, FabricActionPhase.DISPATCHED) -> phase
        approvedAt == null -> FabricActionPhase.FAILED
        approvedAt >= approvalDeadline -> FabricActionPhase.EXPIRED
        now >= targetAt + reminderLatenessMillis -> FabricActionPhase.EXPIRED
        planBlock != null -> planBlock
        !notificationAllowed -> FabricActionPhase.FAILED
        now < targetAt -> FabricActionPhase.SCHEDULED
        else -> FabricActionPhase.DISPATCHED
    }

    internal fun reconcileReminder(observedAt: Long?): PersonalFabricRun =
        if (phase != FabricActionPhase.DISPATCHED) this
        else if (observedAt == null) copy(status = FabricActionPhase.UNKNOWN.name)
        else copy(status = FabricActionPhase.ACKNOWLEDGED.name, receiptAt = observedAt)

    internal fun matchesOriginal(entry: AssistantEntry) =
        entry.id == entryId && entry.title == title && entry.status == "active" && entry.type in setOf("agenda", "task") &&
            entry.startAt == originalStart && entry.endAt == originalEnd

    internal fun changedEntry(entry: AssistantEntry) =
        entry.copy(startAt = targetAt.asScheduleTime(), endAt = requireNotNull(endAt).asScheduleTime())

    internal fun restoreEntry(entry: AssistantEntry): AssistantEntry? = entry.takeIf {
        it.id == entryId && it.status == "active" && it.title == title && it.type in setOf("agenda", "task") && changedEntry(it) == it
    }?.copy(startAt = originalStart, endAt = originalEnd)
}

private fun Long.asScheduleTime() = Instant.ofEpochMilli(this).atOffset(ZoneOffset.UTC).toString()

internal fun personalReminderRun(
    profile: String, findingId: String, title: String, at: Instant, now: Instant,
): PersonalFabricRun {
    require(at.toEpochMilli() > now.toEpochMilli()) { "请选择之后的提醒时间" }
    val id = personalRunId(profile, findingId, "REMINDER", at.toString(), title)
    return PersonalFabricRun(id, profile, findingId, "REMINDER", title, at.toEpochMilli(),
        null, null, null, null, now.toEpochMilli())
}

internal fun personalRescheduleRun(
    profile: String, findingId: String, entry: AssistantEntry, start: Instant, end: Instant, now: Instant,
): PersonalFabricRun {
    require(entry.status == "active" && entry.type in setOf("agenda", "task") &&
        start.toEpochMilli() > now.toEpochMilli() && end > start) { "请选择尚未完成的本机计划和有效时段" }
    val id = personalRunId(profile, findingId, "RESCHEDULE", entry.id, entry.startAt.orEmpty(),
        entry.endAt.orEmpty(), start.toString(), end.toString())
    return PersonalFabricRun(id, profile, findingId, "RESCHEDULE", entry.title, start.toEpochMilli(),
        end.toEpochMilli(), entry.id, entry.startAt, entry.endAt, now.toEpochMilli())
}

internal fun personalBridgeRun(profile: String, eventId: String, requestId: String, filename: String, now: Instant) =
    PersonalFabricRun(requestId, profile, eventId, "BRIDGE_PREVIEW", filename, now.toEpochMilli(), null,
        null, null, null, now.toEpochMilli(), "BRIDGE_QUEUED", now.toEpochMilli())

internal fun PersonalFabricRun.bridgeProgress(taskId: String, status: BridgeStatus, at: Instant): PersonalFabricRun =
    if (phase == FabricActionPhase.VERIFIED || phase == FabricActionPhase.CANCELLED) this else copy(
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
        AND findingId IN (:findings) AND status IN ('WAITING_APPROVAL', 'AUTHORIZED', 'SCHEDULED', 'PERMISSION_REQUIRED')""")
    suspend fun invalidate(profile: String, findings: List<String>)

    @Query("""UPDATE fabric_personal_runs SET status = :status WHERE profile = :profile
        AND findingId = :findingId AND status IN ('WAITING_APPROVAL', 'PERMISSION_REQUIRED')""")
    suspend fun closeUnapproved(profile: String, findingId: String, status: String)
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
    private val workManager get() = WorkManager.getInstance(app)

    fun runs(profile: String) = dao.observe(profile)

    suspend fun proposeReminder(profile: String, findingId: String, title: String, at: Instant): PersonalFabricRun =
        propose(personalReminderRun(profile, findingId, title.trim(), at, Instant.now()))

    suspend fun proposeReschedule(
        profile: String, findingId: String, entry: AssistantEntry, start: Instant, end: Instant,
    ): PersonalFabricRun = propose(personalRescheduleRun(profile, findingId, entry, start, end, Instant.now()))

    private suspend fun propose(run: PersonalFabricRun): PersonalFabricRun = database.withTransaction {
        require(isActiveProfile(run.profile) && planBlock(run, approving = true) == null) {
            "方案依据已有变化，请刷新后重新核对"
        }
        personalCapability(app, run)
        dao.add(run)
        requireNotNull(dao.find(run.id))
    }

    suspend fun approve(run: PersonalFabricRun) = execution.withLock {
        val authorized = database.withTransaction {
            val current = dao.find(run.id)?.takeIf { it.profile == run.profile && it.canApprove }
                ?: return@withTransaction null
            if (!isActiveProfile(current.profile)) return@withTransaction null
            val block = planBlock(current, approving = true)
            val now = System.currentTimeMillis()
            val phase = current.approvalPhase(now, block)
            if (phase != FabricActionPhase.AUTHORIZED) {
                dao.save(current.copy(status = phase.name))
                return@withTransaction null
            }
            when (personalCapability(app, current)) {
                "local.life.reminder@1" -> {
                    if (!notificationAllowed()) {
                        dao.save(current.copy(status = "PERMISSION_REQUIRED", approvedAt = null))
                        return@withTransaction null
                    }
                    current.copy(status = FabricActionPhase.AUTHORIZED.name, approvedAt = now).also { dao.save(it) }
                }
                "local.life.reschedule@1" -> {
                    val entry = current.entryId?.let { assistant.find(it) }?.takeIf { it.profile == assistantEntryProfile(current.profile) }
                    if (entry == null || !current.matchesOriginal(entry)) {
                        dao.save(current.copy(status = FabricActionPhase.PLAN_CHANGED.name))
                    } else {
                        assistant.save(current.changedEntry(entry))
                        dao.save(current.copy(status = FabricActionPhase.VERIFIED.name, approvedAt = now, receiptAt = now))
                    }
                    null
                }
                else -> error("不支持的私人审批动作")
            }
        }
        if (authorized != null) enqueue(authorized)
    }

    suspend fun resume(profile: String) = execution.withLock {
        if (!isActiveProfile(profile)) return@withLock
        val pending = database.withTransaction {
            dao.list(profile).filter { run ->
                when {
                    run.effect == "BRIDGE_PREVIEW" -> false
                    run.phase == FabricActionPhase.DISPATCHED -> {
                        reconcile(run)
                        false
                    }
                    run.canApprove && System.currentTimeMillis() >= run.approvalDeadline -> {
                        dao.save(run.copy(status = FabricActionPhase.EXPIRED.name))
                        false
                    }
                    run.phase in scheduledPhases -> {
                        val phase = dispatchPhase(run)
                        if (phase in setOf(FabricActionPhase.SCHEDULED, FabricActionPhase.DISPATCHED)) true
                        else {
                            dao.save(run.copy(status = phase.name))
                            false
                        }
                    }
                    else -> false
                }
            }
        }
        pending.forEach { enqueue(it) }
    }

    suspend fun cancel(run: PersonalFabricRun) = execution.withLock {
        val cancelled = database.withTransaction {
            val current = dao.find(run.id)?.takeIf { it.profile == run.profile } ?: return@withTransaction false
            if (!isActiveProfile(current.profile)) return@withTransaction false
            val phase = if (current.canUndo) {
                val restored = current.entryId?.let { assistant.find(it) }
                    ?.takeIf { it.profile == assistantEntryProfile(current.profile) }?.let(current::restoreEntry)
                if (restored == null) {
                    dao.save(current.copy(status = FabricActionPhase.PLAN_CHANGED.name))
                    return@withTransaction false
                }
                assistant.save(restored)
                FabricActionPhase.REVERTED
            } else {
                if (!current.canCancel) return@withTransaction false
                FabricActionPhase.CANCELLED
            }
            dao.save(current.copy(status = phase.name))
            true
        }
        if (cancelled && run.effect == "REMINDER") clearWork(run.id)
    }

    suspend fun purge(profile: String) = execution.withLock {
        val runs = database.withTransaction {
            val current = dao.list(profile)
            dao.purge(profile)
            current
        }
        runs.filter { it.effect == "REMINDER" }.forEach { clearWork(it.id) }
    }

    private suspend fun enqueue(run: PersonalFabricRun) {
        val delay = (run.targetAt - System.currentTimeMillis()).coerceAtLeast(0)
        val request = OneTimeWorkRequestBuilder<PersonalFabricReminderWorker>()
            .setInitialDelay(delay, TimeUnit.MILLISECONDS).setInputData(workDataOf("run" to run.id)).build()
        val phase = try {
            workManager.enqueueUniqueWork("fabric-personal-${run.id}", ExistingWorkPolicy.KEEP, request).await()
            FabricActionPhase.SCHEDULED
        } catch (_: IllegalStateException) {
            FabricActionPhase.FAILED
        }
        database.withTransaction {
            val current = dao.find(run.id) ?: return@withTransaction
            if (current.phase in scheduledPhases) dao.save(current.copy(status = phase.name))
        }
    }

    private fun clearWork(id: String) {
        workManager.cancelUniqueWork("fabric-personal-$id")
        notifications.cancel(id, 0)
    }

    private fun isActiveProfile(profile: String) = lifeTwinProfile(sync.sessions.load()) == profile

    private suspend fun planBlock(run: PersonalFabricRun, approving: Boolean) =
        sync.lifeTwin(run.profile).fabricPlanBlock(run.findingId, approving)

    private fun notificationAllowed() = notifications.areNotificationsEnabled() &&
        notifications.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    private suspend fun dispatchPhase(run: PersonalFabricRun): FabricActionPhase {
        val block = planBlock(run, approving = false)
        return run.reminderDispatchPhase(System.currentTimeMillis(), block, notificationAllowed())
    }

    private suspend fun reconcile(run: PersonalFabricRun) {
        val observed = notifications.activeNotifications.firstOrNull { it.tag == run.id && it.id == 0 }
        dao.save(run.reconcileReminder(observed?.postTime))
    }

    internal suspend fun postReminder(id: String): Boolean = execution.withLock {
        val phase = database.withTransaction {
            val run = dao.find(id)?.takeIf { it.effect == "REMINDER" && isActiveProfile(it.profile) }
                ?: return@withTransaction null
            if (run.phase == FabricActionPhase.DISPATCHED) {
                reconcile(run)
                return@withTransaction null
            }
            if (run.phase !in scheduledPhases) return@withTransaction null
            dispatchPhase(run).also { result ->
                dao.save(run.copy(status = result.name))
            }
        }
        if (phase != FabricActionPhase.DISPATCHED) return@withLock phase != FabricActionPhase.SCHEDULED
        database.withTransaction {
            val run = dao.find(id)?.takeIf { it.phase == FabricActionPhase.DISPATCHED } ?: return@withTransaction true
            val currentPhase = if (isActiveProfile(run.profile)) dispatchPhase(run) else FabricActionPhase.CANCELLED
            if (currentPhase != FabricActionPhase.DISPATCHED) {
                dao.save(run.copy(status = currentPhase.name))
                return@withTransaction currentPhase != FabricActionPhase.SCHEDULED
            }
            val completed = try {
                notifications.createNotificationChannel(NotificationChannel(CHANNEL, "生活孪生提醒", NotificationManager.IMPORTANCE_DEFAULT))
                val notice = Notification.Builder(app, CHANNEL).setSmallIcon(R.drawable.ic_launcher)
                    .setContentTitle("生活孪生提醒").setContentText(run.title).setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setOnlyAlertOnce(true).setAutoCancel(true).build()
                notifications.notify(id, 0, notice)
                run.copy(status = FabricActionPhase.ACKNOWLEDGED.name, receiptAt = System.currentTimeMillis())
            } catch (_: SecurityException) {
                run.copy(status = FabricActionPhase.FAILED.name)
            }
            dao.save(completed)
            true
        }
    }

    companion object {
        private const val CHANNEL = "fabric.personal.reminders"
        private val execution = Mutex()
        private val scheduledPhases = setOf(FabricActionPhase.AUTHORIZED, FabricActionPhase.SCHEDULED)
    }
}

class PersonalFabricReminderWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val id = inputData.getString("run") ?: return Result.failure()
        return if (PersonalFabric(applicationContext).postReminder(id)) Result.success() else Result.retry()
    }
}
