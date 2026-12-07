package com.yilian.orchestra

import java.util.UUID

private const val HOUR = 3_600_000L
private const val DAY = 24 * HOUR
private const val WINDOW = 7 * DAY

internal enum class MicroSource(val wire: String, val label: String) {
    Manual("manual", "本人登记"), SocialFeedback("social_feedback", "言涟自愿反馈"),
}

internal enum class MicroFeedback(val wire: String, val label: String) {
    Helpful("helpful", "有帮助"), NotHelpful("not_helpful", "没有帮助"),
}

internal enum class MicroPromptStatus(val wire: String) {
    Open("open"), Ignored("ignored"), Stopped("stopped"), Helpful("helpful"), NotHelpful("not_helpful"),
}

internal data class MicroGoalSettings(
    val title: String,
    val sources: Set<MicroSource>,
    val prompts: Boolean = false,
    val cooldownHours: Int = 48,
    val paused: Boolean = false,
    val linkedGoalId: String? = null,
) {
    fun checked(): MicroGoalSettings {
        require(title.trim().length in 1..160) { "请填写 1 到 160 字的目标。" }
        require(sources.isNotEmpty()) { "请至少选择一种事件来源。" }
        require(cooldownHours in 1..720) { "提示冷却须为 1 到 720 小时。" }
        return copy(title = title.trim())
    }
}

internal data class MicroEvent(
    val id: String,
    val source: MicroSource,
    val at: Long,
    val feedback: MicroFeedback? = null,
)

internal data class MicroPrompt(
    val id: String,
    val source: MicroSource,
    val eventIds: List<String>,
    val shownAt: Long,
    val status: MicroPromptStatus = MicroPromptStatus.Open,
)

internal data class MicroSummary(
    val manual: Int,
    val social: Int,
    val shown: Int,
    val ignored: Int,
    val helpful: Int,
    val notHelpful: Int,
)

internal data class MicroGoal(
    val id: String,
    val settings: MicroGoalSettings,
    val events: List<MicroEvent> = emptyList(),
    val prompts: List<MicroPrompt> = emptyList(),
) {
    fun configure(updated: MicroGoalSettings): MicroGoal = copy(
        settings = updated.checked(),
        prompts = prompts.map { prompt ->
            if (prompt.status == MicroPromptStatus.Open &&
                (updated.paused || !updated.prompts || prompt.source !in updated.sources)
            ) prompt.copy(status = MicroPromptStatus.Stopped) else prompt
        },
    )

    fun recordManual(at: Long, now: Long): MicroGoal =
        record(MicroEvent(UUID.randomUUID().toString(), MicroSource.Manual, at), now)

    internal fun record(event: MicroEvent, now: Long): MicroGoal {
        require(!settings.paused) { "这个目标已暂停。" }
        require(event.source in settings.sources) { "这个目标未启用该事件来源。" }
        require(event.at <= now) { "请选择已经发生的时间。" }
        if (event.source == MicroSource.Manual && events.any { it.source == event.source && it.at == event.at }) return this
        return copy(events = events + event)
    }

    fun visiblePrompt(now: Long): MicroPrompt? = prompts.lastOrNull()?.takeIf {
        !settings.paused && settings.prompts && it.status == MicroPromptStatus.Open && it.shownAt >= now - WINDOW
    }

    fun offer(now: Long): MicroGoal {
        if (settings.paused || !settings.prompts || visiblePrompt(now) != null) return this
        val latest = prompts.lastOrNull()
        if (latest != null && now - latest.shownAt < settings.cooldownHours * HOUR) return this
        val used = prompts.flatMap(MicroPrompt::eventIds).toSet()
        for (source in settings.sources) {
            val evidence = events.filter { it.source == source && it.at in (now - WINDOW)..now && it.id !in used }
                .sortedBy(MicroEvent::at)
            if (evidence.size < 3 || evidence.last().at - evidence.first().at < DAY) continue
            return copy(prompts = prompts + MicroPrompt(UUID.randomUUID().toString(), source, evidence.map(MicroEvent::id), now))
        }
        return this
    }

    fun offerBaseline(now: Long, source: MicroSource, evidenceIds: List<String>): MicroGoal {
        if (settings.paused || !settings.prompts || source !in settings.sources || evidenceIds.isEmpty() ||
            visiblePrompt(now) != null
        ) return this
        val latest = prompts.lastOrNull()
        if (latest != null && now - latest.shownAt < settings.cooldownHours * HOUR) return this
        if (prompts.any { it.eventIds == evidenceIds }) return this
        return copy(prompts = prompts + MicroPrompt(UUID.randomUUID().toString(), source, evidenceIds, now))
    }

    fun respond(id: String, status: MicroPromptStatus): MicroGoal {
        require(status in listOf(MicroPromptStatus.Ignored, MicroPromptStatus.Helpful, MicroPromptStatus.NotHelpful))
        return copy(prompts = prompts.map { prompt ->
            if (prompt.id == id && prompt.status == MicroPromptStatus.Open) prompt.copy(status = status) else prompt
        })
    }

    fun summary() = MicroSummary(
        manual = events.count { it.source == MicroSource.Manual },
        social = events.count { it.source == MicroSource.SocialFeedback },
        shown = prompts.size,
        ignored = prompts.count { it.status == MicroPromptStatus.Ignored },
        helpful = prompts.count { it.status == MicroPromptStatus.Helpful },
        notHelpful = prompts.count { it.status == MicroPromptStatus.NotHelpful },
    )
}

internal data class MicroRippleModel(val goals: List<MicroGoal> = emptyList()) {
    fun add(settings: MicroGoalSettings) = copy(goals = listOf(MicroGoal(UUID.randomUUID().toString(), settings.checked())) + goals)

    fun delete(id: String) = copy(goals = goals.filterNot { it.id == id })

    fun update(id: String, change: (MicroGoal) -> MicroGoal): MicroRippleModel {
        require(goals.any { it.id == id }) { "找不到所选目标。" }
        return copy(goals = goals.map { if (it.id == id) change(it) else it })
    }

    fun recordSocial(id: String, responseId: String, feedback: MicroFeedback, at: Long): MicroRippleModel {
        if (goals.any { goal -> goal.events.any { it.source == MicroSource.SocialFeedback && it.id == responseId } }) return this
        return update(id) { it.record(MicroEvent(responseId, MicroSource.SocialFeedback, at, feedback), at) }
    }
}

internal fun microRipplePartition(endpoint: String, actorId: String?): String {
    val owner = if (actorId == null) "device" else "account/$actorId"
    val scope = "${endpoint.trimEnd('/')}\n$owner"
    return "micro-ripple-v1-${UUID.nameUUIDFromBytes(scope.toByteArray(Charsets.UTF_8))}"
}
