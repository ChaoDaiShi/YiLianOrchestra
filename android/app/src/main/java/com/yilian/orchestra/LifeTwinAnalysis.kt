package com.yilian.orchestra

import java.math.BigDecimal
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max

internal const val LIFE_HISTORY_DAYS = 56L
private const val HISTORY_DAYS = LIFE_HISTORY_DAYS
private const val MIN_EFFECTIVE_SAMPLES = 3.0
private val weekend = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)

internal object TemporalFeatureEngine {
    fun analyze(
        events: List<LifeEvent>,
        now: Instant,
        coverage: List<ObservationCoverage> = emptyList(),
    ): List<RoutineBaseline> {
        val start = now.minus(HISTORY_DAYS, ChronoUnit.DAYS)
        val observations = events.observations(start, now)
        val groups = observations.groupBy { Series(it.domain, it.eventType, it.category, it.unit, it.sourceType) }
        val transitions = observations.zipWithNext().groupingBy { (first, second) -> first.eventType to second.eventType }.eachCount()
        return groups.flatMap { (series, records) ->
            val periods = linkedMapOf("all" to records)
            periods += records.groupBy { if (it.local.dayOfWeek in weekend) "weekend" else "weekday" }
            periods += records.groupBy { "day_${it.local.dayOfWeek.value}" }
            val quality = coverageQuality(coverage.filter { it.source == series.source }, start, now,
                records.last().timezone)
            periods.map { (period, sample) -> baseline(series, period, sample, start, now, transitions, quality) }
        }
    }

    private fun baseline(
        series: Series,
        period: String,
        events: List<LifeEvent>,
        start: Instant,
        now: Instant,
        transitions: Map<Pair<String, String>, Int>,
        quality: CoverageQuality,
    ): RoutineBaseline {
        val sampleStart = events.first().occurredAt
        val zone = events.last().timezone
        val firstDate = maxOf(start, sampleStart).atZone(zone).toLocalDate()
        val lastDate = now.atZone(zone).toLocalDate()
        val days = independentDays(events)
        val observedDays = days.size
        val windowDays = eligibleDays(firstDate, lastDate, period)
        val effectiveSamples = days.sumOf(DailyFeature::weight)
        val weights = days.flatMap { day ->
            val total = day.events.sumOf(LifeEvent::weight)
            day.events.map { it.eventId to (it.weight / total * day.weight) }
        }.toMap()
        val hourCounts = events.groupingBy { it.local.hour }.eachCount()
        val weekdayCounts = events.groupingBy { it.local.dayOfWeek.value }.eachCount()
        val typicalMinute = events.map { Sample(it.local.minuteOfDay(), weights.getValue(it.eventId)) }.circularStats()
        val durations = if (series.type == LifeEventTypes.APP_USAGE) days.mapNotNull { day ->
            val intervals = mergeObservationIntervals(day.events.mapNotNull { event ->
                event.endedAt?.let { ObservationInterval(event.occurredAt, it) }
            })
            intervals.takeIf { it.isNotEmpty() }?.let {
                Sample(it.sumOf { interval -> minutes(interval.start, interval.end) }, day.weight)
            }
        }.stats() else events.mapNotNull { row -> row.durationMinutes?.let { Sample(it, weights.getValue(row.eventId)) } }.stats()
        val numericSamples = events.mapNotNull { row -> row.value?.let { Sample(it, weights.getValue(row.eventId)) } }
        val values = numericSamples.stats()
        val intervals = events.zipWithNext().map { (first, second) ->
            Sample(minutes(first.occurredAt, second.occurredAt), minOf(weights.getValue(first.eventId), weights.getValue(second.eventId)))
        }.stats()
        val maturity = when {
            effectiveSamples < MIN_EFFECTIVE_SAMPLES || observedDays < 3 -> LifeMaturity.EARLY_OBSERVATION
            observedDays >= 16 && ChronoUnit.DAYS.between(firstDate, lastDate) >= 28 &&
                effectiveSamples >= 12 && quality.reliability == "high" &&
                stableTail(days.map { it.events.first() }) -> LifeMaturity.VERIFIED_ROUTINE
            else -> LifeMaturity.EARLY_BASELINE
        }
        val uncertainty = when (maturity) {
            LifeMaturity.VERIFIED_ROUTINE -> "最近四次观察与历史时间带相符。"
            LifeMaturity.EARLY_BASELINE -> if (quality.completeness == null) "初步基线，来源覆盖未知。"
                else "初步基线，来源覆盖按成功观测窗口计算。"
            else -> "尚缺少跨日有效记录。"
        }
        return RoutineBaseline(
            stableId("baseline", series, period), series.domain, series.type, period, events.size,
            quality.completeness ?: 0.0,
            typicalMinute, durations, values, intervals, maturity, uncertainty, sampleStart, now,
            events.map(LifeEvent::eventId), series.unit, series.category, effectiveSamples, weekdayCounts, hourCounts,
            events.size * 7.0 / (1 + ChronoUnit.DAYS.between(firstDate, lastDate)),
            events.mapNotNull(LifeEvent::value).takeIf { it.isNotEmpty() }?.sum(),
            transitions.filterKeys { series.type in listOf(it.first, it.second) }, observedDays, windowDays,
            coverageKnown = quality.completeness != null,
        )
    }
}

