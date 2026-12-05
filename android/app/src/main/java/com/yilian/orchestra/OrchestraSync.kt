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
import java.util.UUID
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

internal class OrchestraSync private constructor(private val context: Context) {
    private val endpoint = BuildConfig.API_URL.trimEnd('/')
    private val db = PrivateDatabase.open(context)
    private val dao = db.syncDao()
    private val lock = Mutex()
    private val remote = GoalApi(endpoint)
    val privateDao = db.privateDao()
    val fabricDao = db.fabricDao()
    val assistantDao = db.assistantDao()
    val sessions = SessionStore(context, endpoint)

    fun profile(session: Session) = "$endpoint/${session.userId}"

    fun goals(session: Session) =
        dao.snapshots(profile(session)).map { rows -> rows.map { parseGoal(JSONObject(it.payload)) } }

    fun commands(session: Session) = dao.commands(profile(session))

    suspend fun startSession(name: String): Session = remote.createSession(name).also(sessions::save)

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
        if (dao.waiting(profile(session)).isNotEmpty()) schedule(session)
    }

    suspend fun flush(session: Session): Boolean = lock.withLock {
        for (command in dao.waiting(profile(session))) {
            if (deliver(session, command) == Delivery.Deferred) return@withLock false
        }
        true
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
        return if (sync.flush(session)) Result.success() else Result.retry()
    }
}
