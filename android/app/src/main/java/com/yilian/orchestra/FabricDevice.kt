package com.yilian.orchestra

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal const val FABRIC_REMINDER_CAPABILITY = "local.notice.remind@1"
internal const val FABRIC_EVALUATION_CAPABILITY = "local.schedule.evaluate@1"
internal const val FABRIC_REMINDER_CHANNEL = "fabric.departure"

internal fun fabricDeviceCapabilities(enableReminders: Boolean, systemNotificationsAllowed: Boolean): List<String> =
    if (enableReminders && systemNotificationsAllowed) listOf(FABRIC_EVALUATION_CAPABILITY, FABRIC_REMINDER_CAPABILITY)
    else listOf(FABRIC_EVALUATION_CAPABILITY)

internal fun fabricReceiptLabel(kind: String): String? = when (kind) {
    "SYSTEM_ACCEPTED" -> "系统已接收通知"
    "USER_REPORTED" -> "用户报告"
    "INTERNAL_CONFIRMATION" -> "内部确认"
    "DEVICE_OBSERVED" -> "设备观测"
    else -> null
}

internal fun fabricProvenanceLabel(provenance: String): String? = when (provenance) {
    "LEGACY_TEMPLATE_FIELDS" -> "历史运行包含旧模板预设内容，相关结果待核验。"
    "RETIRED_ROUTE_ESTIMATE" -> "历史运行使用已停用的路线估算，相关结果待核验。"
    else -> null
}

@Entity(tableName = "fabric_device_journal")
data class DeviceResult(
    @PrimaryKey val id: String,
    val profile: String,
    val dispatch: String,
    val output: String,
    val observedAt: String,
    val status: String = "pending",
)

@Entity(tableName = "fabric_local_schedule")
data class LocalAgenda(
    @PrimaryKey val id: String,
    val title: String,
    val startAt: String,
    val endAt: String,
)

@Dao
interface FabricDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun save(result: DeviceResult)

    @Query("SELECT * FROM fabric_device_journal WHERE profile = :profile AND status = 'pending'")
    suspend fun waiting(profile: String): List<DeviceResult>

    @Query("SELECT * FROM fabric_device_journal WHERE profile = :profile")
    fun results(profile: String): Flow<List<DeviceResult>>

    @Query("UPDATE fabric_device_journal SET status = :status WHERE id = :id")
    suspend fun mark(id: String, status: String)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun saveAgenda(item: LocalAgenda)

    @Query("SELECT * FROM fabric_local_schedule ORDER BY startAt")
    fun agenda(): Flow<List<LocalAgenda>>
}

internal class FabricDevice(private val context: Context) {
    private val app = context.applicationContext
    private val sync = OrchestraSync.get(app)
    private val api = sync.remote
    private val prefs = app.getSharedPreferences("fabric-device", Context.MODE_PRIVATE)
    internal val dao = sync.fabricDao

    fun deviceId(session: Session): String? = prefs.getString(sync.profile(session), null)

    fun remindersGranted(session: Session): Boolean = prefs.getBoolean("notice.${sync.profile(session)}", false)