private data class Series(
    val domain: LifeDomain, val type: String, val category: String?, val unit: String?, val source: LifeSource,
)
private data class Sample(val value: Double, val weight: Double)
private val LifeEvent.local get() = occurredAt.atZone(timezone)
private fun java.time.ZonedDateTime.minuteOfDay() = hour * 60.0 + minute + second / 60.0
private fun minutes(start: Instant, end: Instant): Double = Duration.between(start, end).toMillis() / 60000.0
private fun stableId(vararg fields: Any?) = UUID.nameUUIDFromBytes(fields.joinToString("\u001f").toByteArray(Charsets.UTF_8)).toString()

private fun List<LifeEvent>.observations(start: Instant, now: Instant) = asSequence()
    .filter { it.occurredAt in start..now && it.observedAt <= now && it.weight > 0 &&
        (it.endedAt == null || it.endedAt <= now) && (it.retentionUntil == null || it.retentionUntil > now) &&
        it.shape != LifeEventShape.STATE_CHANGE && it.eventType !in setOf(LifeEventTypes.MONTHLY_BUDGET, LifeEventTypes.REST_GOAL, LifeEventTypes.USAGE_GOAL) }
    .distinctBy(LifeEvent::eventId)
    .distinctBy { listOf(it.sourceType, it.sourceReference, it.eventType, it.occurredAt) }
    .sortedBy(LifeEvent::occurredAt)
    .toList()

private fun eligibleDays(first: LocalDate, last: LocalDate, period: String): Int =
    generateSequence(first) { it.plusDays(1) }.takeWhile { it <= last }.count { day ->
        when (period) {
            "all" -> true
            "weekend" -> day.dayOfWeek in weekend
            "weekday" -> day.dayOfWeek !in weekend
            else -> period == "day_${day.dayOfWeek.value}"
        }
    }.coerceAtLeast(1)

private fun List<Sample>.quantile(fraction: Double): Double {
    val sorted = sortedBy(Sample::value)
    val limit = sorted.sumOf(Sample::weight) * fraction
    var weight = 0.0
    for ((index, sample) in sorted.withIndex()) {
        weight += sample.weight
        if (weight > limit) return sample.value
        if (abs(weight - limit) < 1e-9 && index != sorted.lastIndex) return (sample.value + sorted[index + 1].value) / 2
    }
    return sorted.last().value
}

private fun List<Sample>.stats(): RobustMeasure? {
    if (isEmpty()) return null
    val median = quantile(0.5)
    val mad = map { Sample(abs(it.value - median), it.weight) }.quantile(0.5)
    val q1 = quantile(0.25)
    val q3 = quantile(0.75)
    val older = dropLast(size / 2)
    val newer = takeLast(size / 2)
    val trend = if (size >= 6) newer.quantile(0.5) - older.quantile(0.5) else 0.0
    val olderMedian = older.quantile(0.5)
    val earlierMad = older.map { Sample(abs(it.value - olderMedian), it.weight) }.quantile(0.5)
    val changePoint = size >= 8 && abs(trend) > max(3 * earlierMad, 0.01 * abs(olderMedian)) && abs(trend) > 0
    var ewma = first().value
    drop(1).forEach { ewma += 0.3 * it.weight * (it.value - ewma) }
    return RobustMeasure(median, mad, q1, q3, ewma, trend, changePoint)
}

private fun clockDifference(value: Double, anchor: Double): Double = (value - anchor + 2160) % 1440 - 720
private fun clockMinute(value: Double) = (value % 1440 + 1440) % 1440

