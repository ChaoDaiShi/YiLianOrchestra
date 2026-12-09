package com.yilian.orchestra

import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

internal data class ObligationStep(
    val id: String,
    val title: String,
    val minutes: Long,
    val dependsOn: Set<String> = emptySet(),
    val completed: Boolean = false,
    val resource: String = "",
    val location: String = "",
    val proofIds: Set<String> = emptySet(),
)

internal data class ObligationBusy(val id: String, val title: String, val start: Instant, val end: Instant)

internal data class ObligationRoute(
    val minutes: Long,
    val mode: String,
    val fetchedAt: Instant,
    val origin: String,
    val destination: String,
    val navigation: String = "",
    val receivedAt: Instant? = null,
)

private val routeFreshness = Duration.ofMinutes(15)
private val maxServerAhead = Duration.ofSeconds(30)

internal fun routeExpiresAt(fetchedAt: Instant, receivedAt: Instant?): Instant =
    minOf(fetchedAt, receivedAt ?: fetchedAt).plus(routeFreshness)

internal fun routeFreshAt(fetchedAt: Instant, receivedAt: Instant?, now: Instant): Boolean {
    val received = receivedAt ?: fetchedAt
    return now >= received && now < routeExpiresAt(fetchedAt, receivedAt) &&
        fetchedAt <= received.plus(maxServerAhead)
}

internal data class ObligationPlanningInput(
    val now: Instant,
    val notBefore: Instant?,
    val deadline: Instant?,
    val arrival: Instant?,
    val preparationMinutes: Long,
    val bufferMinutes: Long,
    val route: ObligationRoute?,
    val routeRequired: Boolean,
    val steps: List<ObligationStep>,
    val busy: List<ObligationBusy>,
    val availableResources: Set<String>? = null,
    val interStepRoutes: List<ObligationRoute> = emptyList(),
    val destination: String? = null,
    val startLocation: String? = null,
)

internal data class ObligationPlanningIssue(
    val code: String,
    val message: String,
    val stepIds: Set<String> = emptySet(),
    val busyIds: Set<String> = emptySet(),
)

internal data class ObligationPlacement(val stepId: String, val start: Instant, val end: Instant)
internal data class ObligationTransfer(val route: ObligationRoute, val start: Instant, val end: Instant)

internal data class ObligationPlanningResult(
    val feasible: Boolean,
    val placements: List<ObligationPlacement> = emptyList(),
    val readyStepIds: List<String> = emptyList(),
    val latestStart: Instant? = null,
    val latestDeparture: Instant? = null,
    val preparationAt: Instant? = null,
    val estimatedFinish: Instant? = null,
    val slackMinutes: Long? = null,
    val conflictingBusyIds: Set<String> = emptySet(),
    val issues: List<ObligationPlanningIssue> = emptyList(),
    val estimatedArrival: Instant? = null,
    val transfers: List<ObligationTransfer> = emptyList(),
    val busyEvidenceIds: Set<String> = emptySet(),
)

internal object ObligationPlanner {
    private const val SEARCH_STATES = 20_000

    fun graphIssue(steps: List<ObligationStep>): ObligationPlanningIssue? {
        val ids = steps.map(ObligationStep::id).toSet()
        if (ids.size != steps.size || steps.any { it.id.isBlank() || it.title.isBlank() || it.minutes <= 0 }) {
            return ObligationPlanningIssue("INVALID_STEP", "每个步骤需要独立标识、名称和正数耗时。")
        }
        val missing = steps.filter { it.dependsOn.any { id -> id !in ids } }
        if (missing.isNotEmpty()) {
            return ObligationPlanningIssue("MISSING_DEPENDENCY", "存在已经移除或尚未创建的前置步骤。", idsOf(missing))
        }
        val dependents = dependents(steps)
        val remaining = steps.associate { it.id to it.dependsOn.size }.toMutableMap()
        val ready = ArrayDeque(steps.filter { it.dependsOn.isEmpty() }.map(ObligationStep::id))
        while (ready.isNotEmpty()) {
            val id = ready.removeFirst()
            remaining.remove(id)
            for (dependent in dependents[id].orEmpty()) {
                val count = checkNotNull(remaining[dependent]) - 1
                remaining[dependent] = count
                if (count == 0) ready.addLast(dependent)
            }
        }
        if (remaining.isNotEmpty()) {
            return ObligationPlanningIssue("DEPENDENCY_CYCLE", "存在循环依赖，相关步骤无法排序。", remaining.keys.toSet())
        }
        val completed = steps.filter(ObligationStep::completed).mapTo(mutableSetOf(), ObligationStep::id)
        val incompletePrerequisites = steps.filter { it.completed && !completed.containsAll(it.dependsOn) }
        if (incompletePrerequisites.isNotEmpty()) {
            return ObligationPlanningIssue("PREREQUISITE_INCOMPLETE", "请先完成前置步骤，再确认相关步骤完成。", idsOf(incompletePrerequisites))
        }
        return null
    }

