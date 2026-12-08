package com.yilian.orchestra

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

internal const val LIFE_MODEL_VERSION = "robust-v1.1"

internal enum class LifeDomain(val code: String, val label: String) {
    RHYTHM("D01", "生活节律"), SCHEDULE("D02", "时间与日程"), HABIT("D03", "日常行为"),
    LEARNING("D04", "学习与知识"), WORK("D05", "工作与任务"), SPENDING("D06", "消费与预算"),
    TRAVEL("D07", "空间与出行"), SOCIAL("D08", "社交与协作"), DIGITAL("D09", "数字生活"),
    DEVICE("D10", "设备与资源"), INTEREST("D11", "娱乐与兴趣"), ENERGY("D12", "身心与精力"),
    ENVIRONMENT("D13", "环境与外部因素"), KNOWLEDGE("D14", "生活知识与技能"),
    GOALS("D15", "目标与个人准则"), RISK("D16", "安全与风险");
}

internal enum class LifeSource(val wire: String, val label: String) {
    MANUAL("manual", "手动记录"), LOCAL_AGENDA("local_agenda", "本机日程与任务"),
    APP_USAGE("app_usage", "应用使用情况"), SENSEVOICE("sensevoice", "主动语音"),
    SCREEN_OCR("screen_ocr", "截图文字"), SPENDING_IMPORT("spending_import", "消费账单"),
    TRIP("trip", "行程与地点"), LEARNING_FEEDBACK("learning_feedback", "学习反馈"),
    SOCIAL_FEEDBACK("social_feedback", "沟通反馈");
}

internal enum class LifeEvidence(val label: String, val weight: Double) {
    USER_REPORTED("本人记录", 1.0), DIRECT_OBSERVATION("直接观察", 1.0),
    PROXY_OBSERVATION("间接观察", 0.5), PLANNED("已计划", 0.0), OUTCOME("已确认结果", 1.0);
}

internal enum class LifeEventShape { POINT, DURATION, INTERVAL, STATE_CHANGE }
internal enum class LifePrivacy { PRIVATE_LOCAL }

internal object LifeEventTypes {
    const val APP_USAGE = "app_usage"
    const val EXPENSE = "expense"
    const val MONTHLY_BUDGET = "monthly_budget"
    const val AGENDA = "agenda"
    const val TASK = "task"
    const val TRAVEL = "travel"
    const val KNOWLEDGE = "knowledge"
    const val REST_GOAL = "rest_goal"
    const val USAGE_GOAL = "usage_goal"
}

internal data class LifeEvent(
    val eventId: String,
    val domain: LifeDomain,
    val eventType: String,
    val occurredAt: Instant,
    val observedAt: Instant,
    val timezone: ZoneId,
    val sourceType: LifeSource,
    val sourceReference: String,
    val evidenceKind: LifeEvidence,
    val shape: LifeEventShape = LifeEventShape.POINT,
    val endedAt: Instant? = null,
    val value: Double? = null,
    val unit: String? = null,
    val label: String? = null,
    val category: String? = null,
    val confidence: Double = 1.0,
    val consentScope: String = sourceType.wire,
    val privacyClass: LifePrivacy = LifePrivacy.PRIVATE_LOCAL,
    val retentionUntil: Instant? = null,
    val schemaVersion: Int = 1,
) {
    init {
        require(eventId.isNotBlank() && sourceReference.isNotBlank() && eventType.isNotBlank()) { "请填写事件标识、类型和来源。" }
        require(confidence in 0.0..1.0 && (value == null || value.isFinite())) { "请填写有效数值与可信程度。" }
        require(schemaVersion == 1) { "此版本无法读取该事件格式。" }
        require(consentScope == sourceType.wire) { "事件来源与授权范围不一致。" }
        require(occurredAt <= observedAt || evidenceKind == LifeEvidence.PLANNED) { "未来时间只用于计划事件。" }
        require(endedAt == null || endedAt > occurredAt) { "事件结束时间须晚于开始时间。" }
        require(shape != LifeEventShape.INTERVAL || endedAt != null) { "区间事件须有结束时间。" }
        require(shape != LifeEventShape.DURATION || endedAt != null || value != null && value > 0 && unit == "minutes") {
            "持续事件须有结束时间或分钟数。"
        }
        require(retentionUntil == null || retentionUntil > observedAt) { "保留期限须晚于记录时间。" }
    }

    val durationMinutes: Double?
        get() = endedAt?.let { Duration.between(occurredAt, it).toMillis() / 60000.0 }
            ?: value?.takeIf { unit == "minutes" && (shape == LifeEventShape.DURATION || eventType == LifeEventTypes.APP_USAGE || eventType == LifeEventTypes.TRAVEL) }

    val weight: Double get() = confidence * evidenceKind.weight
    val dataProvenance: String get() = when (sourceType) {
        LifeSource.MANUAL, LifeSource.LOCAL_AGENDA, LifeSource.TRIP, LifeSource.LEARNING_FEEDBACK, LifeSource.SOCIAL_FEEDBACK -> "USER_CREATED"
        LifeSource.SPENDING_IMPORT, LifeSource.SENSEVOICE, LifeSource.SCREEN_OCR -> "IMPORTED"
        LifeSource.APP_USAGE -> "SYSTEM_OBSERVED"
    }
}

