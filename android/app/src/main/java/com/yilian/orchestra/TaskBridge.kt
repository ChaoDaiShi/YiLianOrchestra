package com.yilian.orchestra

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class BlendClue(val filename: String, val size: Long?)

internal fun blendClue(name: String?, size: Long?): BlendClue? {
    val filename = name?.takeIf {
        it.length in 7..255 && it.endsWith(".blend", ignoreCase = true) &&
            it.none { character -> character == '/' || character == '\\' || character == ':' || character == '\u0000' }
    } ?: return null
    return BlendClue(filename, size)
}

internal data class TaskBridgeShare(val id: String, val clue: BlendClue?, val error: String?, val lifeEventId: String? = null)

@Suppress("DEPRECATION")
internal suspend fun readTaskBridgeShare(context: Context, intent: Intent): TaskBridgeShare = withContext(Dispatchers.IO) {
    val id = UUID.randomUUID().toString()
    val stream = if (Build.VERSION.SDK_INT >= 33) {
        intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
    } else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
    val uri = stream ?: intent.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
    val clue = uri?.let { readBlendClue(context, it) }
    TaskBridgeShare(id, clue, if (clue == null) "请共享可读取文件名的单个 .blend 工程，或手动填写线索。" else null)
}

internal suspend fun readBlendClue(context: Context, uri: Uri): BlendClue? =
    withContext(Dispatchers.IO) {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                val size = if (sizeColumn < 0 || cursor.isNull(sizeColumn)) null else cursor.getLong(sizeColumn)
                val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                blendClue(if (nameColumn < 0) null else cursor.getString(nameColumn), size?.takeIf { it >= 0 })
            }
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

internal fun matchesBridgeSource(clue: BlendClue, filename: String, size: Long?): Boolean =
    clue.filename.equals(filename, ignoreCase = true) && (clue.size == null || size == null || clue.size == size)

internal fun taskBridgeFrame(input: String): Int? = input.toIntOrNull()?.takeIf { it in 0..1048574 }

internal enum class BridgeStatus(val label: String, val canCancel: Boolean = false) {
    CREATED("等待 Windows 查找", true),
    LOCATING("正在查找工程", true),
    APPROVAL_REQUIRED("等待选择工程与帧号", true),
    AUTHORIZED("已批准渲染", true),
    DISPATCHED("渲染指令已派发", true),
    ACKNOWLEDGED("Windows 已接收，等待回执"),
    VERIFIED("PNG 已验证"),
    FAILED("任务失败"),
    UNKNOWN("结果待核对"),
    CANCELLED("已取消");

    val canDownload: Boolean get() = this == VERIFIED
}

internal data class BridgePairing(val code: String, val expiresAt: String)

internal data class BridgeDevice(
    val id: String,
    val name: String,
    val online: Boolean,
    val lastSeenAt: String?,
    val revoked: Boolean,
    val document: JSONObject,
) {
    private val capabilities get() = document.optJSONObject("capabilities")
    private fun hasAction(action: String): Boolean = capabilities?.optJSONArray("actions")?.let { actions ->
        (0 until actions.length()).any { actions.optString(it) == action }
    } == true

    val canLookup: Boolean get() = !revoked && hasAction("blend.lookup")
    val canRenderPreview: Boolean get() = !revoked && hasAction("blend.render.preview") &&
        capabilities?.optionalString("blender_version")?.isNotBlank() == true
}

internal data class BridgeCandidate(val id: String, val path: String, val size: Long, val sha256: String)

internal data class BridgeReceipt(
    val source: BridgeCandidate,
    val outputPath: String,
    val outputSha256: String,
    val outputSize: Long,
    val width: Int,
    val height: Int,
    val frame: Int,
    val exitCode: Int,
)