    fun plan(input: ObligationPlanningInput): ObligationPlanningResult {
        graphIssue(input.steps)?.let { return failure(it) }
        val start = maxOf(input.now, input.notBefore ?: input.now)
        val end = input.arrival ?: input.deadline
            ?: return failure(ObligationPlanningIssue("MISSING_END_TIME", "请先核对确切的截止时间或要求到达时间。"))
        if (end < start || input.deadline?.isBefore(start) == true) {
            return failure(ObligationPlanningIssue("WINDOW_PASSED", "计划时间已过，请调整开始时间或核对要求。"))
        }
        if (input.preparationMinutes !in 0..1_440 || input.bufferMinutes !in 0..1_440 ||
            input.busy.any { it.end <= it.start }) {
            return failure(ObligationPlanningIssue("INVALID_TIME", "请核对准备、缓冲时间和日程时间段。"))
        }
        val remaining = input.steps.filterNot(ObligationStep::completed)
        val pendingIds = idsOf(remaining)
        val unavailable = remaining.filter { it.resource.isNotBlank() && it.resource.trim() !in input.availableResources.orEmpty() }
        if (unavailable.isNotEmpty()) {
            return failure(ObligationPlanningIssue("RESOURCE_REQUIRED",
                "请确认资源可用：${unavailable.map { it.resource.trim() }.distinct().joinToString("、")}。", idsOf(unavailable)))
        }
        val route = input.route
        if (input.routeRequired && route == null) {
            return failure(ObligationPlanningIssue("ROUTE_REQUIRED", "缺少已查询的路线，暂不能计算出发时间。"))
        }
        if (route != null) {
            if (input.arrival == null || (input.destination?.isNotBlank() == true && input.destination.trim() != route.destination.trim())) {
                return failure(ObligationPlanningIssue("ROUTE_MISMATCH", "请核对要求到达时间和目的地，再查询路线。"))
            }
            if (!route.validAt(input.now)) {
                return failure(ObligationPlanningIssue("ROUTE_STALE", "路线时效或字段不满足要求，请重新查询。"))
            }
        }
        val relevantBusy = input.busy.filter { it.start < end && it.end > start }
        val busyIds = relevantBusy.mapTo(linkedSetOf(), ObligationBusy::id)
        val reservedMinutes = input.preparationMinutes + input.bufferMinutes + (route?.minutes ?: 0)
        val tail = Axis(forward = false, relevantBusy).place(end, reservedMinutes, start)
            ?: return failure(noTime(pendingIds, busyIds))
        val workEnd = minOf(tail.start, input.deadline ?: tail.start)
        val minutesAvailable = Duration.between(start, workEnd).toMinutes()
        if (remaining.any { it.minutes > minutesAvailable } || workEnd < start) return failure(noTime(pendingIds, busyIds))
        val paths = input.interStepRoutes.filter { it.validAt(input.now) }.sortedWith(
            compareBy(ObligationRoute::minutes, ObligationRoute::mode).thenByDescending(ObligationRoute::fetchedAt),
        ).associateByFirst { it.origin.trim() to it.destination.trim() }
        val initialPlace = input.startLocation.orEmpty().trim()
        val endPlace = route?.origin.orEmpty().trim()
        val forward = Packing(
            steps = remaining, prerequisites = remaining.associate { it.id to it.dependsOn.intersect(pendingIds) },
            routes = paths, axis = Axis(forward = true, relevantBusy), until = workEnd, target = endPlace,
            optimize = false,
        )
        val earliest = forward.run(start, initialPlace) ?: return failure(
            when {
                forward.limited -> ObligationPlanningIssue("SEARCH_LIMIT", "此次未能判定所有候选顺序，当前没有可应用的计划。", pendingIds, busyIds)
                forward.missingTransition -> ObligationPlanningIssue("STEP_ROUTE_REQUIRED", "步骤间地点不同，需要查询对应方向的路线。", pendingIds)
                else -> noTime(pendingIds, busyIds)
            },
        )
        val backward = Packing(
            steps = remaining, prerequisites = dependents(remaining),
            routes = paths, axis = Axis(forward = false, relevantBusy), until = start, target = initialPlace,
            optimize = true,
        )
        val backwardPlan = backward.run(workEnd, endPlace)
        val latestStart = backwardPlan?.cursor?.takeUnless { backward.limited }
            ?.takeIf { remaining.isNotEmpty() || reservedMinutes > 0 }
        val ready = remaining.filter { it.dependsOn.none(pendingIds::contains) }.map(ObligationStep::id)
        val plannedDeparture = route?.let { tail.start.plus(input.preparationMinutes, ChronoUnit.MINUTES) }
        val estimatedArrival = plannedDeparture?.plus(checkNotNull(route).minutes, ChronoUnit.MINUTES)
        val estimatedFinish = estimatedArrival
            ?: tail.start.plus(input.preparationMinutes, ChronoUnit.MINUTES).takeIf { input.preparationMinutes > 0 }
            ?: earliest.cursor.takeIf { remaining.isNotEmpty() || earliest.transfers.isNotEmpty() }
        val earliestStart = (earliest.placements.map(ObligationPlacement::start) + earliest.transfers.map(ObligationTransfer::start)).minOrNull()
            ?: tail.start
        return ObligationPlanningResult(
            feasible = true,
            placements = earliest.placements,
            readyStepIds = ready,
            latestStart = latestStart,
            latestDeparture = plannedDeparture,
            preparationAt = tail.start.takeIf { input.preparationMinutes > 0 },
            estimatedFinish = estimatedFinish,
            slackMinutes = latestStart?.let { Duration.between(earliestStart, it).toMinutes().coerceAtLeast(0) },
            issues = if (backward.limited) listOf(
                ObligationPlanningIssue("LATEST_START_UNDETERMINED", "已有可行安排，最新可开始时点尚未判定。"),
            ) else emptyList(),
            estimatedArrival = estimatedArrival,
            transfers = earliest.transfers,
            busyEvidenceIds = busyIds,
        )
    }