    fun remindersAllowedBySystem(): Boolean = app.getSystemService(NotificationManager::class.java).let {
        it.areNotificationsEnabled() && it.getNotificationChannel(FABRIC_REMINDER_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    suspend fun bind(session: Session, enableReminders: Boolean = false) {
        val installation = prefs.getString("installation", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("installation", it).apply()
        }
        val id = deviceId(session) ?: stable(installation, sync.profile(session))
        val capabilities = fabricDeviceCapabilities(enableReminders, remindersAllowedBySystem())
        val reminderGrant = FABRIC_REMINDER_CAPABILITY in capabilities
        check(!enableReminders || reminderGrant) { "在系统设置中开启万象序的通知和出发提醒，然后重新授权。" }
        api.fabricPost(session, "/devices", json("device_id" to id,
            "capabilities" to JSONArray(capabilities), "notification_permission" to reminderGrant), UUID.randomUUID().toString())
        prefs.edit().putString(sync.profile(session), id).putBoolean("notice.${sync.profile(session)}", reminderGrant).apply()
    }

    suspend fun revoke(session: Session) {
        val id = deviceId(session) ?: return
        api.fabricPost(session, "/permissions/revoke",
            json("grant_id" to id, "scope_revision" to 1), UUID.randomUUID().toString())
        prefs.edit().remove(sync.profile(session)).remove("notice.${sync.profile(session)}").apply()
    }

    suspend fun inbox(session: Session): List<JSONObject> {
        val id = deviceId(session) ?: return emptyList()
        val response = JSONObject(api.fabricGet(session, "/devices/$id/dispatches"))
        val rows = response.getJSONArray("dispatches")
        return List(rows.length()) { rows.getJSONObject(it) }
    }

    suspend fun runs(session: Session): List<JSONObject> {
        val data = JSONArray(api.fabricGet(session, "/workflow-runs"))
        return List(data.length()) { data.getJSONObject(it) }
    }

    suspend fun definitions(session: Session): List<JSONObject> {
        val data = JSONArray(api.fabricGet(session, "/workflow-definitions"))
        return List(data.length()) { data.getJSONObject(it) }
    }

    suspend fun vote(session: Session, run: JSONObject, node: JSONObject, decision: String) {
        val approval = node.getString("approval_id")
        val path = "/workflow-runs/${run.getString("run_id")}/approvals/$approval/votes"
        api.fabricPost(session, path, json("expected_revision" to run.getInt("run_revision"),
            "effect_digest" to node.getString("effect_digest"), "decision" to decision), UUID.randomUUID().toString())
    }

    suspend fun evaluateManually(session: Session, run: JSONObject, node: JSONObject, available: Boolean) {
        val path = "/workflow-runs/${run.getString("run_id")}/evaluations/${node.getString("node_id")}"
        api.fabricPost(session, path, json("expected_revision" to run.getInt("run_revision"),
            "acceptable" to available), UUID.randomUUID().toString())
    }

    suspend fun postReminder(session: Session, key: String) {
        check(remindersGranted(session) && remindersAllowedBySystem()) { "请先开启系统通知并授权此设备。" }
        val dispatch = inbox(session).firstOrNull {
            it.getString("dispatch_id") == key && it.getString("capability") == FABRIC_REMINDER_CAPABILITY
        } ?: error("此派发已失效或没有执行权限。")
        val notifications = app.getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(FABRIC_REMINDER_CHANNEL, "出发提醒", NotificationManager.IMPORTANCE_DEFAULT))
        check(remindersAllowedBySystem()) { "请先在系统设置中开启应用通知和出发提醒。" }
        val notice = Notification.Builder(app, FABRIC_REMINDER_CHANNEL).setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("忆涟·万象序").setContentText(dispatch.getJSONObject("args").getString("message")).setAutoCancel(true).build()
        notifications.notify(key.hashCode(), notice)
        submit(session, dispatch, json("receipt_ref" to key), "SYSTEM_ACCEPTED")
    }

    suspend fun submit(session: Session, dispatch: JSONObject, output: JSONObject, evidenceKind: String) {
        val localDispatch = JSONObject(dispatch.toString()).put("local_evidence_kind", evidenceKind)
        val work = DeviceResult(dispatch.getString("dispatch_id"), sync.profile(session), localDispatch.toString(), output.toString(),
            apiTime(OffsetDateTime.now()))
        dao.save(work)
        schedule(sync.profile(session))
        flush(session)
    }

    fun schedule(profile: String) {
        val network = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        val task = OneTimeWorkRequestBuilder<FabricReceiptWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkRequest(network, NetworkType.CONNECTED).build())
            .setInputData(workDataOf("profile" to profile))
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork("fabric-receipts-$profile", ExistingWorkPolicy.APPEND_OR_REPLACE, task)
    }

    suspend fun resume(session: Session) {
        val profile = sync.profile(session)
        if (dao.waiting(profile).isNotEmpty()) schedule(profile)
    }

    suspend fun flush(session: Session): Boolean = lock.withLock {
        for (row in dao.waiting(sync.profile(session))) {
            when (deliverPending { send(session, row) }) {
                is Delivery.Applied -> dao.mark(row.id, "sent")
                is Delivery.Rejected -> dao.mark(row.id, "rejected")
                Delivery.Deferred -> return@withLock false
            }
        }
        true
    }

    private suspend fun send(session: Session, row: DeviceResult) {
        val source = JSONObject(row.dispatch)
        val evidenceKind = source.optString("local_evidence_kind", "DEVICE_OBSERVED")
        val path = "/devices/${source.getString("device_id")}/dispatches/${row.id}"
        val fields = listOf("protocol_version", "run_id", "dispatch_id", "device_id", "graph_revision",
            "node_id", "node_epoch", "attempt", "execution_key")
        fun message(kind: String, tag: String) = JSONObject().apply {
            fields.forEach { put(it, source.get(it)) }
            put("message_id", stable(row.id, tag))
            put("kind", kind)
        }
        val ack = message("ack", "ack").put("accepted_at", row.observedAt)
        api.fabricPost(session, "$path/ack", ack, stable(row.id, "ack"))
        val evidence = stable(row.id, "evidence")
        api.fabricPost(session, "$path/evidence", json(
            "run_id" to source.getString("run_id"), "id" to evidence,
            "execution_key" to source.getString("execution_key"), "kind" to evidenceKind,
            "summary" to json("operation" to source.getString("capability")), "observed_at" to row.observedAt,
        ), evidence)
        val result = message("result", "result").put("finished_at", row.observedAt).put("status", "succeeded")
            .put("outputs", JSONObject(row.output)).put("evidence_refs", JSONArray(listOf(evidence)))
        api.fabricPost(session, "$path/result", result, stable(row.id, "result"))
    }

    private fun stable(id: String, tag: String) =
        UUID.nameUUIDFromBytes("$id:$tag".toByteArray(Charsets.UTF_8)).toString()

    companion object { private val lock = Mutex() }
}

class FabricReceiptWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val sync = OrchestraSync.get(applicationContext)
        val session = sync.sessions.load() ?: return Result.success()
        if (sync.profile(session) != inputData.getString("profile")) return Result.success()
        if (!sync.workerAllows(session)) return Result.success()
        return try {
            if (FabricDevice(applicationContext).flush(session)) Result.success() else Result.retry()
        } catch (_: AccountAccessError) {
            Result.success()
        }
    }
}