private fun List<Sample>.circularStats(): RobustMeasure? {
    if (isEmpty()) return null
    val angle = 2 * Math.PI / 1440
    val x = sumOf { kotlin.math.cos(it.value * angle) * it.weight }
    val y = sumOf { kotlin.math.sin(it.value * angle) * it.weight }
    val anchor = clockMinute(kotlin.math.atan2(y, x) / angle)
    val result = map { Sample(clockDifference(it.value, anchor), it.weight) }.stats() ?: return null
    return result.copy(
        median = clockMinute(result.median + anchor),
        lowerQuartile = clockMinute(result.lowerQuartile + anchor),
        upperQuartile = clockMinute(result.upperQuartile + anchor),
        ewma = clockMinute(result.ewma + anchor),
    )
}

private fun stableTail(events: List<LifeEvent>): Boolean {
    val historical = events.dropLast(4).map { Sample(it.local.minuteOfDay(), it.weight) }.circularStats() ?: return false
    return events.takeLast(4).all {
        abs(clockDifference(it.local.minuteOfDay(), historical.median)) <= max(45.0, 3 * historical.mad)
    }
}

internal object LifeAnomalyDetector {
    fun detect(snapshot: LifeSnapshot, now: Instant, zone: ZoneId): List<LifePrediction> {
        val usable = snapshot.events.observations(now.minus(HISTORY_DAYS, ChronoUnit.DAYS), now)
        val nightGoal = snapshot.preferences.firstOrNull {
            it.enabled && it.kind == LifePreferenceKind.GOAL && it.key == LifePreferenceKeys.NIGHT_USAGE && it.domain == LifeDomain.DIGITAL
        }
        val night = if (nightGoal == null) emptyList() else detectNightUse(usable, nightGoal, now, zone)
        val departures = usable.filter { it.eventType != LifeEventTypes.APP_USAGE }
            .groupBy { Series(it.domain, it.eventType, it.category, it.unit, it.sourceType) }
            .values.mapNotNull { series -> detectDeparture(series, now) }
        val joined = snapshot.dependencies.filter {
            it.kind in setOf(LifeDependencyKind.EXPLICIT_DEPENDENCY, LifeDependencyKind.OBSERVED_ASSOCIATION)
        }.mapNotNull { link ->
            val first = departures.find { it.id == link.fromId || it.evidenceIds.first() == link.fromId }
            val second = departures.find { it.id == link.toId || it.evidenceIds.first() == link.toId }
            if (first == null || second == null || first.domains == second.domains) return@mapNotNull null
            candidate(
                stableId("joint", first.id, second.id), LifeFindingKind.JOINT_DEVIATION, first.domains + second.domains,
                "两个生活维度同时出现变化", "${first.title}；${second.title}。关联依据为「${link.label}」。",
                first.evidenceIds + second.evidenceIds + link.evidenceIds, now, minOf(first.windowStart, second.windowStart), now,
                "两个偏离分别相对各自的个人记录。", listOf("共同出现的变化只能作为关联线索。"), confirm = true,
            )
        }
        val eventsById = usable.associateBy(LifeEvent::eventId)
        val observedAssociations = snapshot.relations.filter {
            it.status == LifeRelationStatus.CONFIRMED && it.kind == LifeRelationKind.REPEATED_SEQUENCE &&
                it.validUntil > now && it.fromDomain != it.toDomain
        }.mapNotNull { relation ->
            val evidence = relation.evidenceIds.mapNotNull(eventsById::get)
            if (evidence.size != relation.evidenceIds.size) return@mapNotNull null
            fun matching(domain: LifeDomain, type: String) = departures.firstOrNull { row ->
                val latest = eventsById[row.evidenceIds.first()] ?: return@firstOrNull false
                latest.domain == domain && latest.eventType == type && evidence.any {
                    it.domain == domain && it.eventType == type && it.category == latest.category
                }
            }
            val first = matching(relation.fromDomain, relation.fromType) ?: return@mapNotNull null
            val second = matching(relation.toDomain, relation.toType) ?: return@mapNotNull null
            val from = eventsById.getValue(first.evidenceIds.first())
            val to = eventsById.getValue(second.evidenceIds.first())
            if (from.local.toLocalDate() != to.local.toLocalDate()) return@mapNotNull null
            candidate(
                stableId("association", relation.id, first.id, second.id), LifeFindingKind.JOINT_DEVIATION,
                first.domains + second.domains, "已确认关联的两类活动都有变化",
                "${first.title}；${second.title}。${relation.explanation}",
                first.evidenceIds + second.evidenceIds + relation.evidenceIds, now, minOf(first.windowStart, second.windowStart),
                now, "这是共同出现的变化。", listOf("两项偏离分别用各自基线判断。"), confirm = true,
            )
        }
        return night + joined + observedAssociations + departures
    }

