package com.yilian.orchestra

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import androidx.room.withTransaction
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

@Entity(tableName = "obligation_revisions", primaryKeys = ["obligationId", "revision"], foreignKeys = [
    ForeignKey(entity = AssistantEntry::class, parentColumns = ["id"], childColumns = ["obligationId"], onDelete = ForeignKey.CASCADE),
])
internal data class ObligationRevision(
    val obligationId: String, val revision: Int, val changedAt: Long, val origin: String,
    val evidenceId: String?, val before: String, val after: String,
)

@Entity(tableName = "obligation_workspaces", foreignKeys = [
    ForeignKey(entity = AssistantEntry::class, parentColumns = ["id"], childColumns = ["obligationId"], onDelete = ForeignKey.CASCADE),
])
internal data class ObligationWorkspaceRow(@PrimaryKey val obligationId: String, val payload: String)

@Entity(tableName = "obligation_proofs", indices = [Index("obligationId")], foreignKeys = [
    ForeignKey(entity = AssistantEntry::class, parentColumns = ["id"], childColumns = ["obligationId"], onDelete = ForeignKey.CASCADE),
])
internal data class ObligationProof(
    @PrimaryKey val id: String, val obligationId: String, val label: String, val digest: String?,
    val source: String, val recordedAt: Long, val entryStatus: String,
)

@Dao
internal interface ObligationDao {
    @Query("SELECT * FROM obligation_revisions WHERE obligationId = :id ORDER BY revision DESC")
    fun revisions(id: String): Flow<List<ObligationRevision>>
    @Query("SELECT * FROM obligation_revisions WHERE obligationId = :id ORDER BY revision DESC LIMIT 1")
    suspend fun latest(id: String): ObligationRevision?
    @Insert suspend fun addRevision(item: ObligationRevision)
    @Query("SELECT * FROM obligation_workspaces WHERE obligationId = :id")
    fun workspace(id: String): Flow<ObligationWorkspaceRow?>
    @Query("SELECT * FROM obligation_workspaces WHERE obligationId = :id")
    suspend fun savedWorkspace(id: String): ObligationWorkspaceRow?
    @Query("SELECT w.* FROM obligation_workspaces w JOIN assistant_entries e ON e.id = w.obligationId WHERE e.profile = :profile")
    suspend fun workspaces(profile: String): List<ObligationWorkspaceRow>
    @Query("SELECT w.* FROM obligation_workspaces w JOIN assistant_entries e ON e.id = w.obligationId WHERE e.profile = :profile")
    fun observeWorkspaces(profile: String): Flow<List<ObligationWorkspaceRow>>
    @Upsert suspend fun saveWorkspace(item: ObligationWorkspaceRow)
    @Query("SELECT * FROM obligation_proofs WHERE obligationId = :id ORDER BY recordedAt DESC, id")
    fun proofs(id: String): Flow<List<ObligationProof>>
    @Insert suspend fun addProof(item: ObligationProof)
}

internal data class ObligationWorkspace(
    val steps: List<ObligationStep> = emptyList(), val earliestStart: Instant? = null, val arrival: Instant? = null,
    val preparationMinutes: Long = 0, val bufferMinutes: Long = 0, val priority: String = "normal",
    val route: ObligationRoute? = null, val routeRequired: Boolean = false,
    val availableResources: Set<String> = emptySet(),
    val interStepRoutes: List<ObligationRoute> = emptyList(),
)

internal data class Obligation(
    val entry: AssistantEntry, val events: List<DailyIntake>, val revisions: List<ObligationRevision>,
    val workspace: ObligationWorkspace, val proofs: List<ObligationProof>,
)

internal val obligationOpenStates = setOf("active", "preparing", "executing", "submitted", "unknown", "failed")

internal fun AssistantEntry.obligationSnapshot(): JSONObject = json(
    "title" to title, "status" to status, "details" to details, "deadline_at" to startAt.takeIf { type == "task" },
    "starts_at" to startAt.takeIf { type == "agenda" }, "ends_at" to endAt,
)

