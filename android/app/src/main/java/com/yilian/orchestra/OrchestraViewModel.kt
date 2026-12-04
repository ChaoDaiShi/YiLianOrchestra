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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class OrchestraState(
    val session: Session? = null,
    val drafts: List<PrivateDraft> = emptyList(),
    val busyWindow: TimeWindow? = null,
    val goals: List<Goal> = emptyList(),
    val detail: Goal? = null,
    val busy: Boolean = false,
    val message: String? = null,
)

class OrchestraViewModel(app: Application) : AndroidViewModel(app) {
    private val database = PrivateDatabase.open(app)
    private val local = database.privateDao()
    private val sessions = SessionStore(app)
    private val api = GoalApi(BuildConfig.API_URL)
    private val mutableState = MutableStateFlow(OrchestraState(session = sessions.load()))
    val state = mutableState.asStateFlow()

    init {
        viewModelScope.launch { local.drafts().collect { drafts -> mutableState.update { it.copy(drafts = drafts) } } }
        viewModelScope.launch {
            local.schedule().collect { schedule -> mutableState.update { it.copy(busyWindow = schedule?.window) } }
        }
        if (state.value.session != null) refresh()
    }

    fun clearMessage() = mutableState.update { it.copy(message = null) }

    fun startSession(name: String) = perform {
        val session = api.createSession(name.trim())
        sessions.save(session)
        mutableState.update { it.copy(session = session) }
        refreshData(session)
    }

    fun refresh() = perform { refreshData(session()) }

    fun openGoal(goal: Goal) {
        showGoal(goal)
        refresh()
    }

    fun leaveGoal() = mutableState.update { it.copy(detail = null) }

    fun saveDraft(original: String, existing: PrivateDraft?) = perform {
        val draft = existing?.copy(original = original, savedAt = System.currentTimeMillis())
            ?: PrivateDraft(UUID.randomUUID().toString(), original, System.currentTimeMillis())
        local.saveDraft(draft)
        mutableState.update { it.copy(message = "已保存私有草稿") }
    }

    fun publish(draft: PrivateDraft, title: String) = perform {
        val goal = api.createGoal(session(), title.trim())
        local.saveDraft(draft.copy(sharedGoalId = goal.id))
        showGoal(goal)
    }

    fun join(id: String, code: String) = perform {
        val goalId = try {
            UUID.fromString(id.trim()).toString()
        } catch (_: IllegalArgumentException) {
            throw InputError("请输入完整的目标 ID。")
        }
        val revision = state.value.goals.firstOrNull { it.id == goalId }?.revision ?: 0
        showGoal(api.join(session(), goalId, code.trim(), revision))
    }

    fun saveBusyWindow(start: String, end: String) = perform {
        val window = timeWindow(start, end)
        local.saveSchedule(PrivateSchedule(startAt = window.start.toString(), endAt = window.end.toString()))
        mutableState.update { it.copy(message = "已保存本机忙碌时段") }
    }

    fun clearBusyWindow() = perform {
        local.clearSchedule()
        mutableState.update { it.copy(message = "已清除本机忙碌时段") }
    }

    fun propose(goal: Goal, firstStart: String, firstEnd: String, secondStart: String, secondEnd: String) = perform(goal.id) {
        val first = timeWindow(firstStart, firstEnd)
        val second = timeWindow(secondStart, secondEnd)
        if (first.start.isEqual(second.start) && first.end.isEqual(second.end)) {
            throw InputError("请提供两个不同的候选时段。")
        }
        showGoal(api.propose(session(), goal, listOf(first, second)))
    }

    fun evaluate(goal: Goal, candidate: Candidate, acceptable: Boolean) = perform(goal.id) {
        showGoal(api.evaluate(session(), goal, candidate.id, acceptable))
    }

    fun approve(goal: Goal, candidate: Candidate) = perform(goal.id) {
        showGoal(api.approve(session(), goal, candidate.id))
    }

    fun reportChange(goal: Goal, candidate: Candidate, reason: String) = perform(goal.id) {
        showGoal(api.reportChange(session(), goal, candidate.id, reason.trim()))
    }

    fun recordReceipt(goal: Goal, note: String) = perform(goal.id) {
        val id = goal.activeCandidateId ?: error("已确认的目标缺少候选时段。")
        showGoal(api.recordReceipt(session(), goal, id, note.trim()))
    }

    private fun session() = state.value.session ?: throw InputError("请先设置协作身份。")

    private suspend fun refreshData(session: Session) {
        val id = state.value.detail?.id
        if (id == null) {
            val goals = api.goals(session)
            mutableState.update { it.copy(goals = goals) }
        } else {
            refreshGoal(session, id)
        }
    }

    private suspend fun refreshGoal(session: Session, id: String) {
        val updated = api.goal(session, id)
        mutableState.update { current ->
            current.copy(
                goals = current.goals.map { if (it.id == id) updated else it },
                detail = if (current.detail?.id == id) updated else current.detail,
            )
        }
    }

    private fun showGoal(goal: Goal) = mutableState.update { current ->
        val goals = current.goals.map { if (it.id == goal.id) goal else it }
        val updated = if (goals.any { it.id == goal.id }) goals else listOf(goal) + goals
        current.copy(goals = updated, detail = goal)
    }

    private fun perform(conflictGoalId: String? = null, action: suspend () -> Unit) {
        if (state.value.busy) return
        mutableState.update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            try {
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (error: ApiException) {
                val message = when (error.status) {
                    401 -> "协作身份已失效，请重新设置。"
                    403 -> "当前身份无权执行此操作。"
                    404 -> "找不到该目标，或邀请信息有误。"
                    409 -> {
                        val reason = error.detail.ifBlank { "当前目标状态不支持此操作" }
                        if (conflictGoalId == null) reason
                        else refreshGoalConflict(reason) { refreshGoal(session(), conflictGoalId) }
                    }
                    422 -> error.detail.ifBlank { "提交内容不符合要求，请检查填写的信息。" }
                    else -> "协作服务暂时不可用，请稍后重试。"
                }
                if (error.status == 401) {
                    sessions.clear()
                    mutableState.update { it.copy(session = null, goals = emptyList(), detail = null) }
                }
                mutableState.update { it.copy(message = message) }
            } catch (error: InputError) {
                mutableState.update { it.copy(message = error.message) }
            } catch (error: IOException) {
                val message = if (BuildConfig.API_URL.isEmpty()) error.message else "暂时无法连接协作服务，请重试。"
                mutableState.update { it.copy(message = message) }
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

    override fun onCleared() {
        database.close()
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