    private fun detectDeparture(events: List<LifeEvent>, now: Instant): LifePrediction? {
        val recent = events.last()
        if (recent.occurredAt < now.minus(7, ChronoUnit.DAYS) || recent.weight < 0.5) return null
        val history = events.dropLast(1).filter { it.local.toLocalDate() != recent.local.toLocalDate() }
        val baselines = TemporalFeatureEngine.analyze(history, now)
        val byPeriod = baselines.associateBy(RoutineBaseline::group)
        val broad = if (recent.local.dayOfWeek in weekend) "weekend" else "weekday"
        val baseline = listOf("day_${recent.local.dayOfWeek.value}", broad, "all").firstNotNullOfOrNull { period ->
            byPeriod[period]?.takeIf { it.maturity >= LifeMaturity.EARLY_BASELINE }
        } ?: return null
        val value = recent.value
        val normalValue = baseline.value
        val normalTime = baseline.typicalMinute
        val change = when {
            value != null && normalValue != null && abs(value - normalValue.median) > scale(normalValue, abs(normalValue.median) * 0.15) ->
                Triple(LifeFindingKind.VALUE_DEVIATION, "记录的数值出现偏离", "本次 ${format(value)} ${recent.unit.orEmpty()}，个人历史中位数 ${format(normalValue.median)}。")
            normalTime != null && abs(clockDifference(recent.local.minuteOfDay(), normalTime.median)) > scale(normalTime.copy(lowerQuartile = 0.0, upperQuartile = 0.0), 60.0) ->
                Triple(LifeFindingKind.TIME_DEVIATION, "活动时间出现偏离", "本次 ${clockLabel(recent.local.minuteOfDay())}，个人历史典型时间 ${clockLabel(normalTime.median)}。")
            normalValue?.changePoint == true && abs(normalValue.trend) > abs(normalValue.median) * 0.05 ->
                Triple(LifeFindingKind.TREND_CHANGE, "近期数值趋势变化", "窗口后半段中位数变化 ${format(normalValue.trend)} ${recent.unit.orEmpty()}。")
            else -> return null
        }
        return candidate(
            stableId(change.first, recent.eventId, baseline.id), change.first, setOf(recent.domain),
            "${recent.label ?: recent.domain.label} · ${change.second}", "${change.third} 基线来自 ${baseline.sampleCount} 条记录。",
            listOf(recent.eventId) + baseline.evidenceIds, now, baseline.windowStart, recent.occurredAt,
            baseline.uncertainty, listOf("近期记录以已授权的可见来源为范围。"), baseline.id, confirm = true,
        )
    }
}

private data class NightSample(
    val date: LocalDate, val total: Double, val weight: Double, val evidence: List<String>, val open: Boolean,
)
private data class UsageSlice(val from: Instant, val until: Instant, val event: LifeEvent)