internal data class LifeConsent(val source: LifeSource, val enabled: Boolean, val updatedAt: Instant)

internal fun canRecordLifeEvent(event: LifeEvent, consent: LifeConsent?): Boolean =
    consent?.let { it.source == event.sourceType && it.enabled } ?: (event.sourceType == LifeSource.MANUAL)

internal data class LifeState(
    val id: String,
    val domain: LifeDomain,
    val key: String,
    val label: String,
    val confidence: Double,
    val validFrom: Instant,
    val validUntil: Instant?,
    val updateRule: LifeStateRule,
    val evidenceIds: List<String>,
)

internal enum class LifeStateRule { MANUAL, REPLACE_BY_NEWER, EXPIRE }

internal enum class LifeMaturity(val label: String) {
    NO_EVIDENCE("无证据"), EARLY_OBSERVATION("初步观察"), EARLY_BASELINE("初步基线"), VERIFIED_ROUTINE("已验证规律")
}

internal data class RobustMeasure(
    val median: Double,
    val mad: Double,
    val lowerQuartile: Double,
    val upperQuartile: Double,
    val ewma: Double,
    val trend: Double,
    val changePoint: Boolean,
)

internal data class RoutineBaseline(
    val id: String,
    val domain: LifeDomain,
    val eventType: String,
    val group: String,
    val sampleCount: Int,
    val completeness: Double,
    val typicalMinute: RobustMeasure?,
    val durationMinutes: RobustMeasure?,
    val value: RobustMeasure?,
    val intervalsMinutes: RobustMeasure?,
    val maturity: LifeMaturity,
    val uncertainty: String,
    val windowStart: Instant,
    val windowEnd: Instant,
    val evidenceIds: List<String>,
    val unit: String?,
    val category: String?,
    val effectiveSamples: Double,
    val weekdayCounts: Map<Int, Int>,
    val hourCounts: Map<Int, Int>,
    val frequencyPerWeek: Double,
    val cumulativeValue: Double?,
    val adjacentTransitions: Map<Pair<String, String>, Int>,
    val observedDays: Int,
    val windowDays: Int,
    val version: String = LIFE_MODEL_VERSION,
    val coverageKnown: Boolean = false,
)

internal enum class LifePreferenceKind { DECLARED, INFERRED, PROHIBITION, GOAL, CONTEXTUAL }

internal object LifePreferenceKeys {
    const val OPPORTUNITIES = "opportunities"
    const val NIGHT_USAGE = "night_usage"
    const val PAUSE_SUGGESTIONS = "pause_suggestions"
}

internal data class LifePreference(
    val id: String,
    val domain: LifeDomain,
    val kind: LifePreferenceKind,
    val key: String,
    val label: String,
    val value: Double? = null,
    val unit: String? = null,
    val context: String? = null,
    val enabled: Boolean = true,
    val evidenceIds: List<String> = emptyList(),
)

internal enum class LifeDependencyKind { EXPLICIT_DEPENDENCY, TEMPORAL_RELATION, OBSERVED_ASSOCIATION, HYPOTHESIZED_RELATION }

internal data class LifeDependency(
    val id: String,
    val fromId: String,
    val toId: String,
    val kind: LifeDependencyKind,
    val label: String,
    val evidenceIds: List<String> = emptyList(),
)

internal enum class LifeKnowledgeStatus(val label: String) {
    UNKNOWN("未知"), UNFAMILIAR("本人表示不熟悉"), LEARNED("已学习"),
    PRACTICED("练习展示理解"), NEEDS_REVIEW("可能需要复习");
}

internal data class LifeKnowledge(
    val id: String,
    val topicId: String,
    val title: String,
    val status: LifeKnowledgeStatus,
    val updatedAt: Instant,
    val evidenceIds: List<String>,
)