internal suspend fun ObligationDao.recordChange(
    before: AssistantEntry?, after: AssistantEntry, origin: String, now: Instant,
    evidence: DailyIntake? = null, fields: JSONObject? = null,
) {
    if (after.type !in setOf("task", "agenda")) return
    val last = latest(after.id)
    val previous = last?.let { JSONObject(it.after) } ?: before?.obligationSnapshot() ?: JSONObject()
    val current = JSONObject(previous.toString())
    val base = after.obligationSnapshot()
    for (name in listOf("title", "status", "details", "deadline_at", "starts_at", "ends_at")) {
        current.put(name, base.opt(name))
    }
    if (fields != null) for (name in listOf("location", "required_materials", "action", "submission_method",
        "assignee_scope", "deadline_precision", "day", "field_evidence")) {
        fields.opt(name)?.let { current.put(name, it) }
    }
    if (last != null && current.toString() == previous.toString() && evidence == null) return
    addRevision(ObligationRevision(after.id, (last?.revision ?: 0) + 1, now.toEpochMilli(), origin,
        evidence?.id, previous.toString(), current.toString()))
}

private fun ObligationRoute.encode() = json("minutes" to minutes, "mode" to mode, "fetched_at" to fetchedAt.toString(),
    "origin" to origin, "destination" to destination, "navigation" to navigation, "received_at" to receivedAt?.toString())

private fun JSONObject.decodeObligationRoute() = ObligationRoute(getLong("minutes"), getString("mode"),
    Instant.parse(getString("fetched_at")), getString("origin"), getString("destination"), optString("navigation"),
    dailyText("received_at")?.let(Instant::parse))

private fun ObligationWorkspace.encode(): String = json(
    "earliest" to earliestStart?.toString(), "arrival" to arrival?.toString(), "preparation" to preparationMinutes,
    "buffer" to bufferMinutes, "priority" to priority, "route_required" to routeRequired,
    "resources" to JSONArray(availableResources.sorted()),
    "route" to route?.encode(),
    "step_routes" to JSONArray(interStepRoutes.map(ObligationRoute::encode)),
    "steps" to JSONArray(steps.map { json("id" to it.id, "title" to it.title, "minutes" to it.minutes,
        "depends" to JSONArray(it.dependsOn.sorted()), "completed" to it.completed, "resource" to it.resource,
        "location" to it.location, "proof_ids" to JSONArray(it.proofIds.sorted())) }),
).toString()

private fun JSONArray.strings() = (0 until length()).map(::getString).toSet()

internal fun ObligationWorkspaceRow.decode(): ObligationWorkspace {
    val data = JSONObject(payload)
    val steps = data.getJSONArray("steps")
    val routes = data.optJSONArray("step_routes") ?: JSONArray()
    return ObligationWorkspace(
        steps = (0 until steps.length()).map { index ->
            val step = steps.getJSONObject(index)
            ObligationStep(step.getString("id"), step.getString("title"), step.getLong("minutes"),
                step.getJSONArray("depends").strings(), step.getBoolean("completed"), step.getString("resource"),
                step.getString("location"), step.optJSONArray("proof_ids")?.strings().orEmpty())
        },
        earliestStart = data.dailyText("earliest")?.let(Instant::parse), arrival = data.dailyText("arrival")?.let(Instant::parse),
        preparationMinutes = data.getLong("preparation"), bufferMinutes = data.getLong("buffer"), priority = data.getString("priority"),
        route = data.optJSONObject("route")?.decodeObligationRoute(),
        routeRequired = data.getBoolean("route_required"), availableResources = data.getJSONArray("resources").strings(),
        interStepRoutes = (0 until routes.length()).map { routes.getJSONObject(it).decodeObligationRoute() },
    )
}

internal class ObligationStore(context: Context) {
    private val app = context.applicationContext
    private val sync = OrchestraSync.get(app)
    private val db = sync.privateDatabase
    private val dao get() = db.obligationDao()
    private val daily = DailyStore(app)

    private suspend fun entry(profile: String, id: String): AssistantEntry {
        check(daily.currentProfile() == profile) { "档案已切换，请重新打开履约视图。" }
        return checkNotNull(sync.assistantDao.find(id)?.takeIf { it.profile == profile && it.type in setOf("task", "agenda") }) {
            "这项履约记录已移除。"
        }
    }

    fun observe(profile: String, entryId: String): Flow<Obligation?> = combine(
        sync.assistantDao.observe(profile, entryId), daily.dao.evidence(profile, entryId),
        dao.revisions(entryId), dao.workspace(entryId), dao.proofs(entryId),
    ) { entry, events, revisions, workspace, proofs ->
        entry?.takeIf { it.type in setOf("task", "agenda") }?.let {
            Obligation(it, events, revisions, workspace?.decode() ?: ObligationWorkspace(), proofs)
        }
    }