private fun detectNightUse(events: List<LifeEvent>, goal: LifePreference, now: Instant, fallbackZone: ZoneId): List<LifePrediction> {
    val usageByZone = events.filter { it.domain == LifeDomain.DIGITAL && it.eventType == LifeEventTypes.APP_USAGE }
        .groupBy(LifeEvent::timezone)
    val zone = usageByZone.entries.maxByOrNull { it.value.last().occurredAt }?.key ?: fallbackZone
    val usage = usageByZone[zone].orEmpty()
    val today = now.atZone(zone).toLocalDate()
    val nights = (0L..HISTORY_DAYS).mapNotNull { offset ->
        val date = today.minusDays(offset)
        val from = date.atTime(22, 0).atZone(zone).toInstant()
        val until = date.plusDays(1).atTime(6, 0).atZone(zone).toInstant()
        if (from >= now) return@mapNotNull null
        val slices = usage.mapNotNull { event ->
            val end = event.endedAt ?: return@mapNotNull null
            val overlapStart = maxOf(from, event.occurredAt)
            val overlapEnd = minOf(until, end, now)
            if (overlapStart < overlapEnd) UsageSlice(overlapStart, overlapEnd, event) else null
        }.sortedBy(UsageSlice::from)
        if (slices.isEmpty()) return@mapNotNull null
        var cursor = from
        val total = slices.sumOf { slice ->
            val value = minutes(maxOf(cursor, slice.from), slice.until).coerceAtLeast(0.0)
            cursor = maxOf(cursor, slice.until)
            value
        }
        NightSample(date, total, slices.maxOf { it.event.weight }, slices.map { it.event.eventId }.distinct(), until > now)
    }.sortedBy(NightSample::date)
    val current = nights.lastOrNull() ?: return emptyList()
    if (ChronoUnit.DAYS.between(current.date, today) > 7) return emptyList()
    val history = nights.dropLast(1).filterNot(NightSample::open)
    val baseline = history.map { Sample(it.total, it.weight) }.stats()
    val enough = history.sumOf(NightSample::weight) >= MIN_EFFECTIVE_SAMPLES
    val deviation = enough && baseline != null && current.total - baseline.median > scale(baseline, 15.0)
    val aboveGoal = goal.value?.takeIf { goal.unit == "minutes" && it >= 0 }?.let { current.total > it } == true
    if (!deviation && !aboveGoal) return emptyList()
    val sample = if (current.open) "当前夜间窗口已观察到至少" else "最近有记录的一晚累计"
    val explanation = if (deviation) {
        "$sample ${format(current.total)} 分钟，早先 ${history.size} 晚的中位数为 ${format(baseline.median)} 分钟。"
    } else "$sample ${format(current.total)} 分钟，超过你设定的 ${format(goal.value!!)} 分钟。"
    val reminder = today.atTime(21, 45).atZone(zone).toInstant().let {
        if (it > now) it else today.plusDays(1).atTime(21, 45).atZone(zone).toInstant()
    }
    val basis = if (deviation) history else emptyList()
    return listOf(candidate(
        stableId("night", current.date, zone.id, goal.id), if (deviation) LifeFindingKind.VALUE_DEVIATION else LifeFindingKind.GOAL_CONFLICT,
        setOf(LifeDomain.DIGITAL), "夜间屏幕使用高于${if (deviation) "近期记录" else "设定目标"}", explanation,
        current.evidence + basis.flatMap(NightSample::evidence) + goal.evidenceIds, now,
        (basis.firstOrNull()?.date ?: current.date).atTime(22, 0).atZone(zone).toInstant(), current.date.plusDays(1).atTime(6, 0).atZone(zone).toInstant(),
        if (current.open) "当前窗口仍在进行。记录可能延迟，累计时长仅为已观察下限。"
        else "基线仅比较同一时区内已记录的夜晚，未记录的夜晚按未知处理。",
        listOf("按 ${zone.id} 的 22:00 至次日 06:00 计算。", "屏幕使用记录无法推断睡眠时间。"),
        if (deviation) "app_usage_night_56d" else null, confirm = true,
        options = listOf(LifePredictionOption("remind", "在 ${reminder.atZone(zone).toLocalTime()} 提醒我复核计划", "只创建一次本机提醒", LifeAction.REMINDER, reminder)),
    ))
}

private fun scale(measure: RobustMeasure, floor: Double) =
    maxOf(4.4478 * measure.mad, 1.5 * (measure.upperQuartile - measure.lowerQuartile), floor)

