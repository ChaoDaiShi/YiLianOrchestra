package com.yilian.orchestra

import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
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
    private data class PendingPost(val path: String, val body: String, val key: String)
    private var pendingPost: PendingPost? = null

    suspend fun createSession(displayName: String): Session {
        val response = post("/sessions", null, json("display_name" to displayName))
        return Session(response.getString("user_id"), response.getString("display_name"), response.getString("token"))
    }

    suspend fun snapshots(session: Session): List<JSONObject> =
        JSONArray(request("/goals", session)).objects { it }

    suspend fun snapshot(session: Session, id: String): JSONObject =
        JSONObject(request("/goals/$id", session))

    suspend fun deliver(session: Session, command: PendingCommand): JSONObject =
        JSONObject(request(command.path, session, command.payload, command.id))

    internal suspend fun assistantTurn(body: JSONObject): JSONObject = JSONObject(request("/assistant/turn", null, body.toString(), UUID.randomUUID().toString()))

    internal suspend fun publicGet(path: String): JSONObject = JSONObject(request(path, null))

    internal suspend fun socialMirrorSuggestions(draft: String, goal: String): JSONObject =
        post("/socialmirror/suggestions", null, json("draft" to draft, "goal" to goal, "consent" to true))

    internal suspend fun fabricGet(session: Session, path: String): String = request(path, session)
    internal suspend fun fabricPost(session: Session, path: String, body: JSONObject, key: String): String =
        request(path, session, body.toString(), key)

    internal suspend fun pairTaskBridgeAccount(code: String): Session {
        val response = post("/taskbridge/account/pair", null, json("code" to code))
        return Session(response.getString("user_id"), response.getString("display_name"), response.getString("token"))
    }

    internal suspend fun taskBridgeArtifact(session: Session, id: String): ByteArray =
        exchange("/taskbridge/tasks/$id/artifact", session, accept = "image/png") { it.readBytes() }

    private suspend fun post(path: String, session: Session?, body: JSONObject): JSONObject =
        JSONObject(request(path, session, body.toString()))

    private suspend fun request(
        path: String,
        session: Session?,
        body: String? = null,
        commandId: String? = null,
    ): String = exchange(path, session, body, commandId) { it.bufferedReader(Charsets.UTF_8).readText() }

    private suspend fun <T> exchange(
        path: String,
        session: Session?,
        body: String? = null,
        commandId: String? = null,
        accept: String = "application/json",
        read: (InputStream) -> T,
    ): T =
        withContext(Dispatchers.IO) {
            if (endpoint.isBlank()) throw IOException("当前安装包未配置协作服务地址。")
            val connection = URI.create("${endpoint.trimEnd('/')}/v1$path").toURL().openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 10_000
                connection.readTimeout = 12_000
                connection.setRequestProperty("Accept", accept)
                session?.let { connection.setRequestProperty("Authorization", "Bearer ${it.token}") }
                if (body != null) {
                    val key = commandId ?: sessionRequestKey(path, body)
                    connection.requestMethod = "POST"
                    connection.setRequestProperty("Idempotency-Key", key)
                    connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    connection.doOutput = true
                    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val status = connection.responseCode
                if (status in 200..299) {
                    val response = connection.inputStream.use(read)
                    if (body != null && commandId == null) pendingPost = null
                    response
                } else {
                    if (body != null && commandId == null && status in 400..499) pendingPost = null
                    val response = connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    val detail = response?.let { runCatching { JSONObject(it).opt("detail") as? String }.getOrNull() }
                    throw ApiException(status, detail.orEmpty())
                }
            } finally {
                connection.disconnect()
            }
        }

    private fun sessionRequestKey(path: String, body: String): String {
        val current = pendingPost?.takeIf { it.path == path && it.body == body }
            ?: PendingPost(path, body, UUID.randomUUID().toString())
        pendingPost = current
        return current.key
    }
}

internal fun json(vararg fields: Pair<String, Any>): JSONObject =
    JSONObject().apply { fields.forEach { (key, value) -> put(key, value) } }

internal fun apiQueryParam(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

private inline fun <T> JSONArray.objects(transform: (JSONObject) -> T): List<T> =
    List(length()) { transform(getJSONObject(it)) }

private fun JSONObject.optionalString(key: String): String? = if (isNull(key)) null else getString(key)

internal fun parseGoal(value: JSONObject): Goal = with(value) {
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
