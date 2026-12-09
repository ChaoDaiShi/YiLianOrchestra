package com.yilian.orchestra

import android.content.pm.ApplicationInfo
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class ObligationLiveRouteTest {
    @Test fun plansWithImportedCourseAndActualMapResponse() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("orchestra_live_routes") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sync = OrchestraSync.get(context)
        check(sync.sessions.load() == null && context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) {
            "使用签名联网候选包和空的隔离测试档案。"
        }
        val token = UUID.randomUUID().toString().replace("-", "")
        val password = UUID.randomUUID().toString()
        val session = sync.remote.accountLogin("register", json("handle" to "route-v151-${token.take(10)}",
            "display_name" to "校园路线验收", "password" to password, "device_name" to "隔离 Android 验收")).session
        try {
            sync.sessions.save(session)
            val profile = assistantProfile(session)
            val daily = DailyStore(context)
            val store = ObligationStore(context)
            val zone = ZoneId.of("Asia/Shanghai")
            val start = OffsetDateTime.now(zone).plusHours(2).withSecond(0).withNano(0)
            val end = start.plusHours(1)
            val formatter = DateTimeFormatter.ofPattern("HH:mm")
            val timetable = "编号,班次,日期,开始,结束,地点\nP1,教学安排,${start.toLocalDate()}," +
                "${start.format(formatter)},${end.format(formatter)},教学楼"
            val parsed = DailyScheduleImport.csv(timetable, zone)
            assertEquals(1, daily.importSchedule(profile, "隔离课表样本", "route-qa", parsed))
            assertEquals(1, daily.confirmScheduleBatch(profile, "route-qa", null))

            val arrival = start.plusHours(5)
            val task = AssistantEntry(UUID.randomUUID().toString(), "task", "校内交接验收",
                arrival.toString(), profile = profile)
            daily.saveManual(profile, task)
            val origin = "成都天府广场"
            val destination = "四川大学望江校区"
            val data = json("origin" to origin, "destination" to destination, "city" to "成都", "transit_city_code" to "510100",
                "modes" to JSONArray(listOf("walking", "bicycling", "transit", "driving")))
            val response = JSONObject(sync.remote.fabricPost(session, "/daily/routes", data, UUID.randomUUID().toString()))
                .getJSONArray("routes")
            val routes = (0 until response.length()).map(response::getJSONObject).filter { it.getString("status") == "available" }
            check(routes.isNotEmpty()) { "真实高德接口本次没有返回可用路线。" }
            val selected = routes.firstOrNull { it.getString("mode") == "transit" } ?: routes.first()
            val route = ObligationRoute(selected.getLong("minutes"), selected.getString("mode"),
                Instant.parse(selected.getString("fetched_at")), origin, destination, selected.getString("navigation"), Instant.now())
            val snapshot = checkNotNull(store.observe(profile, task.id).first())
            val inputs = snapshot.workspace.copy(steps = listOf(ObligationStep("material", "整理真实路线验收的输入", 30)),
                earliestStart = start.toInstant(), arrival = arrival.toInstant(), preparationMinutes = 10,
                bufferMinutes = 5, route = route, routeRequired = true)
            val calendar = sync.assistantDao.entries(profile).first()
            val first = store.plan(snapshot.copy(workspace = inputs), calendar)
            val changed = inputs.copy(preparationMinutes = 20)
            val replanned = store.plan(snapshot.copy(workspace = changed), calendar)
            assertTrue("issues=${replanned.issues}; fetched=${route.fetchedAt}; local=${Instant.now()}; start=$start; arrival=$arrival; minutes=${route.minutes}",
                replanned.feasible)
            assertEquals(end.toInstant(), replanned.placements.single().start)
            assertEquals(first.preparationAt?.minusSeconds(600), replanned.preparationAt)
            assertEquals(2, store.applyPlan(profile, snapshot, changed))
            assertEquals(route, store.observe(profile, task.id).first()?.workspace?.route)
            assertEquals("active", sync.assistantDao.find(DailyStore.departureId(task.id, "depart"))?.status)
            daily.finish(profile, task.id, "archived")
        } finally {
            try { sync.remote.removeAccount(session, password) }
            finally { sync.sessions.clear() }
        }
    }
}