internal object LifeOpportunityDetector {
    fun detect(snapshot: LifeSnapshot, now: Instant, zone: ZoneId): List<LifePrediction> {
        fun optedIn(domain: LifeDomain): Boolean {
            val settings = snapshot.preferences.filter {
                it.enabled && it.key == LifePreferenceKeys.OPPORTUNITIES && it.domain in setOf(domain, LifeDomain.GOALS)
            }
            return settings.none { it.kind == LifePreferenceKind.PROHIBITION } && settings.any { it.kind == LifePreferenceKind.DECLARED }
        }
        val schedule = upcoming(snapshot.events, now)
        val windows = if (!optedIn(LifeDomain.SCHEDULE)) emptyList() else schedule.zipWithNext().mapNotNull { (first, second) ->
            val from = first.endedAt ?: return@mapNotNull null
            val until = second.occurredAt
            if (from < now || minutes(from, until) < 60 || from.atZone(zone).toLocalDate() != until.atZone(zone).toLocalDate()) return@mapNotNull null
            if (schedule.any { it.occurredAt < until && it.endedAt?.let { end -> end > from } == true }) return@mapNotNull null
            candidate(
                stableId("free", first.eventId, second.eventId), LifeFindingKind.OPPORTUNITY, setOf(LifeDomain.SCHEDULE),
                "已记录日程之间有空档", "从 ${from.atZone(zone).toLocalTime()} 到 ${until.atZone(zone).toLocalTime()} 有 ${format(minutes(from, until))} 分钟。",
                listOf(first.eventId, second.eventId), now, from, until, "基于已收录日程，等待本人确认其他安排。",
                confirm = true, options = listOf(LifePredictionOption("reserve", "届时提醒我利用空档", "需确认这段时间可用", LifeAction.REMINDER, from)),
            )
        }
        val study = snapshot.knowledge.filter { it.status == LifeKnowledgeStatus.NEEDS_REVIEW && optedIn(LifeDomain.KNOWLEDGE) }
            .map { item ->
                candidate(stableId("review", item.id, item.updatedAt), LifeFindingKind.OPPORTUNITY, setOf(LifeDomain.KNOWLEDGE),
                    "可复习「${item.title}」", "该条目已记录为可能需要复习。", item.evidenceIds, now, item.updatedAt, now,
                    "来自本人学习记录。", options = listOf(LifePredictionOption("study", "打开相关知识", "使用当前知识条目", LifeAction.LEARN, targetId = item.topicId)))
            }
        return windows + study
    }
}

internal object LifeForecastEngine {
    fun evaluate(snapshot: LifeSnapshot, now: Instant, zone: ZoneId = ZoneId.systemDefault()): List<LifePrediction> {
        if (snapshot.preferences.any { it.enabled && it.key == LifePreferenceKeys.PAUSE_SUGGESTIONS }) return emptyList()
        val events = snapshot.events.filter { it.observedAt <= now && (it.retentionUntil == null || it.retentionUntil > now) }
        val input = snapshot.copy(events = events)
        return (scheduleConflicts(input, now, zone) + budgetConflicts(events, now, zone) +
            environmentConditions(input, now) + LifeAnomalyDetector.detect(input, now, zone) +
            LifeOpportunityDetector.detect(input, now, zone))
            .distinctBy(LifePrediction::id).filterNot { prediction ->
                snapshot.feedback.any { it.predictionId == prediction.id && it.kind in setOf(
                    LifeFeedbackKind.ACCEPTED, LifeFeedbackKind.DECLINED, LifeFeedbackKind.BAD_TIMING, LifeFeedbackKind.NOT_APPLICABLE,
                ) }
            }
    }
}

private fun budgetConflicts(events: List<LifeEvent>, now: Instant, zone: ZoneId): List<LifePrediction> {
    val today = now.atZone(zone).toLocalDate()
    val month = today.withDayOfMonth(1)
    val start = month.atStartOfDay(zone).toInstant()
    val budgets = events.filter { it.domain == LifeDomain.SPENDING && it.eventType == LifeEventTypes.MONTHLY_BUDGET &&
        it.occurredAt <= now && it.evidenceKind == LifeEvidence.USER_REPORTED && it.value != null && it.value > 0 &&
        !it.unit.isNullOrBlank() }
        .sortedByDescending(LifeEvent::occurredAt).distinctBy { it.category to it.unit }
    val expenses = events.observations(start, now).filter {
        it.domain == LifeDomain.SPENDING && it.eventType == LifeEventTypes.EXPENSE && it.evidenceKind != LifeEvidence.PROXY_OBSERVATION
    }
    return budgets.mapNotNull { budget ->
        val matching = expenses.filter { it.unit == budget.unit && (budget.category == null || it.category == budget.category) }
        val sum = matching.mapNotNull { it.value?.let(BigDecimal::valueOf) }.fold(BigDecimal.ZERO, BigDecimal::add)
        val limit = BigDecimal.valueOf(budget.value!!)
        val progress = today.dayOfMonth.toDouble() / today.lengthOfMonth()
        val isOver = sum >= limit
        val leading = matching.map { it.occurredAt.atZone(zone).toLocalDate() }.distinct().size >= 3 &&
            sum.toDouble() / limit.toDouble() - progress >= 0.2
        if (!isOver && !leading) return@mapNotNull null
        val title = "${budget.category ?: "本月"}${if (isOver) "支出达到预算线" else "已记录支出快于均匀预算进度"}"
        val details = "已记录 ${sum.stripTrailingZeros().toPlainString()} ${budget.unit}，预算 ${format(limit.toDouble())}，剩余 ${limit.subtract(sum).stripTrailingZeros().toPlainString()}。"
        candidate(
            stableId("budget", budget.eventId, month, isOver), LifeFindingKind.GOAL_CONFLICT, setOf(LifeDomain.SPENDING), title, details,
            listOf(budget.eventId) + matching.map(LifeEvent::eventId), now, start, now, "依据本地已有账目；缺漏的账目会改变余额。",
            listOf("仅合并同币种、同口径的已记录支出。", "月内均匀分配只用于对照。"), confirm = true,
            options = listOf(LifePredictionOption("review", "检查本月账目与分类预算", "由本人核对账目", LifeAction.REVIEW_BUDGET)),
        )
    }
}

