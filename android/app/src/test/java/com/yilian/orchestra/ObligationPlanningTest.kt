package com.yilian.orchestra

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ObligationPlanningTest {
    private fun at(value: String) = Instant.parse("2026-12-10T${value}:00Z")

    private fun input(
        steps: List<ObligationStep>,
        busy: List<ObligationBusy> = emptyList(),
        deadline: Instant? = at("12:00"),
    ) = ObligationPlanningInput(
        now = at("09:00"), notBefore = null, deadline = deadline, arrival = null,
        preparationMinutes = 0, bufferMinutes = 0, route = null, routeRequired = false,
        steps = steps, busy = busy,
    )

    @Test fun doesNotReplaceMissingOrAmbiguousDeadlineWithMidnight() {
        val result = ObligationPlanner.plan(input(listOf(ObligationStep("a", "准备报告", 30)), deadline = null))
        assertFalse(result.feasible)
        assertEquals("MISSING_END_TIME", result.issues.single().code)
        assertNull(result.latestStart)
    }

    @Test fun rejectsUnknownAndCyclicDependencies() {
        val a = ObligationStep("a", "准备材料", 30, setOf("b"))
        assertEquals("MISSING_DEPENDENCY", ObligationPlanner.graphIssue(listOf(a))?.code)
        val b = ObligationStep("b", "提交材料", 15, setOf("a"))
        val issue = ObligationPlanner.graphIssue(listOf(a, b))
        assertEquals("DEPENDENCY_CYCLE", issue?.code)
        assertEquals(setOf("a", "b"), issue?.stepIds)
    }

    @Test fun placesDependenciesAroundKnownCourseAndReadsBackLatestStart() {
        val result = ObligationPlanner.plan(input(
            listOf(ObligationStep("report", "写报告", 30), ObligationStep("upload", "提交", 15, setOf("report"))),
            listOf(ObligationBusy("class", "课程", at("09:15"), at("10:00"))),
        ))
        assertTrue(result.feasible)
        assertEquals(listOf("report"), result.readyStepIds)
        assertEquals(at("10:00"), result.placements[0].start)
        assertEquals(at("10:30"), result.placements[1].start)
        assertEquals(at("10:45"), result.estimatedFinish)
        assertEquals(at("11:15"), result.latestStart)
        assertEquals(75L, result.slackMinutes)
    }

    @Test fun canChooseAValidOrderWhenTheInputOrderWouldMissAnEarlierGap() {
        val result = ObligationPlanner.plan(input(
            listOf(ObligationStep("large", "写作", 60), ObligationStep("small", "整理", 30)),
            listOf(ObligationBusy("class", "课程", at("09:30"), at("11:00"))),
        ))
        assertTrue(result.feasible)
        assertEquals(listOf("small", "large"), result.placements.map { it.stepId })
        assertEquals(at("09:00"), result.latestStart)
    }

    @Test fun reportsOnlyScheduleConflictsWithinThePlanningWindow() {
        val result = ObligationPlanner.plan(input(
            listOf(ObligationStep("a", "写作", 90)),
            listOf(
                ObligationBusy("school", "上课", at("09:40"), at("11:10")),
                ObligationBusy("later", "晚课", at("15:00"), at("16:00")),
            ),
        ))
        assertFalse(result.feasible)
        assertEquals(setOf("school"), result.conflictingBusyIds)
        assertEquals("SCHEDULE_CONFLICT", result.issues.single().code)
    }

    @Test fun departureAndPreparationUseProviderTravelEstimate() {
        val result = ObligationPlanner.plan(input(emptyList()).copy(
            arrival = at("11:00"), preparationMinutes = 15, bufferMinutes = 10,
            route = ObligationRoute(25, "walking", at("08:56"), "宿舍", "实验楼"),
            routeRequired = true, destination = "实验楼",
        ))
        assertTrue(result.feasible)
        assertEquals(at("10:25"), result.latestDeparture)
        assertEquals(at("10:10"), result.preparationAt)
        assertEquals(at("10:50"), result.estimatedArrival)
    }

    @Test fun missingOrExpiredRouteNeverBecomesAnEstimatedTrip() {
        val incomplete = input(emptyList()).copy(arrival = at("11:00"), routeRequired = true)
        assertEquals("ROUTE_REQUIRED", ObligationPlanner.plan(incomplete).issues.single().code)
        val stale = incomplete.copy(route = ObligationRoute(25, "walking", at("08:00"), "宿舍", "实验楼"))
        val result = ObligationPlanner.plan(stale)
        assertFalse(result.feasible)
        assertEquals("ROUTE_STALE", result.issues.single().code)
        assertNull(result.latestDeparture)
        assertNull(result.estimatedArrival)
    }

    @Test fun newlyReceivedRoutesUseTheDeviceReceiptWithoutDisplacingProviderTime() {
        val received = at("09:00")
        val route = ObligationRoute(25, "walking", received.plusSeconds(10), "宿舍", "实验楼", receivedAt = received)
        val request = input(emptyList()).copy(arrival = at("11:00"), routeRequired = true, route = route)
        assertTrue(ObligationPlanner.plan(request).feasible)
        assertFalse(ObligationPlanner.plan(request.copy(now = received.plusSeconds(15 * 60))).feasible)
        assertFalse(ObligationPlanner.plan(request.copy(route = route.copy(fetchedAt = received.plusSeconds(31)))).feasible)
        assertFalse(ObligationPlanner.plan(request.copy(route = route.copy(fetchedAt = received.minusSeconds(15 * 60)))).feasible)
    }

    @Test fun travelMovesEarlierWhenItsPreferredSlotOverlapsACourse() {
        val result = ObligationPlanner.plan(input(emptyList(), listOf(
            ObligationBusy("class", "课程", at("10:45"), at("11:00")),
        )).copy(
            arrival = at("11:00"), preparationMinutes = 15, bufferMinutes = 10,
            route = ObligationRoute(25, "walking", at("08:55"), "宿舍", "实验楼"),
            routeRequired = true,
        ))
        assertTrue(result.feasible)
        assertEquals(at("10:10"), result.latestDeparture)
        assertEquals(at("09:55"), result.preparationAt)
    }

    @Test fun flagsUnavailableResourcesAndUnresolvedPlaceChanges() {
        val resource = ObligationStep("a", "制作报告", 15, resource = "机房", location = "甲楼")
        val upload = ObligationStep("b", "交给老师", 15, setOf("a"), location = "乙楼")
        val initial = input(listOf(resource, upload))
        assertEquals("RESOURCE_REQUIRED", ObligationPlanner.plan(initial).issues.single().code)
        val equipped = initial.copy(availableResources = setOf("机房"))
        assertEquals("STEP_ROUTE_REQUIRED", ObligationPlanner.plan(equipped).issues.single().code)
        val known = equipped.copy(interStepRoutes =
            listOf(ObligationRoute(10, "walking", at("08:56"), "甲楼", "乙楼")))
        val result = ObligationPlanner.plan(known)
        assertTrue(result.feasible)
        assertEquals(at("09:25"), result.placements.last().start)
        assertEquals(at("11:20"), result.latestStart)
    }

    @Test fun completedStepsReleaseDependenciesWithoutReschedulingPastWork() {
        val result = ObligationPlanner.plan(input(listOf(
            ObligationStep("a", "准备材料", 300, completed = true),
            ObligationStep("b", "递交材料", 25, setOf("a")),
        )))
        assertTrue(result.feasible)
        assertEquals(listOf("b"), result.readyStepIds)
        assertEquals(listOf("b"), result.placements.map { it.stepId })
    }

    @Test fun provesLatestStartWithoutEnumeratingPermutationsWhenIndependentStepsFit() {
        val steps = (1..30).map { index -> ObligationStep("$index", "步骤 $index", 3) }
        val result = ObligationPlanner.plan(input(steps))
        assertTrue(result.feasible)
        assertEquals(at("10:30"), result.latestStart)
        assertTrue(result.issues.isEmpty())
    }
}