internal enum class LifeFindingKind {
    TIME_DEVIATION, VALUE_DEVIATION, JOINT_DEVIATION, TREND_CHANGE, GOAL_CONFLICT, ENVIRONMENT_CONDITION, OPPORTUNITY
}

internal enum class LifePredictionClass(val label: String) {
    STATE_CHECK("状态检查"), ROUTINE_DEVIATION("规律变化"), CONDITIONAL_FORECAST("条件推演"), OPPORTUNITY("机会"),
}

internal fun LifeFindingKind.classification() = when (this) {
    LifeFindingKind.GOAL_CONFLICT -> LifePredictionClass.STATE_CHECK
    LifeFindingKind.ENVIRONMENT_CONDITION -> LifePredictionClass.CONDITIONAL_FORECAST
    LifeFindingKind.OPPORTUNITY -> LifePredictionClass.OPPORTUNITY
    else -> LifePredictionClass.ROUTINE_DEVIATION
}

internal enum class LifeAction { NO_ACTION, REMINDER, RESCHEDULE, REVIEW_BUDGET, LEARN, REVIEW }

internal data class LifePredictionOption(
    val id: String,
    val title: String,
    val cost: String,
    val action: LifeAction,
    val at: Instant? = null,
    val targetId: String? = null,
)

internal data class LifeOutcome(
    val label: String,
    val at: Instant,
    val evidenceIds: List<String>,
)

internal data class LifePrediction(
    val id: String,
    val kind: LifeFindingKind,
    val domains: Set<LifeDomain>,
    val title: String,
    val explanation: String,
    val evidenceIds: List<String>,
    val sampleCount: Int,
    val uncertainty: String,
    val evaluatedAt: Instant,
    val windowStart: Instant,
    val windowEnd: Instant,
    val options: List<LifePredictionOption>,
    val baselineId: String? = null,
    val conditions: List<String> = emptyList(),
    val needsConfirmation: Boolean = false,
    val modelVersion: String = LIFE_MODEL_VERSION,
    val outcome: LifeOutcome? = null,
    val classification: LifePredictionClass = kind.classification(),
)

internal enum class LifeFeedbackKind {
    ACCEPTED, DECLINED, USEFUL, NOT_USEFUL, OUTCOME_CONFIRMED, OUTCOME_MISSED, BAD_TIMING, NOT_APPLICABLE,
}

internal enum class LifePredictionStage(val label: String) {
    PENDING("待查看"), SEEN("已查看"), DECLINED("已拒绝"), AUTHORIZED("已选择方案"), EXECUTED("已执行"),
    EXPIRED("已过期"), INVALIDATED("条件已变化"),
}

internal data class LifePredictionLifecycle(
    val predictionId: String,
    val stage: LifePredictionStage,
    val at: Instant,
    val reason: String? = null,
)

internal data class LifeFeedback(
    val id: String,
    val predictionId: String,
    val kind: LifeFeedbackKind,
    val at: Instant,
    val note: String? = null,
)

internal data class LifeSnapshot(
    val events: List<LifeEvent> = emptyList(),
    val states: List<LifeState> = emptyList(),
    val preferences: List<LifePreference> = emptyList(),
    val dependencies: List<LifeDependency> = emptyList(),
    val knowledge: List<LifeKnowledge> = emptyList(),
    val predictions: List<LifePrediction> = emptyList(),
    val feedback: List<LifeFeedback> = emptyList(),
    val consents: List<LifeConsent> = emptyList(),
    val coverage: List<ObservationCoverage> = emptyList(),
    val interventions: LifeInterventionSettings = LifeInterventionSettings(),
    val notices: List<LifeNotice> = emptyList(),
    val predictionLifecycle: List<LifePredictionLifecycle> = emptyList(),
    val relations: List<LifeRelationCandidate> = emptyList(),
)

internal fun compatibilityPreferences(model: PersonalModel): List<LifePreference> =
    model.records.filter { it.active }.mapNotNull { record ->
        val kind = when (record.kind) {
            PersonalRecordKind.Goal -> LifePreferenceKind.GOAL
            PersonalRecordKind.Rule -> LifePreferenceKind.PROHIBITION
            PersonalRecordKind.Preference -> LifePreferenceKind.DECLARED
            PersonalRecordKind.Observation, PersonalRecordKind.Memory -> return@mapNotNull null
        }
        LifePreference("personal:${record.id}", LifeDomain.GOALS, kind, record.kind.wire, record.content, context = record.target?.wire)
    }

internal val Enum<*>.lifeWire: String get() = name.lowercase(Locale.ROOT)