private fun upcoming(events: List<LifeEvent>, now: Instant) = events.filter {
    it.evidenceKind == LifeEvidence.PLANNED && it.endedAt != null && it.endedAt > now &&
    it.occurredAt < now.plus(2, ChronoUnit.DAYS) &&
        it.eventType in setOf(LifeEventTypes.AGENDA, LifeEventTypes.TASK, LifeEventTypes.REST_GOAL)
}.sortedBy(LifeEvent::occurredAt)

private data class ReservedTime(val event: LifeEvent, val from: Instant, val trip: LifeEvent?)

private fun scheduleConflicts(snapshot: LifeSnapshot, now: Instant, zone: ZoneId): List<LifePrediction> {
    val schedule = upcoming(snapshot.events, now)
    val indexed = snapshot.events.associateBy(LifeEvent::eventId)
    val dependencyLinks = snapshot.dependencies.filter {
        it.kind in setOf(LifeDependencyKind.EXPLICIT_DEPENDENCY, LifeDependencyKind.TEMPORAL_RELATION)
    }.groupBy(LifeDependency::fromId)
    val reservations = schedule.map { event ->
        val trip = dependencyLinks[event.eventId].orEmpty().mapNotNull { indexed[it.toId] }.firstOrNull {
            it.domain == LifeDomain.TRAVEL && it.eventType == LifeEventTypes.TRAVEL && it.evidenceKind != LifeEvidence.PROXY_OBSERVATION &&
                it.durationMinutes?.let { duration -> duration > 0 && duration <= 24 * 60 } == true
        }
        val before = trip?.durationMinutes?.let { event.occurredAt.minusSeconds((it * 60).toLong()) } ?: event.occurredAt
        ReservedTime(event, before, trip)
    }
    return reservations.flatMapIndexed { index, first ->
        reservations.drop(index + 1).mapNotNull { second ->
            val overlapStart = maxOf(first.from, second.from)
            val start = maxOf(overlapStart, now)
            val end = minOf(first.event.endedAt!!, second.event.endedAt!!)
            if (start >= end) return@mapNotNull null
            val events = listOfNotNull(first.event, second.event, first.trip, second.trip).distinctBy(LifeEvent::eventId)
            val trips = events.filter { it.domain == LifeDomain.TRAVEL }
            val scheduledOverlap = maxOf(first.event.occurredAt, second.event.occurredAt, now) < end
            val conditional = !scheduledOverlap && trips.isNotEmpty() && start > now
            val subjects = listOf(first.event, second.event).joinToString("、") { it.label ?: it.domain.label }
            val conflict = "${start.atZone(zone).toLocalTime()} 到 ${end.atZone(zone).toLocalTime()} 共重叠 ${format(minutes(start, end))} 分钟。"
            val explanation = if (trips.isEmpty()) "${subjects}。${conflict}"
            else if (conditional) "${subjects}。若按已登记的路程用时出行，${conflict}"
            else "${subjects}。已计入明确关联的路程用时。${conflict}"
            val participants = listOf(first, second)
            val move = participants.firstOrNull { it.event.eventType == LifeEventTypes.TASK }
                ?: participants.firstOrNull { it.event.eventType == LifeEventTypes.AGENDA }
            val slot = move?.let {
                val otherEnd = participants.first { it != move }.event.endedAt!!
                earliestReschedule(move, maxOf(now, otherEnd), now.plus(2, ChronoUnit.DAYS), reservations)
            }
            val options = listOfNotNull(slot?.at?.let { available ->
                LifePredictionOption(
                    "move", "考虑移到 ${available.atZone(zone).toLocalTime()}", "基于当前登记的时间，需要本人确认",
                    LifeAction.RESCHEDULE, available, move?.event?.eventId,
                )
            })
            candidate(
                stableId("schedule", events.map(LifeEvent::eventId).sorted(), overlapStart, end, slot?.at), LifeFindingKind.GOAL_CONFLICT,
                events.mapTo(linkedSetOf(), LifeEvent::domain), "未来两天的安排有时间重叠", explanation,
                events.map(LifeEvent::eventId) + slot?.checkedEventIds.orEmpty(), now, start, end, "基于登记的日程与通勤时间。",
                listOfNotNull("课表、任务状态或路况变化时需重新核对。",
                    if (slot != null && slot.at == null) "当前登记的安排中，未来两天没有完整可用的调整时段。" else null),
                confirm = true,
                options = options, classification = if (conditional) LifePredictionClass.CONDITIONAL_FORECAST
                    else LifePredictionClass.STATE_CHECK,
            )
        }
    }
}

