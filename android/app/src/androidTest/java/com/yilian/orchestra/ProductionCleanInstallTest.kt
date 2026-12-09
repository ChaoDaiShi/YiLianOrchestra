package com.yilian.orchestra

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProductionCleanInstallTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val automation get() = instrumentation.uiAutomation

    @Test fun clean_start_and_real_actions_survive_readback() = runBlocking {
        val sync = OrchestraSync.get(context)
        val profile = lifeTwinProfile(null)
        val life = sync.lifeTwin(profile)
        val prefs = context.getSharedPreferences("assistant-transcript", Context.MODE_PRIVATE)
        println("P0 clean install Android ${BuildConfig.VERSION_NAME} ${BuildConfig.BUILD_ENVIRONMENT} ${BuildConfig.BUILD_SHA}")

        assertEquals(null, sync.sessions.load())
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            awaitNode { it.text?.toString() == "你想完成什么？" }
            assertEquals(0, JSONArray(prefs.getString("rows", "[]")).length())
            val snapshot = life.snapshot()
            assertTrue(snapshot.events.isEmpty())
            assertTrue(snapshot.predictions.isEmpty())
            assertTrue(snapshot.notices.isEmpty())
            assertTrue(snapshot.knowledge.isEmpty())
            assertTrue(sync.privateDao.drafts().first().isEmpty())
            assertTrue(sync.assistantDao.entries().first().isEmpty())
            assertTrue(sync.fabricDao.agenda().first().isEmpty())
            assertTrue(sync.fabricDao.results(profile).first().isEmpty())
            assertTrue(sync.privateDatabase.personalFabricDao().list(profile).isEmpty())
            saveEvidence("android-clean-assistant")

            enterText("你能否读取通知")
            click("发送")
            awaitNode { it.text?.toString() == "通知读取状态" }
            awaitNode { it.text?.toString()?.startsWith("Android 通知读取尚未授权") == true }
            click("关闭")
            enterText("你具备消息读取，你看看微信的新消息看看")
            click("发送")
            awaitNode { it.text?.toString() == "微信通知原文" }
            awaitNode { it.text?.toString()?.startsWith("Android 通知读取尚未授权") == true }
            assertEquals(0, JSONArray(prefs.getString("rows", "[]")).length())
            click("打开来源与提醒")
            awaitNode { it.text?.toString() == "按应用授权采集" }

            click("待核对")
            awaitNode { it.text?.toString()?.startsWith("暂无待核对信息") == true }
            saveEvidence("android-inbox-empty")
            click("来源与提醒")
            awaitNode { it.text?.toString() == "尚未允许任何应用。" }
            click("助手")
            enterText("你好")
            click("发送")
            awaitNode { it.text?.toString()?.startsWith("你好。你可以在这里记待办") == true }
            saveEvidence("android-assistant-local")
            click("生活")
            awaitNode { it.text?.toString() == "这台设备还没有生活记录。" }
            click("更多")
            click("知涟")
            awaitNode { it.text?.toString() == "浏览公共知识" }
            assertFalse(findNode { it.text?.toString() == "查看条目" } != null)
            click("返回")
            click("助手")

            enterText("添加待办核对交接原件")
            click("发送")
            click("确认记下待办")
            val task = withTimeout(15_000) { sync.assistantDao.entries().first { it.size == 1 }.single() }
            assertEquals("核对交接原件", task.title)
            assertEquals("active", task.status)
            assertEquals("USER_CREATED", task.provenance)
            assertTrue(sync.assistantDao.entries("another-account").first().isEmpty())
            enterText("今天哪些任务还没完成")
            click("发送")
            awaitNode { it.text?.toString() == "本机有 1 项未完成的待办。" }
            assertEquals("active", sync.assistantDao.find(task.id)?.status)
            enterText("完成待办核对交接原件")
            click("发送")
            awaitNode { it.text?.toString() == "已记录你报告「核对交接原件」已完成。" }

            val now = Instant.now()
            val zone = ZoneId.systemDefault()
            val budget = LifeEvent("budget-${UUID.randomUUID()}", LifeDomain.SPENDING, LifeEventTypes.MONTHLY_BUDGET,
                now, now, zone, LifeSource.MANUAL, "manual:budget", LifeEvidence.USER_REPORTED, value = 100.0, unit = "CNY")
            val expense = LifeEvent("expense-${UUID.randomUUID()}", LifeDomain.SPENDING, LifeEventTypes.EXPENSE,
                now, now, zone, LifeSource.MANUAL, "manual:expense", LifeEvidence.USER_REPORTED, value = 120.0, unit = "CNY")
            assertTrue(life.record(budget))
            assertTrue(life.snapshot().predictions.isEmpty())
            assertTrue(life.record(expense))
            val finding = LifeAnalysisCoordinator.evaluate(life, now, zone).findings.single {
                it.evidenceIds.toSet() == setOf(budget.eventId, expense.eventId)
            }

            val reminder = AssistantEntry(UUID.randomUUID().toString(), "reminder", "检查交接提醒",
                OffsetDateTime.now().minusSeconds(1).toString())
            val notifications = context.getSystemService(NotificationManager::class.java)
            assertTrue(notifications.activeNotifications.isEmpty())
            if (Build.VERSION.SDK_INT >= 33) automation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
            sync.assistantDao.save(reminder)
            AssistantReminder.update(context, reminder)
            withTimeout(30_000) {
                sync.assistantDao.entries().first { rows -> rows.any { it.id == reminder.id && it.status == "system_accepted" } }
                while (notifications.activeNotifications.none { it.id == reminder.id.hashCode() }) delay(50)
            }

            val reopened = PrivateDatabase.open(context)
            try {
                val readback = LifeTwinStore(reopened, profile).snapshot()
                assertEquals(setOf(budget.eventId, expense.eventId), readback.events.map(LifeEvent::eventId).toSet())
                assertEquals(finding.evidenceIds.toSet(), readback.predictions.single { it.id == finding.id }.evidenceIds.toSet())
                assertEquals("reported_done", reopened.assistantDao().find(task.id)?.status)
                assertEquals("system_accepted", reopened.assistantDao().find(reminder.id)?.status)
                val rows = JSONArray(prefs.getString("rows", "[]"))
                assertTrue((0 until rows.length()).any { rows.getJSONObject(it).optString("text") == "添加待办核对交接原件" })
            } finally {
                reopened.close()
            }
            println("P0 readback: task=user_reported, budget=100 CNY, expense=120 CNY, prediction=2 persisted evidence IDs, reminder=system_accepted with active Android notification")
            if (InstrumentationRegistry.getArguments().getString("orchestra_cloud") == "true") {
                verifyCloudDispatch(sync, notifications)
                instrumentation.runOnMainSync { activity.finish() }
                verifyMainChatPlan(sync)
            }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private suspend fun verifyMainChatPlan(sync: OrchestraSync) {
        val actor = checkNotNull(sync.sessions.load())
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = instrumentation.startActivitySync(intent)
        val planId = try {
            awaitNode { it.text?.toString() == "你想完成什么？" }
            enterText("查询知涟 IMAX")
            click("发送")
            scrollToText("核对并批准")
            click("核对并批准")
            scrollToText("批准并执行此步")
            click("批准并执行此步")
            val plans = JSONArray(sync.remote.fabricGet(actor, "/assistant/plans"))
            val plan = (0 until plans.length()).map(plans::getJSONObject).single { it.getString("intent") == "查询知涟 IMAX" }
            val id = plan.getString("id")
            val verified = withTimeout(15_000) {
                var last = plan
                while (last.getJSONArray("steps").getJSONObject(0).getString("state") != "VERIFIED") {
                    delay(200)
                    last = JSONObject(sync.remote.fabricGet(actor, "/assistant/plans/$id"))
                }
                last
            }
            val items = verified.getJSONArray("steps").getJSONObject(0).getJSONObject("result").getJSONArray("items")
            assertTrue(items.length() > 0)
            scrollToText("查看知识来源（${items.length()}）")
            id to items.length()
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
        val reopened = instrumentation.startActivitySync(intent)
        try {
            scrollToText("查看知识来源（${planId.second}）")
            saveEvidence("android-chat-result-reopened")
            assertEquals(planId.first, JSONObject(sync.remote.fabricGet(actor, "/assistant/plans/${planId.first}")).getString("id"))
            println("V1.3 Android main chat: reviewed and authorized public knowledge, verified sources read back after reopening (${planId.first})")
            enterText("为什么天空通常是蓝的？")
            click("发送")
            awaitNode {
                val text = it.text?.toString()
                text == "DeepSeek 理解" || text?.startsWith("DeepSeek 尚未连接。") == true
            }
            assertFalse(findNode { it.text?.toString() == "用 DeepSeek 理解这句话" } != null)
        } finally {
            instrumentation.runOnMainSync { reopened.finish() }
        }
    }

    private suspend fun verifyCloudDispatch(sync: OrchestraSync, notifications: NotificationManager) {
        require(BuildConfig.API_URL == "http://10.0.2.2:8174") { "Use the isolated emulator acceptance API." }
        val api = sync.remote
        val build = api.publicGet("/build-info")
        assertEquals("production", build.getString("environment"))
        val actor = api.accountLogin("register", json("handle" to "p0-${UUID.randomUUID()}",
            "display_name" to "原生出发提醒验收", "password" to UUID.randomUUID().toString())).session
        sync.sessions.save(actor)
        val device = FabricDevice(context)
        val goal = JSONObject(api.fabricPost(actor, "/goals", json("title" to "去档案室领取交接原件"), UUID.randomUUID().toString()))
        fun request() = json("goal_id" to goal.getString("id"), "definition" to json("id" to "mobility.departure", "version" to 2),
            "inputs" to json("arrival_at" to apiTime(OffsetDateTime.now().plusMinutes(1).plusSeconds(15)),
                "journey_min" to 1, "buffer_min" to 0))
        fun status(rows: List<JSONObject>) = rows.single {
            it.getString("id") == "mobility.departure" && it.getInt("definition_version") == 2
        }.getJSONObject("availability").getString("status")

        device.bind(actor)
        assertFalse(status(device.definitions(actor)) == "available")
        val denied = runCatching { api.fabricPost(actor, "/workflow-runs", request(), UUID.randomUUID().toString()) }.exceptionOrNull()
        assertEquals(422, (denied as? ApiException)?.status)
        assertTrue(device.runs(actor).isEmpty())

        device.bind(actor, enableReminders = true)
        assertEquals("available", status(device.definitions(actor)))
        val run = JSONObject(api.fabricPost(actor, "/workflow-runs", request(), UUID.randomUUID().toString()))
        val runId = run.getString("run_id")
        assertTrue(device.inbox(actor).none { it.getString("run_id") == runId })
        val dispatch = withTimeout(70_000) {
            var due = device.inbox(actor).firstOrNull { it.getString("run_id") == runId }
            while (due == null) {
                delay(1_000)
                due = device.inbox(actor).firstOrNull { it.getString("run_id") == runId }
            }
            due
        }
        val key = dispatch.getString("dispatch_id")
        device.postReminder(actor, key)
        withTimeout(15_000) {
            while (notifications.activeNotifications.none { it.id == key.hashCode() && it.notification.channelId == FABRIC_REMINDER_CHANNEL }) delay(50)
        }
        val stored = JSONObject(api.fabricGet(actor, "/workflow-runs/$runId"))
        val nodes = stored.getJSONArray("nodes")
        val reminderNode = List(nodes.length(), nodes::getJSONObject).single { it.getString("node_id") == "remind" }
        assertEquals("SYSTEM_ACCEPTED", reminderNode.getString("receipt_kind"))
        assertEquals("sent", sync.fabricDao.results(sync.profile(actor)).first().single { it.id == key }.status)
        println("P0 cloud readback: evaluation-only registration denied; production API dispatched a due reminder; real Android notification and persisted SYSTEM_ACCEPTED receipt verified for $runId")
    }

    private fun findNode(match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        fun search(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (match(node)) return node
            for (index in 0 until node.childCount) node.getChild(index)?.let { search(it)?.let { found -> return found } }
            return null
        }
        return automation.rootInActiveWindow?.let(::search)
    }

    private fun awaitNode(match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        repeat(120) {
            findNode(match)?.let { return it }
            SystemClock.sleep(125)
        }
        val observed = mutableListOf<String>()
        findNode { node -> node.text?.let { observed += it.toString() }; false }
        throw AssertionError("Expected Android UI node was not visible; observed $observed")
    }

    private fun clickable(start: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var node: AccessibilityNodeInfo? = start
        while (node != null && !node.isClickable) node = node.parent
        return node?.takeIf { it.isEnabled }
    }

    private fun click(text: String) {
        val node = awaitNode { it.text?.toString() == text && clickable(it) != null }
        assertTrue("Click failed for $text", clickable(node)!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun scrollToText(text: String, preferForward: Boolean = true) {
        val forward = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        val backward = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        val directions = if (preferForward) listOf(forward, backward) else listOf(backward, forward)
        for (action in directions) {
            repeat(12) {
                if (findNode { it.text?.toString() == text } != null) return
                val scroller = findNode { it.isScrollable }
                val area = Rect()
                scroller?.getBoundsInScreen(area)
                if (area.height() > 24) swipeConversation(area, action == forward)
                SystemClock.sleep(250)
            }
        }
        awaitNode { it.text?.toString() == text }
    }

    private fun swipeConversation(area: Rect, forward: Boolean) {
        val x = area.exactCenterX()
        val first = area.top + area.height() * if (forward) 0.78f else 0.22f
        val last = area.top + area.height() * if (forward) 0.22f else 0.78f
        val started = SystemClock.uptimeMillis()
        for (step in 0..10) {
            val action = when (step) {
                0 -> MotionEvent.ACTION_DOWN
                10 -> MotionEvent.ACTION_UP
                else -> MotionEvent.ACTION_MOVE
            }
            val event = MotionEvent.obtain(started, SystemClock.uptimeMillis(), action, x, first+(last-first)*step/10, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            automation.injectInputEvent(event, true)
            event.recycle()
            SystemClock.sleep(16)
        }
    }

    private fun saveEvidence(name: String) {
        if (InstrumentationRegistry.getArguments().getString("orchestra_evidence") != "true") return
        val bitmap = checkNotNull(automation.takeScreenshot())
        try {
            context.openFileOutput("$name.png", Context.MODE_PRIVATE).use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun enterText(text: String) {
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        repeat(120) {
            val editor = findNode { it.isEditable && it.isEnabled &&
                it.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_SET_TEXT } }
            if (editor?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) == true) {
                awaitNode { it.isEditable && it.text?.toString() == text }
                return
            }
            SystemClock.sleep(125)
        }
        throw AssertionError("Assistant input did not accept $text")
    }
}
