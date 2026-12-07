package com.yilian.orchestra

import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.room.withTransaction
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class OrchestraSync private constructor(private val context: Context) {
    private val endpoint = BuildConfig.API_URL.trimEnd('/')
    private val db = PrivateDatabase.open(context)
    internal val privateDatabase get() = db
    private val dao = db.syncDao()
    private val lock = Mutex()
    private val bridgeLock = Mutex()
    private val renewal = Mutex()
    val sessions = SessionStore(context, endpoint)
    val remote = GoalApi(endpoint, ::credential, sessions::expire)
    private val bridge = TaskBridgeApi(remote)
    val privateDao = db.privateDao()
    val fabricDao = db.fabricDao()
    val assistantDao = db.assistantDao()
    private val personalRuns = db.personalFabricDao()

    suspend fun allowTrial(): Boolean = try {
        remote.allowTrial()
    } catch (error: ApiException) {
        if (error.status == 404) true else throw error
    }

    suspend fun workerAllows(session: Session): Boolean = session.isAccount || try {
        allowTrial()
    } catch (_: java.io.IOException) {
        true
    }

    private suspend fun credential(expected: Session): Session = renewal.withLock {
        val current = sessions.load() ?: throw SessionExpired()
        if (current.userId != expected.userId || current.sessionId != expected.sessionId) throw SessionExpired()
        val now = Instant.now()
        val expires = current.expiresAt ?: return@withLock current
        if (expires.isAfter(now.plusSeconds(60))) return@withLock current
        if (current.refreshExpiresAt?.isAfter(now) != true || current.refreshToken == null) {
            sessions.expire(current)
            throw SessionExpired()
        }
        withContext(NonCancellable) {
            val renewed = try {
                remote.renew(current.refreshToken)
            } catch (error: ApiException) {
                if (error.status != 401) throw error
                sessions.expire(current)
                throw SessionExpired()
            }
            if (!sessions.replace(current, renewed)) throw SessionExpired()
            renewed
        }
    }

    fun profile(session: Session) = "$endpoint/${session.userId}"

    fun lifeTwin(profile: String, session: Session? = null): LifeTwinStore =
        LifeTwinStore(db, profile, session?.let { active -> { PersonalModelStore(context, this.profile(active)).load() } },
            requestAnalysis = { LifeAnalysisCoordinator.request(context, profile) })

    fun goals(session: Session) =
        dao.snapshots(profile(session)).map { rows -> rows.map { parseGoal(JSONObject(it.payload)) } }

    fun commands(session: Session) = dao.commands(profile(session))

    private fun bridgeProfile(session: Session) = "${profile(session)}/taskbridge"

    private fun bridgeDevicesProfile(session: Session) = "${bridgeProfile(session)}/devices"

    fun bridgeCommands(session: Session) = dao.commands(bridgeProfile(session))

    fun bridgeTasks(session: Session) = dao.snapshots(bridgeProfile(session)).map { rows ->
        rows.map { JSONObject(it.payload).toTask() }.sortedByDescending(BridgeTask::createdAt)
    }

    fun bridgeDevices(session: Session) = dao.snapshots(bridgeDevicesProfile(session)).map { rows ->
        rows.map { JSONObject(it.payload).toBridgeDevice() }.sortedBy(BridgeDevice::name)
    }

    suspend fun refreshBridge(session: Session) = bridgeLock.withLock {
        val devices = bridge.devices(session)
        val tasks = bridge.tasks(session)
        db.withTransaction {
            val deviceProfile = bridgeDevicesProfile(session)
            dao.clearSnapshots(deviceProfile)
            dao.saveSnapshots(devices.map { SharedSnapshot(deviceProfile, it.id, it.document.toString()) })
            val taskProfile = bridgeProfile(session)
            dao.clearSnapshots(taskProfile)
            dao.saveSnapshots(tasks.map { SharedSnapshot(taskProfile, it.id, it.document.toString()) })
            val byId = tasks.associateBy(BridgeTask::id)
            personalRuns.bridgeRuns(lifeTwinProfile(session)).forEach { run ->
                byId[run.entryId]?.let { updatePersonalBridge(run, it) }
            }
        }
    }

    suspend fun cacheBridgeTask(session: Session, task: BridgeTask) = bridgeLock.withLock {
        db.withTransaction {
            saveBridgeTask(bridgeProfile(session), task)
            personalRuns.bridgeRuns(lifeTwinProfile(session)).filter { it.entryId == task.id }
                .forEach { updatePersonalBridge(it, task) }
        }
    }

    private suspend fun saveBridgeTask(owner: String, task: BridgeTask) {
        val existing = dao.snapshot(owner, task.id)?.let { JSONObject(it.payload).toTask() }
        if (existing == null || existing.revision <= task.revision) {
            dao.saveSnapshot(SharedSnapshot(owner, task.id, task.document.toString()))
        }
    }

    suspend fun queueBridgeLookup(session: Session, deviceId: String, clue: BlendClue, lifeEventId: String? = null) {
        val requestId = UUID.randomUUID().toString()
        val command = PendingCommand(
            id = requestId,
            profile = bridgeProfile(session),
            scope = "lookup/$requestId",
            label = clue.filename,
            path = "/taskbridge/tasks",
            payload = json("device_id" to deviceId, "filename" to clue.filename,
                "size_bytes" to (clue.size ?: JSONObject.NULL), "request_id" to requestId).toString(),
            goalId = lifeEventId,
            createdAt = System.currentTimeMillis(),
        )
        db.withTransaction {
            if (lifeEventId != null) {
                val owner = lifeTwinProfile(session)
                val event = db.lifeTwinDao().event(owner, lifeEventId)?.payload?.let(::JSONObject)
                require(event?.optString("label") == clue.filename) { "工程线索已更新，请在生活记录中重新核对" }
                val run = personalBridgeRun(owner, lifeEventId, requestId, clue.filename, Instant.now())
                check(personalCapability(context, run) == "local.life.bridge.lookup@1")
                personalRuns.add(run)
            }
            dao.enqueue(command)
        }
        schedule(session)
    }

    suspend fun removeBridgeLookup(session: Session, id: String) = bridgeLock.withLock {
        db.withTransaction {
            dao.removeCommand(id, bridgeProfile(session))
            personalRuns.find(id)?.takeIf { it.entryId == null && it.profile == lifeTwinProfile(session) }
                ?.let { personalRuns.save(it.copy(status = "BRIDGE_CANCELLED")) }
        }
    }

    private suspend fun updatePersonalBridge(run: PersonalFabricRun, task: BridgeTask) {
        personalRuns.save(run.bridgeProgress(task.id, task.status, OffsetDateTime.parse(task.updatedAt).toInstant()))
    }

    suspend fun startSession(name: String): Session {
        if (!allowTrial()) throw SignInRequired()
        return remote.createSession(name).also(sessions::save)
    }

    suspend fun refresh(session: Session, goalId: String?) = lock.withLock {
        val owner = profile(session)
        if (goalId == null) {
            val rows = remote.snapshots(session).map { snapshot(owner, it, parseGoal(it)) }
            db.withTransaction {
                dao.clearSnapshots(owner)
                dao.saveSnapshots(rows)
            }
        } else {
            cacheGoal(session, goalId)
        }
    }

    suspend fun discardFailure(session: Session, id: String) = dao.discardFailure(id, profile(session))

    suspend fun submit(
        session: Session,
        scope: String,
        label: String,
        path: String,
        payload: JSONObject,
        goalId: String? = null,
        draftId: String? = null,
    ): Delivery<Goal> = lock.withLock {
        val command = PendingCommand(
            id = UUID.randomUUID().toString(),
            profile = profile(session),
            scope = scope,
            label = label,
            path = path,
            payload = payload.toString(),
            goalId = goalId,
            draftId = draftId,
            createdAt = System.currentTimeMillis(),
        )
        if (dao.enqueue(command) == -1L) {
            return@withLock Delivery.Rejected(409, "该目标已有一条待处理记录，请先查看同步状态。")
        }
        schedule(session)
        deliver(session, command)
    }

    suspend fun resume(session: Session) {
        if (dao.waiting(profile(session)).isNotEmpty() || dao.waiting(bridgeProfile(session)).isNotEmpty()) schedule(session)
        FabricDevice(context).resume(session)
    }

    suspend fun flush(session: Session): Boolean {
        val goalsSynced = lock.withLock {
            dao.waiting(profile(session)).all { deliver(session, it) != Delivery.Deferred }
        }
        val bridgeSynced = bridgeLock.withLock {
            for (command in dao.waiting(bridgeProfile(session))) {
                if (sessions.load()?.userId != session.userId) return@withLock true
                if (deliverBridge(session, command) == Delivery.Deferred) return@withLock false
            }
            true
        }
        return goalsSynced && bridgeSynced
    }

    private suspend fun deliverBridge(session: Session, command: PendingCommand): Delivery<BridgeTask> {
        val sourceChanged = db.withTransaction {
            val run = personalRuns.find(command.id)
            val eventId = command.goalId ?: run?.findingId ?: return@withTransaction false
            val event = db.lifeTwinDao().event(lifeTwinProfile(session), eventId)?.payload?.let(::JSONObject)
            if (run?.entryId != null || event?.optString("label") == command.label) return@withTransaction false
            dao.complete(command.id)
            if (run != null) personalRuns.save(run.copy(status = "BRIDGE_CANCELLED"))
            true
        }
        if (sourceChanged) return Delivery.Rejected(409, "关联的生活记录已变更")
        return when (val result = deliverPending { remote.deliver(session, command).toTask() }) {
            is Delivery.Applied -> {
                val task = result.value
                db.withTransaction {
                    saveBridgeTask(command.profile, task)
                    personalRuns.find(command.id)?.let { updatePersonalBridge(it, task) }
                    dao.complete(command.id)
                }
                result
            }
            is Delivery.Rejected -> {
                db.withTransaction {
                    dao.reject(command.id, result.detail.ifBlank { "查找请求未获受理（${result.status}）。" })
                    personalRuns.find(command.id)?.let { personalRuns.save(it.copy(status = "BRIDGE_FAILED")) }
                }
                result
            }
            Delivery.Deferred -> result
        }
    }

    private suspend fun deliver(session: Session, command: PendingCommand): Delivery<Goal> {
        return when (val result = deliverPending {
            val payload = remote.deliver(session, command)
            parseGoal(payload) to payload
        }) {
            is Delivery.Applied -> {
                val (goal, payload) = result.value
                val committedGoal = db.withTransaction {
                    val previous = dao.snapshot(command.profile, goal.id)?.let { parseGoal(JSONObject(it.payload)) }
                    val newest = if (previous != null && previous.revision > goal.revision) previous else goal
                    if (newest == goal) dao.saveSnapshot(snapshot(command.profile, payload, goal))
                    command.draftId?.let { privateDao.linkSharedGoal(it, goal.id) }
                    dao.complete(command.id)
                    newest
                }
                Delivery.Applied(committedGoal)
            }
            is Delivery.Rejected -> {
                val message = if (result.status == 409 && command.goalId != null && !command.path.endsWith("/join")) {
                    refreshGoalConflict(result.detail.ifBlank { "目标状态已变化" }) { cacheGoal(session, command.goalId) }
                } else {
                    result.detail.ifBlank { "协作服务拒绝了此操作（${result.status}）。" }
                }
                dao.reject(command.id, message)
                Delivery.Rejected(result.status, message)
            }
            Delivery.Deferred -> Delivery.Deferred
        }
    }

    private suspend fun cacheGoal(session: Session, id: String) {
        val response = remote.snapshot(session, id)
        dao.saveSnapshot(snapshot(profile(session), response, parseGoal(response)))
    }

    private fun snapshot(profile: String, response: JSONObject, goal: Goal) =
        SharedSnapshot(profile, goal.id, response.toString())

    private fun schedule(session: Session) {
        val profile = profile(session)
        val network = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        val request = OneTimeWorkRequestBuilder<OutboxWorker>()
            .setInputData(workDataOf("profile" to profile))
            .setConstraints(Constraints.Builder().setRequiredNetworkRequest(network, NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork("orchestra-outbox-$profile", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    companion object {
        @Volatile private var instance: OrchestraSync? = null

        fun get(context: Context): OrchestraSync = instance ?: synchronized(this) {
            instance ?: OrchestraSync(context.applicationContext).also { instance = it }
        }
    }
}

class OutboxWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val sync = OrchestraSync.get(applicationContext)
        val session = sync.sessions.load() ?: return Result.success()
        if (sync.profile(session) != inputData.getString("profile")) return Result.success()
        if (!sync.workerAllows(session)) return Result.success()
        return try {
            if (sync.flush(session)) Result.success() else Result.retry()
        } catch (_: AccountAccessError) {
            Result.success()
        }
    }
}