    private suspend fun checkWorkspace(profile: String, expected: Obligation, updated: ObligationWorkspace): AssistantEntry {
        val current = entry(profile, expected.entry.id)
        check(current == expected.entry && dao.latest(current.id)?.revision == expected.revisions.firstOrNull()?.revision &&
            (dao.savedWorkspace(current.id)?.decode() ?: ObligationWorkspace()) == expected.workspace) {
            "履约要求或计划已变化，请重新核对后保存。"
        }
        ObligationPlanner.graphIssue(updated.steps)?.let { error(it.message) }
        val files = dao.proofs(current.id).first().filter { it.source == "USER_FILE" }.mapTo(mutableSetOf()) { it.id }
        require(updated.steps.all { files.containsAll(it.proofIds) }) { "步骤关联的文件不在当前履约记录中。" }
        require(updated.preparationMinutes in 0..1_440 && updated.bufferMinutes in 0..1_440) { "请填入有效准备时间和缓冲时间。" }
        return current
    }

    suspend fun saveWorkspace(profile: String, expected: Obligation, updated: ObligationWorkspace) {
        val canceled = db.withTransaction {
            val current = checkWorkspace(profile, expected, updated)
            if (updated == expected.workspace) return@withTransaction emptyList()
            dao.saveWorkspace(ObligationWorkspaceRow(current.id, updated.encode()))
            daily.replacePlanReminders(current, emptyMap(), null, Instant.now())
        }
        canceled.forEach { AssistantReminder.update(app, it) }
    }

    suspend fun applyPlan(profile: String, expected: Obligation, updated: ObligationWorkspace): Int {
        val notifications = db.withTransaction {
            val current = checkWorkspace(profile, expected, updated)
            check(current.status in obligationActionableStates) { "当前履约状态无法应用行动提醒。" }
            val now = Instant.now()
            val result = plan(expected.copy(workspace = updated), sync.assistantDao.entries(profile).first(), now)
            check(result.feasible) { result.issues.firstOrNull()?.message ?: "计划暂不可行，请重新推演。" }
            val actions = if (result.latestDeparture != null) mapOf("prepare" to result.preparationAt, "depart" to result.latestDeparture)
                else mapOf("start" to result.placements.firstOrNull()?.start)
            val future = actions.mapNotNull { (role, time) -> time?.takeIf { it > now }?.let { role to it } }.toMap()
            check(future.isNotEmpty()) { "没有尚未到期的行动提醒，请调整时间后重新推演。" }
            val occupied = result.placements.map { it.start to it.end } + result.transfers.map { it.start to it.end }
            val travelStart = result.preparationAt ?: result.latestDeparture
            val travelEnd = result.estimatedArrival
            val slots = if (travelStart != null && travelEnd != null) occupied + (travelStart to travelEnd) else occupied
            val payload = JSONObject(updated.encode()).put("applied_slots", JSONArray(slots.map {
                json("start" to it.first.toString(), "end" to it.second.toString())
            }))
            dao.saveWorkspace(ObligationWorkspaceRow(current.id, payload.toString()))
            val saved = daily.replacePlanReminders(current, future, updated.route, now)
            dao.addProof(ObligationProof(UUID.randomUUID().toString(), current.id, "已保存 ${future.size} 项行动提醒",
                null, "INTERNAL_SCHEDULE", now.toEpochMilli(), current.status))
            saved
        }
        notifications.forEach { AssistantReminder.update(app, it) }
        return notifications.count { it.status == "active" }
    }