internal data class BridgeTask(
    val id: String,
    val deviceId: String,
    val filename: String,
    val size: Long?,
    val status: BridgeStatus,
    val revision: Int,
    val candidates: List<BridgeCandidate>,
    val selected: BridgeCandidate?,
    val frame: Int?,
    val error: String?,
    val canRetryLookup: Boolean,
    val receipt: BridgeReceipt?,
    val createdAt: String,
    val updatedAt: String,
    val document: JSONObject,
)

internal class TaskBridgeApi(private val api: GoalApi) {
    suspend fun pairing(session: Session, kind: String): BridgePairing =
        post(session, "/pairings", json("kind" to kind)).let {
            BridgePairing(it.getString("code"), it.getString("expires_at"))
        }

    suspend fun pairAccount(code: String): Session = api.pairTaskBridgeAccount(code)

    suspend fun devices(session: Session): List<BridgeDevice> = list(session, "/devices", JSONObject::toBridgeDevice)

    suspend fun revoke(session: Session, id: String) {
        post(session, "/devices/$id/revoke", JSONObject())
    }

    suspend fun tasks(session: Session): List<BridgeTask> = list(session, "/tasks", JSONObject::toTask)

    suspend fun task(session: Session, id: String): BridgeTask =
        JSONObject(api.fabricGet(session, "/taskbridge/tasks/$id")).toTask()

    suspend fun approve(session: Session, task: BridgeTask, candidate: String, frame: Int): BridgeTask =
        post(session, "/tasks/${task.id}/approve", json("candidate_id" to candidate, "frame" to frame,
            "expected_revision" to task.revision)).toTask()

    suspend fun cancel(session: Session, task: BridgeTask): BridgeTask =
        post(session, "/tasks/${task.id}/cancel", json("expected_revision" to task.revision)).toTask()

    suspend fun retryLookup(session: Session, task: BridgeTask): BridgeTask =
        post(session, "/tasks/${task.id}/retry-lookup", json("expected_revision" to task.revision)).toTask()

    suspend fun artifact(session: Session, id: String): ByteArray = api.taskBridgeArtifact(session, id)

    private suspend fun post(session: Session, path: String, body: JSONObject): JSONObject =
        JSONObject(api.fabricPost(session, "/taskbridge$path", body, UUID.randomUUID().toString()))

    private suspend fun <T> list(session: Session, path: String, decode: (JSONObject) -> T): List<T> {
        val data = JSONArray(api.fabricGet(session, "/taskbridge$path"))
        return List(data.length()) { decode(data.getJSONObject(it)) }
    }
}

private fun JSONObject.optionalString(key: String): String? = if (isNull(key)) null else getString(key)

private fun JSONObject.toCandidate() =
    BridgeCandidate(optString("id"), getString("path"), getLong("size_bytes"), getString("sha256"))

internal fun JSONObject.toBridgeDevice(): BridgeDevice =
    BridgeDevice(getString("id"), getString("name"), getBoolean("online"),
        optionalString("last_seen_at"), getBoolean("revoked"), this)

internal fun JSONObject.toTask(): BridgeTask {
    val candidates = getJSONArray("candidates")
    return BridgeTask(
        getString("id"), getString("device_id"), getString("filename"),
        if (isNull("size_bytes")) null else getLong("size_bytes"),
        BridgeStatus.valueOf(getString("status")), getInt("revision"),
        List(candidates.length()) { candidates.getJSONObject(it).toCandidate() },
        optJSONObject("selected")?.toCandidate(),
        if (isNull("frame")) null else getInt("frame"),
        optionalString("error"),
        optBoolean("can_retry_lookup"),
        optJSONObject("receipt")?.let { receipt ->
            val output = receipt.getJSONObject("output")
            BridgeReceipt(receipt.getJSONObject("source").toCandidate(),
                output.getString("path"), output.getString("sha256"), output.getLong("size_bytes"),
                output.getInt("width"), output.getInt("height"), receipt.getInt("frame"), receipt.getInt("exit_code"))
        },
        getString("created_at"), getString("updated_at"), this,
    )
}
