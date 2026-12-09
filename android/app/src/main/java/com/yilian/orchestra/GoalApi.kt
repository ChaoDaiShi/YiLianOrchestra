package com.yilian.orchestra

import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class Session(
    val userId: String,
    val displayName: String,
    val token: String,
    val sessionId: String? = null,
    val expiresAt: Instant? = null,
    val refreshToken: String? = null,
    val refreshExpiresAt: Instant? = null,
) {
    val isAccount: Boolean get() = sessionId != null
}

internal data class AccountLogin(val session: Session, val recoveryCode: String?)
internal const val SESSION_EXPIRED_MESSAGE = "协作会话已失效，请打开账号重新登录。"
internal sealed class AccountAccessError(message: String) : IOException(message)
internal class SessionExpired : AccountAccessError(SESSION_EXPIRED_MESSAGE)
internal class SignInRequired : AccountAccessError("请打开账号登录后使用云端协作。")

internal fun parseSession(value: JSONObject) = Session(
    value.getString("user_id"),
    value.getString("display_name"),
    value.getString("token"),
    value.optionalString("session_id"),
    value.optionalString("expires_at")?.let(Instant::parse),
    value.optionalString("refresh_token"),
    value.optionalString("refresh_expires_at")?.let(Instant::parse),
)

enum class GoalStatus(val label: String) {
    CREATED("待提案"),
    PROPOSED("协商中"),
    APPROVED("已确认"),
    REPLANNING("待重规划"),
    COMPLETED("已登记履约报告"),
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

class GoalApi(
    private val endpoint: String,
    private val credential: suspend (Session) -> Session = { it },
    private val unauthorized: (Session) -> Unit = {},
) {
    private data class PendingPost(val path: String, val body: String, val key: String)
    private var pendingPost: PendingPost? = null

    suspend fun createSession(displayName: String): Session {
        val response = post("/sessions", null, json("display_name" to displayName))
        return parseSession(response)
    }

    internal suspend fun allowTrial(): Boolean =
        publicGet("/accounts/config").getBoolean("legacy_sessions_enabled")

    internal suspend fun accountLogin(action: String, body: JSONObject, trial: Session? = null): AccountLogin {
        val result = JSONObject(request("/accounts/$action", trial, body.toString(),
            UUID.randomUUID().toString(), accountEntry = true))
        return AccountLogin(parseSession(result), result.optionalString("recovery_code"))
    }

    internal suspend fun renew(refreshToken: String): Session = parseSession(
        JSONObject(request("/accounts/refresh", null, json("refresh_token" to refreshToken).toString(),
            UUID.randomUUID().toString())),
    )

    internal suspend fun revokeAccountSession(session: Session, id: String) {
        request("/accounts/sessions/$id", session, method = "DELETE")
    }

    internal suspend fun removeAccount(session: Session, password: String) {
        request("/accounts/me", session, json("password" to password, "confirm" to true).toString(),
            UUID.randomUUID().toString(), method = "DELETE", accountEntry = true)
    }

    suspend fun snapshots(session: Session): List<JSONObject> =
        JSONArray(request("/goals", session)).objects { it }

    suspend fun snapshot(session: Session, id: String): JSONObject =
        JSONObject(request("/goals/$id", session))

    suspend fun deliver(session: Session, command: PendingCommand): JSONObject =
        JSONObject(request(command.path, session, command.payload, command.id))

    internal suspend fun assistantTurn(body: JSONObject, session: Session?): JSONObject =
        JSONObject(request("/assistant/turn", session, body.toString(), UUID.randomUUID().toString()))

    internal suspend fun publicGet(path: String, session: Session? = null): JSONObject =
        JSONObject(request(path, session))

    internal suspend fun socialMirrorSuggestions(draft: String, goal: String, session: Session?): JSONObject =
        post("/socialmirror/suggestions", session, json("draft" to draft, "goal" to goal, "consent" to true))

    internal suspend fun fabricGet(session: Session, path: String): String = request(path, session)
    internal suspend fun fabricPost(session: Session, path: String, body: JSONObject, key: String): String =
        request(path, session, body.toString(), key)

    internal suspend fun personalModelSnapshot(session: Session): PersonalModelSnapshot =
        JSONObject(request("/personal-model/sync", session)).toPersonalModelSnapshot()

    internal suspend fun lifeTwinSummary(session: Session): PersonalModelSnapshot =
        JSONObject(request("/life-twin/summary-sync", session)).toPersonalModelSnapshot()

    internal suspend fun updateLifeTwinSummary(
        session: Session, revision: Long, envelope: PersonalModelEnvelope?,
    ): PersonalModelSnapshot {
        val body = json("expected_revision" to revision)
        if (envelope != null) body.put("envelope", envelope.encode())
        return JSONObject(request("/life-twin/summary-sync", session, body.toString(),
            method = if (envelope == null) "DELETE" else "PUT")).toPersonalModelSnapshot()
    }

    internal suspend fun syncPersonalModel(session: Session, revision: Long, envelope: PersonalModelEnvelope) {
        request("/personal-model/sync", session, json("expected_revision" to revision, "envelope" to envelope.encode()).toString(),
            UUID.randomUUID().toString(), method = "PUT")
    }

    internal suspend fun pairTaskBridgeAccount(code: String): Session {
        val response = post("/taskbridge/account/pair", null, json("code" to code))
        return parseSession(response)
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
        method: String = if (body == null) "GET" else "POST",
        accountEntry: Boolean = false,
    ): String = exchange(path, session, body, commandId, method = method, accountEntry = accountEntry) {
        it.bufferedReader(Charsets.UTF_8).readText()
    }

    private suspend fun <T> exchange(
        path: String,
        session: Session?,
        body: String? = null,
        commandId: String? = null,
        accept: String = "application/json",
        method: String = if (body == null) "GET" else "POST",
        accountEntry: Boolean = false,
        read: (InputStream) -> T,
    ): T {
        serviceAddressProblem(endpoint, isOrchestraEmulator())?.let { throw ServiceAddressUnavailable(it) }
        val signed = session?.let { credential(it) }
        return withContext(Dispatchers.IO) {
            val connection = URI.create("${endpoint.trimEnd('/')}/v1$path").toURL().openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 10_000
                connection.readTimeout = 12_000
                connection.setRequestProperty("Accept", accept)
                connection.setRequestProperty("X-Orchestra-Protocol", BuildConfig.API_PROTOCOL.toString())
                connection.requestMethod = method
                signed?.let { connection.setRequestProperty("Authorization", "Bearer ${it.token}") }
                if (body != null) {
                    val key = commandId ?: sessionRequestKey(path, body)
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
                    val detail = response?.let { raw -> runCatching {
                        val value = JSONObject(raw).opt("detail")
                        if (value is JSONArray && accountEntry) {
                            (0 until value.length()).firstNotNullOfOrNull { index ->
                                val location = value.optJSONObject(index)?.optJSONArray("loc")
                                location?.optString(location.length() - 1)?.let(accountFieldMessages::get)
                            } ?: "请核对账号表单中的字段格式。"
                        } else value as? String
                    }.getOrNull() }
                    if (status == 401 && signed != null && !accountEntry) {
                        if (!signed.isAccount) throw SignInRequired()
                        unauthorized(signed)
                        throw SessionExpired()
                    }
                    if (status == 401 && signed == null && path in setOf("/assistant/turn", "/socialmirror/suggestions")) {
                        throw SignInRequired()
                    }
                    throw ApiException(status, detail.orEmpty())
                }
            } catch (failure: IOException) {
                val transport = serviceTransportProblem(failure) ?: throw failure
                throw ServiceConnectionFailed(transport, failure)
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun sessionRequestKey(path: String, body: String): String {
        val current = pendingPost?.takeIf { it.path == path && it.body == body }
            ?: PendingPost(path, body, UUID.randomUUID().toString())
        pendingPost = current
        return current.key
    }
}

internal fun json(vararg fields: Pair<String, Any?>): JSONObject =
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