    internal suspend fun invalidateForAgenda(changed: AssistantEntry, now: Instant): List<AssistantEntry> {
        if (changed.type != "agenda" || changed.status !in obligationActionableStates) return emptyList()
        val start = changed.startAt?.let { OffsetDateTime.parse(it).toInstant() } ?: return emptyList()
        val end = changed.endAt?.let { OffsetDateTime.parse(it).toInstant() } ?: return emptyList()
        return dao.workspaces(changed.profile).flatMap { saved ->
            if (saved.obligationId == changed.id) return@flatMap emptyList()
            val payload = JSONObject(saved.payload)
            val slots = payload.optJSONArray("applied_slots") ?: return@flatMap emptyList()
            val overlaps = (0 until slots.length()).any { index ->
                val slot = slots.getJSONObject(index)
                val slotEnd = Instant.parse(slot.getString("end"))
                slotEnd > now && start < slotEnd && Instant.parse(slot.getString("start")) < end
            }
            if (!overlaps) return@flatMap emptyList()
            val affected = sync.assistantDao.find(saved.obligationId)?.takeIf { it.status in obligationActionableStates }
                ?: return@flatMap emptyList()
            payload.remove("applied_slots")
            dao.saveWorkspace(saved.copy(payload = payload.toString()))
            dao.addProof(ObligationProof(UUID.randomUUID().toString(), affected.id,
                "「${changed.title}」与已排程行动重叠。已撤销原行动提醒，请重新推演。",
                null, "INTERNAL_PLAN_INVALIDATED", now.toEpochMilli(), affected.status))
            daily.replacePlanReminders(affected, emptyMap(), null, now)
        }
    }

    fun plan(obligation: Obligation, agenda: List<AssistantEntry>, now: Instant = Instant.now()): ObligationPlanningResult {
        val input = obligation.workspace
        val entry = obligation.entry
        val busy = agenda.mapNotNull { item ->
            val start = item.startAt
            val end = item.endAt
            if (item.id == entry.id || item.type != "agenda" || item.status !in obligationOpenStates || start == null || end == null) null
            else ObligationBusy(item.id, item.title, OffsetDateTime.parse(start).toInstant(), OffsetDateTime.parse(end).toInstant())
        }
        val confirmed = entry.startAt?.let { OffsetDateTime.parse(it).toInstant() }
        val arrival = input.arrival ?: confirmed.takeIf { entry.type == "agenda" }
        val destination = obligation.revisions.firstOrNull()?.after?.let { JSONObject(it).dailyText("location") }
            ?: obligation.events.firstOrNull()?.fields()?.dailyText("location")
        val constraints = ObligationPlanningInput(now, input.earliestStart, confirmed.takeIf { entry.type == "task" },
            arrival, input.preparationMinutes, input.bufferMinutes, input.route, input.routeRequired,
            input.steps, busy, availableResources = input.availableResources, interStepRoutes = input.interStepRoutes,
            destination = destination, startLocation = input.route?.origin ?: input.interStepRoutes.firstOrNull()?.origin)
        val firstPlan = ObligationPlanner.plan(constraints)
        val latest = firstPlan.latestStart
        return if (input.priority == "low" && latest != null) {
            ObligationPlanner.plan(constraints.copy(notBefore = latest)).takeIf { it.feasible } ?: firstPlan
        } else firstPlan
    }

    suspend fun report(profile: String, id: String, state: String, note: String) {
        daily.finish(profile, id, state, note.trim())
    }

    suspend fun addFile(profile: String, id: String, uri: Uri) = withContext(Dispatchers.IO) {
        entry(profile, id)
        val resolver = app.contentResolver
        val label = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "用户提供的凭证"
        val proofId = UUID.randomUUID().toString()
        val directory = File(app.filesDir, "obligation-evidence").apply { mkdirs() }
        val file = File(directory, proofId)
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            val bytes = resolver.openInputStream(uri) ?: throw IOException("无法打开这个凭证文件。")
            bytes.use { input ->
                file.outputStream().use { output -> java.security.DigestInputStream(input, digest).copyTo(output) }
            }
            db.withTransaction {
                val latest = entry(profile, id)
                dao.addProof(ObligationProof(proofId, id, label, digest.digest().joinToString("") { "%02x".format(it) },
                    "USER_FILE", Instant.now().toEpochMilli(), latest.status))
            }
        } catch (failure: Exception) {
            file.delete()
            throw failure
        }
    }

    suspend fun inspectFile(profile: String, id: String, proof: ObligationProof): Boolean = withContext(Dispatchers.IO) {
        entry(profile, id)
        require(proof.obligationId == id && proof.source == "USER_FILE")
        val registered = dao.proofs(id).first().singleOrNull { it == proof }
        val file = File(File(app.filesDir, "obligation-evidence"), proof.id)
        if (registered == null || !file.isFile) return@withContext false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var count = input.read(buffer)
            while (count != -1) {
                digest.update(buffer, 0, count)
                count = input.read(buffer)
            }
        }
        proof.digest == digest.digest().joinToString("") { "%02x".format(it) }
    }
}

internal val obligationActionableStates = obligationOpenStates - "submitted"