    private fun noTime(stepIds: Set<String>, busyIds: Set<String>): ObligationPlanningIssue =
        if (busyIds.isEmpty()) ObligationPlanningIssue("INSUFFICIENT_TIME", "剩余时间无法容纳步骤、准备和行程。", stepIds)
        else ObligationPlanningIssue("SCHEDULE_CONFLICT", "已占用时段切分了计划窗口，可用时间无法容纳全部行动。", stepIds, busyIds)

    private fun failure(issue: ObligationPlanningIssue) =
        ObligationPlanningResult(feasible = false, conflictingBusyIds = issue.busyIds, issues = listOf(issue))

    private fun ObligationRoute.validAt(now: Instant): Boolean =
        minutes in 1..1_440 && mode.isNotBlank() && origin.isNotBlank() && destination.isNotBlank() &&
            routeFreshAt(fetchedAt, receivedAt, now)

    private fun idsOf(steps: List<ObligationStep>) = steps.mapTo(linkedSetOf(), ObligationStep::id)

    private fun dependents(steps: List<ObligationStep>): Map<String, Set<String>> =
        buildMap<String, MutableSet<String>> {
            for (step in steps) for (dependency in step.dependsOn) {
                getOrPut(dependency) { linkedSetOf() }.add(step.id)
            }
        }

    private fun <T, K> Iterable<T>.associateByFirst(key: (T) -> K): Map<K, T> = buildMap {
        for (value in this@associateByFirst) putIfAbsent(key(value), value)
    }

    private data class Slot(val start: Instant, val end: Instant)

    private class Axis(val forward: Boolean, busy: List<ObligationBusy>) {
        private val ordered = if (forward) busy.sortedBy(ObligationBusy::start) else busy.sortedByDescending(ObligationBusy::end)