private data class RescheduleSlot(val at: Instant?, val checkedEventIds: List<String>)

private fun earliestReschedule(
    move: ReservedTime,
    start: Instant,
    horizon: Instant,
    reservations: List<ReservedTime>,
): RescheduleSlot {
    val commute = Duration.between(move.from, move.event.occurredAt)
    val required = Duration.between(move.from, move.event.endedAt!!)
    var available = start
    val checked = mutableListOf<String>()
    for (other in reservations.filter { it.event.eventId != move.event.eventId }.sortedBy(ReservedTime::from)) {
        val occupiedUntil = other.event.endedAt!!
        if (occupiedUntil <= available) continue
        checked += other.event.eventId
        other.trip?.let { checked += it.eventId }
        if (available.plus(required) <= other.from) break
        available = occupiedUntil
    }
    return RescheduleSlot(available.plus(commute).takeIf { available.plus(required) <= horizon }, checked)
}

private fun environmentConditions(snapshot: LifeSnapshot, now: Instant): List<LifePrediction> {
    val scheduled = upcoming(snapshot.events, now).associateBy(LifeEvent::eventId)
    val conditions = snapshot.events.filter {
        it.domain == LifeDomain.ENVIRONMENT && it.evidenceKind != LifeEvidence.PROXY_OBSERVATION && !it.label.isNullOrBlank() &&
            (it.endedAt != null || it.retentionUntil != null)
    }.associateBy(LifeEvent::eventId)
    return snapshot.dependencies.filter { it.kind == LifeDependencyKind.EXPLICIT_DEPENDENCY }.mapNotNull { link ->
        val event = scheduled[link.fromId] ?: return@mapNotNull null
        val condition = conditions[link.toId] ?: return@mapNotNull null
        val until = condition.endedAt ?: condition.retentionUntil ?: return@mapNotNull null
        if (condition.occurredAt >= event.endedAt!! || until <= event.occurredAt) return@mapNotNull null
        candidate(
            stableId("environment", link.id, event.eventId, condition.eventId), LifeFindingKind.ENVIRONMENT_CONDITION,
            setOf(event.domain, condition.domain), "外部条件可能影响「${event.label ?: event.domain.label}」",
            "${condition.label}；你登记的关联为「${link.label}」。", listOf(event.eventId, condition.eventId) + link.evidenceIds, now,
            event.occurredAt, event.endedAt, "需复核已登记的外部条件是否仍有效。", confirm = true,
        )
    }
}

private fun candidate(
    id: String, kind: LifeFindingKind, domains: Set<LifeDomain>, title: String, explanation: String,
    evidence: List<String>, now: Instant, start: Instant, end: Instant, uncertainty: String,
    conditions: List<String> = emptyList(), baselineId: String? = null, confirm: Boolean = false,
    options: List<LifePredictionOption> = listOf(LifePredictionOption("review", "查看记录并核对变化", "由本人核对", LifeAction.REVIEW)),
    classification: LifePredictionClass = kind.classification(),
): LifePrediction {
    val ids = evidence.distinct()
    return LifePrediction(id, kind, domains, title, explanation, ids, ids.size, uncertainty, now, start, end,
        options + LifePredictionOption("none", "暂不处理", "保持当前安排", LifeAction.NO_ACTION), baselineId, conditions, confirm,
        classification = classification)
}

private fun format(number: Double) = BigDecimal.valueOf(number).setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
private fun clockLabel(minute: Double) = LocalTime.ofSecondOfDay((clockMinute(minute) * 60).toLong()).withSecond(0).toString()
