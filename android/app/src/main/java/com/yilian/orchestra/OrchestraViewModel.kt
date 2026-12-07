package com.yilian.orchestra

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

data class OrchestraState(
    val session: Session? = null,
    val drafts: List<PrivateDraft> = emptyList(),
    val busyWindow: TimeWindow? = null,
    val goals: List<Goal> = emptyList(),
    val detail: Goal? = null,
    val commands: List<PendingCommand> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
)

class OrchestraViewModel(app: Application) : AndroidViewModel(app) {
    private val sync = OrchestraSync.get(app)
    private val local = sync.privateDao
    private val mutableState = MutableStateFlow(OrchestraState(session = sync.sessions.load()))
    val state = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            sync.sessions.state.collect { session ->
                mutableState.update { previous ->
                    if (previous.session?.userId == session?.userId) previous.copy(session = session)
                    else previous.copy(
                        session = session,
                        detail = null,
                        goals = emptyList(),
                        commands = emptyList(),
                        message = if (session == null) SESSION_EXPIRED_MESSAGE else previous.message,
                    )
                }
            }
        }
        viewModelScope.launch { local.drafts().collect { drafts -> mutableState.update { it.copy(drafts = drafts) } } }
        viewModelScope.launch {
            local.schedule().collect { schedule -> mutableState.update { it.copy(busyWindow = schedule?.window) } }
        }
        viewModelScope.launch {
            state.map { it.session }.distinctUntilChanged().collectLatest { session ->
                if (session == null) return@collectLatest
                combine(sync.goals(session), sync.commands(session), ::Pair).collect { (goals, commands) ->
                    mutableState.update { current ->
                        current.copy(
                            goals = goals,
                            detail = current.detail?.let { open -> goals.firstOrNull { it.id == open.id } ?: open },
                            commands = commands,
                        )
                    }
                }
            }
        }
        state.value.session?.let { active ->
            viewModelScope.launch { sync.resume(active) }
            refresh()
        }
    }

    internal fun adoptSession(session: Session) {
        val switched = state.value.session?.userId != session.userId
        if (sync.sessions.load() != session) sync.sessions.save(session)
        mutableState.update {
            if (switched) it.copy(session = session, detail = null, goals = emptyList(), commands = emptyList())
            else it.copy(session = session)
        }
        viewModelScope.launch { sync.resume(session) }
        refresh()
    }

    internal fun expireSession() {
        sync.sessions.clear()
        mutableState.update { it.copy(session = null, goals = emptyList(), detail = null, commands = emptyList()) }
    }

    internal fun queueTaskBridgeLookup(session: Session, deviceId: String, clue: BlendClue, lifeEventId: String? = null) {
        perform { sync.queueBridgeLookup(session, deviceId, clue, lifeEventId) }
    }

    fun clearMessage() = mutableState.update { it.copy(message = null) }

    fun refresh() = perform {
        val session = session()
        sync.flush(session)
        sync.refresh(session, state.value.detail?.id)
    }

    fun openGoal(goal: Goal) {
        showGoal(goal)
        refresh()
    }

    fun leaveGoal() = mutableState.update { it.copy(detail = null) }

    fun saveDraft(original: String, existing: PrivateDraft?) = perform {
        val now = System.currentTimeMillis()
        if (existing == null) local.saveDraft(PrivateDraft(UUID.randomUUID().toString(), original, now))
        else local.editDraft(existing.id, original, now)
        inform("已保存私有草稿")
    }

    fun publish(draft: PrivateDraft, title: String) = perform {
        send(
            scope = "draft/${draft.id}",
            label = "发布目标 · ${title.trim()}",
            path = "/goals",
            payload = json("title" to title.trim()),
            draftId = draft.id,
        )
    }

    fun join(id: String, code: String) = perform {
        val goalId = try {
            UUID.fromString(id.trim()).toString()
        } catch (_: IllegalArgumentException) {
            throw InputError("请输入完整的目标 ID。")
        }
        val revision = state.value.goals.firstOrNull { it.id == goalId }?.revision ?: 0
        send(
            scope = "goal/$goalId",
            label = "加入协作",
            path = "/goals/$goalId/join",
            payload = json("expected_revision" to revision, "invite_code" to code.trim()),
            goalId = goalId,
        )
    }

    fun discardFailure(id: String) = perform { sync.discardFailure(session(), id) }

    fun saveBusyWindow(start: String, end: String) = perform {
        val window = timeWindow(start, end)
        local.saveSchedule(PrivateSchedule(startAt = window.start.toString(), endAt = window.end.toString()))
        inform("已保存本机忙碌时段")
    }

    fun clearBusyWindow() = perform {
        local.clearSchedule()
        inform("已清除本机忙碌时段")
    }

    fun propose(goal: Goal, firstStart: String, firstEnd: String, secondStart: String, secondEnd: String) = perform {
        val first = timeWindow(firstStart, firstEnd)
        val second = timeWindow(secondStart, secondEnd)
        if (first.start.isEqual(second.start) && first.end.isEqual(second.end)) {
            throw InputError("请提供两个不同的候选时段。")
        }
        val slots = JSONArray()
        for (slot in listOf(first, second)) {
            slots.put(json("start_at" to apiTime(slot.start), "end_at" to apiTime(slot.end)))
        }
        action(goal, "发布候选", "plan", "slots" to slots)
    }

    fun evaluate(goal: Goal, candidate: Candidate, acceptable: Boolean) = perform {
        action(goal, "提交可行性", "evaluate", "candidate_id" to candidate.id, "acceptable" to acceptable)
    }

    fun approve(goal: Goal, candidate: Candidate) = perform {
        action(goal, "确认时间", "approve", "candidate_id" to candidate.id)
    }

    fun reportChange(goal: Goal, candidate: Candidate, reason: String) = perform {
        action(goal, "报告时间变化", "events", "candidate_id" to candidate.id, "reason" to reason.trim())
    }

    fun recordReceipt(goal: Goal, note: String) = perform {
        val id = goal.activeCandidateId ?: error("已确认的目标缺少候选时段。")
        action(goal, "登记履约回执", "receipt", "candidate_id" to id, "note" to note.trim())
    }

    private fun session() = state.value.session ?: throw InputError("请先设置协作身份。")

    private suspend fun action(goal: Goal, label: String, name: String, vararg fields: Pair<String, Any>) {
        send(
            scope = "goal/${goal.id}",
            label = "$label · ${goal.title}",
            path = "/goals/${goal.id}/$name",
            payload = json("expected_revision" to goal.revision, *fields),
            goalId = goal.id,
        )
    }

    private suspend fun send(
        scope: String,
        label: String,
        path: String,
        payload: JSONObject,
        goalId: String? = null,
        draftId: String? = null,
    ) {
        val openAfter = goalId == null || path.endsWith("/join")
        when (val result = sync.submit(session(), scope, label, path, payload, goalId, draftId)) {
            is Delivery.Applied -> if (openAfter || state.value.detail?.id == result.value.id) showGoal(result.value)
            is Delivery.Rejected -> inform(result.detail.ifBlank { "操作未提交，请查看同步记录。" })
            Delivery.Deferred -> inform("操作已保存在本机，待联网同步。")
        }
    }

    private fun showGoal(goal: Goal) = mutableState.update { current ->
        val effective = current.goals.firstOrNull { it.id == goal.id && it.revision > goal.revision } ?: goal
        val others = current.goals.filterNot { it.id == effective.id }
        current.copy(goals = listOf(effective) + others, detail = effective)
    }

    private fun inform(message: String?) = mutableState.update { it.copy(message = message) }

    private fun perform(action: suspend () -> Unit) {
        if (state.value.busy) return
        mutableState.update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            try {
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (error: AccountAccessError) {
                inform(error.message)
            } catch (error: ApiException) {
                inform(
                    when (error.status) {
                        401 -> error.detail.ifBlank { "凭据未获认可，请打开账号登录。" }
                        404 -> "找不到该目标，或邀请信息有误。"
                        else -> error.detail.ifBlank { "协作服务暂时不可用。" }
                    },
                )
            } catch (error: InputError) {
                inform(error.message)
            } catch (error: IOException) {
                inform(
                    when {
                        BuildConfig.API_URL.isEmpty() -> error.message
                        state.value.goals.isNotEmpty() -> "暂时无法连接，正在显示上次同步的目标。"
                        else -> "暂时无法连接协作服务，请联网后刷新。"
                    },
                )
            } finally {
                mutableState.update { it.copy(busy = false) }
            }
        }
    }

    private fun timeWindow(start: String, end: String): TimeWindow {
        val startAt: OffsetDateTime
        val endAt: OffsetDateTime
        try {
            startAt = parseLocalTime(start)
            endAt = parseLocalTime(end)
        } catch (_: DateTimeParseException) {
            throw InputError("请输入有效时间，格式为 年-月-日 时:分。")
        }
        if (!endAt.isAfter(startAt)) throw InputError("结束时间需晚于开始时间。")
        return TimeWindow(startAt, endAt)
    }
}

private class InputError(message: String) : IllegalArgumentException(message)

internal suspend fun refreshGoalConflict(reason: String, reload: suspend () -> Unit): String {
    val summary = reason.removeSuffix("，请刷新后重试")
    val nextStep = try {
        reload()
        "已同步最新目标，请核对后再提交可用操作。"
    } catch (_: IOException) {
        "暂时无法读取最新状态，请先刷新目标再操作。"
    }
    return "$summary。$nextStep"
}