        fun advance(at: Instant, minutes: Long): Instant = at.plus(if (forward) minutes else -minutes, ChronoUnit.MINUTES)
        fun exceeds(time: Instant, bound: Instant): Boolean = if (forward) time > bound else time < bound
        fun next(slot: Slot): Instant = if (forward) slot.end else slot.start

        fun place(at: Instant, minutes: Long, limit: Instant): Slot? {
            if (exceeds(at, limit)) return null
            if (minutes == 0L) return Slot(at, at)
            var cursor = at
            for (block in ordered) {
                if (minutes > Duration.between(cursor, limit).abs().toMinutes()) return null
                val other = advance(cursor, minutes)
                val start = minOf(cursor, other)
                val end = maxOf(cursor, other)
                if (end > block.start && start < block.end) cursor = if (forward) block.end else block.start
                if (exceeds(cursor, limit)) return null
            }
            if (minutes > Duration.between(cursor, limit).abs().toMinutes()) return null
            val other = advance(cursor, minutes)
            return Slot(minOf(cursor, other), maxOf(cursor, other))
        }
    }

    private data class Packed(
        val cursor: Instant,
        val placements: List<ObligationPlacement>,
        val transfers: List<ObligationTransfer>,
    )

    private data class SearchState(val done: Set<String>, val place: String)

    private class Packing(
        private val steps: List<ObligationStep>,
        private val prerequisites: Map<String, Set<String>>,
        private val routes: Map<Pair<String, String>, ObligationRoute>,
        private val axis: Axis,
        private val until: Instant,
        private val target: String,
        private val optimize: Boolean,
    ) {
        private var best: Packed? = null
        private var examined = 0
        private val seen = mutableMapOf<SearchState, Instant>()
        private val placements = mutableListOf<ObligationPlacement>()
        private val transfers = mutableListOf<ObligationTransfer>()
        var limited = false
            private set
        var missingTransition = false
            private set

        fun run(cursor: Instant, place: String): Packed? {
            search(cursor, place, emptySet())
            return best
        }

        private fun search(cursor: Instant, place: String, done: Set<String>) {
            if (limited || (!optimize && best != null)) return
            val state = SearchState(done, place)
            val previous = seen[state]
            if (previous != null && !axis.exceeds(previous, cursor)) return
            val limit = best?.cursor ?: until
            if (axis.exceeds(cursor, limit)) return
            val capacity = Duration.between(cursor, limit).abs().toMinutes()
            var minimumRemainingMinutes = 0L
            for (step in steps) if (step.id !in done) {
                if (step.minutes > capacity - minimumRemainingMinutes) return
                minimumRemainingMinutes += step.minutes
            }
            // The total duration is a lower bound. No route or calendar can make a partial plan faster.
            if (best != null && !axis.exceeds(limit, axis.advance(cursor, minimumRemainingMinutes))) return
            if (++examined > SEARCH_STATES) {
                limited = true
                return
            }
            seen[state] = cursor
            if (done.size == steps.size) {
                val moved = move(cursor, place, target) ?: return
                val time = moved.first
                if (best == null || axis.exceeds(checkNotNull(best).cursor, time)) {
                    best = Packed(time, placements.toList(), transfers.toList() + listOfNotNull(moved.second))
                }
                return
            }

            val options = steps.filter { it.id !in done && done.containsAll(prerequisites[it.id].orEmpty()) }
            for (step in options) {
                val location = step.location.trim().ifBlank { place }
                val (afterTravel, leg) = move(cursor, place, location) ?: continue
                val span = axis.place(afterTravel, step.minutes, limit) ?: continue
                placements.add(ObligationPlacement(step.id, span.start, span.end))
                leg?.let(transfers::add)
                search(axis.next(span), location, done + step.id)
                placements.removeAt(placements.lastIndex)
                if (leg != null) transfers.removeAt(transfers.lastIndex)
                if (limited || (!optimize && best != null)) return
            }
        }

        private fun move(cursor: Instant, from: String, to: String): Pair<Instant, ObligationTransfer?>? {
            if (from.isBlank() || to.isBlank() || from == to) return cursor to null
            val route = routes[if (axis.forward) from to to else to to from]
            if (route == null) {
                missingTransition = true
                return null
            }
            val time = axis.place(cursor, route.minutes, until) ?: return null
            return axis.next(time) to ObligationTransfer(route, time.start, time.end)
        }
    }
}
