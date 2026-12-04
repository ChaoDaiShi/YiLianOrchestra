package com.yilian.orchestra

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class Session(val userId: String, val displayName: String, val token: String)

enum class GoalStatus(val label: String) {
    CREATED("待提案"),
    PROPOSED("协商中"),
    APPROVED("已确认"),
    REPLANNING("待重规划"),
    COMPLETED("已完成"),
}

data class Participant(val id: String, val name: String, val role: String)
data class Candidate(
    val id: String,
    val time: TimeWindow,
    val invalidated: Boolean,
    val acceptedCount: Int,
    val rejectedCount: Int,
    val myEvaluation: Boolean?,
    val approvalCount: Int,
    val myApproved: Boolean,
)
data class GoalEvent(val description: String, val createdAt: OffsetDateTime)
data class Receipt(val candidateId: String, val note: String, val recordedAt: OffsetDateTime, val actorId: String)
data class Goal(
    val id: String,
    val title: String,
    val status: GoalStatus,
    val revision: Int,
    val planRevision: Int,
    val inviteCode: String?,
    val participants: List<Participant>,
    val candidates: List<Candidate>,
    val activeCandidateId: String?,
    val events: List<GoalEvent>,
    val receipt: Receipt?,
) {
    fun owns(userId: String?) = participants.any { it.id == userId && it.role == "owner" }
}

class ApiException(val status: Int, val detail: String) : IOException(detail)

class GoalApi(private val endpoint: String) {
    private data class PendingPost(val path: String, val token: String?, val body: String, val key: String)
    private var pendingPost: PendingPost? = null

    suspend fun createSession(displayName: String): Session {
        val response = post("/sessions", null, json("display_name" to displayName))
        return Session(response.getString("user_id"), response.getString("display_name"), response.getString("token"))
    }

    suspend fun goals(session: Session): List<Goal> =
        JSONArray(request("/goals", session)).objects(::parseGoal)

    suspend fun goal(session: Session, id: String): Goal =
        parseGoal(JSONObject(request("/goals/$id", session)))

    suspend fun createGoal(session: Session, title: String): Goal =
        parseGoal(post("/goals", session, json("title" to title)))

    suspend fun join(session: Session, id: String, code: String, revision: Int): Goal =
        parseGoal(post("/goals/$id/join", session, json("expected_revision" to revision, "invite_code" to code)))

    suspend fun propose(session: Session, goal: Goal, slots: List<TimeWindow>): Goal {
        val times = JSONArray()
        slots.forEach { slot ->
            times.put(json("start_at" to apiTime(slot.start), "end_at" to apiTime(slot.end)))
        }
        return action(session, goal, "plan", "slots" to times)
    }

    suspend fun evaluate(session: Session, goal: Goal, candidateId: String, acceptable: Boolean): Goal =
        action(session, goal, "evaluate", "candidate_id" to candidateId, "acceptable" to acceptable)

    suspend fun approve(session: Session, goal: Goal, candidateId: String): Goal =
        action(session, goal, "approve", "candidate_id" to candidateId)

    suspend fun reportChange(session: Session, goal: Goal, candidateId: String, reason: String): Goal =
        action(session, goal, "events", "candidate_id" to candidateId, "reason" to reason)

    suspend fun recordReceipt(session: Session, goal: Goal, candidateId: String, note: String): Goal =
        action(session, goal, "receipt", "candidate_id" to candidateId, "note" to note)

    private suspend fun action(
        session: Session,
        goal: Goal,
        name: String,
        vararg fields: Pair<String, Any>,
    ): Goal = parseGoal(post("/goals/${goal.id}/$name", session, json("expected_revision" to goal.revision, *fields)))

    private suspend fun post(path: String, session: Session?, body: JSONObject): JSONObject =
        JSONObject(request(path, session, body.toString()))

    private suspend fun request(path: String, session: Session?, body: String? = null): String =
        withContext(Dispatchers.IO) {
            if (endpoint.isBlank()) throw IOException("当前安装包未配置协作服务地址。")
            val connection = URI.create("${endpoint.trimEnd('/')}/v1$path").toURL().openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 10_000
                connection.readTimeout = 12_000
                connection.setRequestProperty("Accept", "application/json")
                session?.let { connection.setRequestProperty("Authorization", "Bearer ${it.token}") }
                if (body != null) {
                    val retry = pendingPost?.takeIf { it.path == path && it.token == session?.token && it.body == body }
                    val post = retry ?: PendingPost(path, session?.token, body, UUID.randomUUID().toString())
                    pendingPost = post
                    connection.requestMethod = "POST"
                    connection.setRequestProperty("Idempotency-Key", post.key)
                    connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    connection.doOutput = true
                    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val status = connection.responseCode
                if (status in 200..299) {
                    val response = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    if (body != null) pendingPost = null
                    response
                } else {
                    if (body != null && status in 400..499) pendingPost = null
                    val response = connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    val detail = response?.let { runCatching { JSONObject(it).opt("detail") as? String }.getOrNull() }
                    throw ApiException(status, detail.orEmpty())
                }
            } finally {
                connection.disconnect()
            }
        }
}

private fun json(vararg fields: Pair<String, Any>): JSONObject =
    JSONObject().apply { fields.forEach { (key, value) -> put(key, value) } }

private inline fun <T> JSONArray.objects(transform: (JSONObject) -> T): List<T> =
    List(length()) { transform(getJSONObject(it)) }

private fun JSONObject.optionalString(key: String): String? = if (isNull(key)) null else getString(key)

private fun parseGoal(value: JSONObject): Goal = with(value) {
    Goal(
        id = getString("id"),
        title = getString("title"),
        status = GoalStatus.valueOf(getString("status")),
        revision = getInt("revision"),
        planRevision = getInt("plan_revision"),
        inviteCode = optionalString("invite_code"),
        participants = getJSONArray("participants").objects {
            Participant(it.getString("id"), it.getString("display_name"), it.getString("role"))
        },
        candidates = getJSONArray("candidates").objects {
            Candidate(
                id = it.getString("id"),
                time = TimeWindow(OffsetDateTime.parse(it.getString("start_at")), OffsetDateTime.parse(it.getString("end_at"))),
                invalidated = it.getBoolean("invalidated"),
                acceptedCount = it.getInt("accepted_count"),
                rejectedCount = it.getInt("rejected_count"),
                myEvaluation = if (it.isNull("my_evaluation")) null else it.getBoolean("my_evaluation"),
                approvalCount = it.getInt("approval_count"),
                myApproved = it.getBoolean("my_approved"),
            )
        },
        activeCandidateId = optionalString("active_candidate_id"),
        events = getJSONArray("events").objects {
            GoalEvent(it.getString("description"), OffsetDateTime.parse(it.getString("created_at")))
        },
        receipt = optJSONObject("receipt")?.let {
            Receipt(
                it.getString("candidate_id"),
                it.getString("note"),
                OffsetDateTime.parse(it.getString("recorded_at")),
                it.getString("actor_id"),
            )
        },
    )
}
