package com.yilian.orchestra

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.FixMethodOrder
import org.junit.runners.MethodSorters

@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class DailyFlowTest {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val context = test.targetContext

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(test.uiAutomation.executeShellCommand(command))
        .bufferedReader().use { it.readText() }

    private suspend fun assertAssistantChecksAccessAndReadsOriginal(original: String, enableSource: Boolean = false) {
        val activity = test.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            suspend fun waitForNode(label: String, match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
                fun search(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
                    if (match(node)) return node
                    return (0 until node.childCount).firstNotNullOfOrNull { node.getChild(it)?.let(::search) }
                }
                return withTimeoutOrNull(20_000) {
                    var node = test.uiAutomation.rootInActiveWindow?.let(::search)
                    while (node == null) {
                        delay(100)
                        node = test.uiAutomation.rootInActiveWindow?.let(::search)
                    }
                    node
                } ?: error("Android notification UI did not show $label")
            }
            fun clickable(start: AccessibilityNodeInfo): AccessibilityNodeInfo? {
                var node: AccessibilityNodeInfo? = start
                while (node != null && !node.isClickable) node = node.parent
                return node?.takeIf { it.isEnabled }
            }
            suspend fun click(label: String) {
                val node = waitForNode("enabled button $label") { it.text?.toString() == label && clickable(it) != null }
                assertTrue("Click failed for $label", clickable(node)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
            }
            suspend fun sendQuestion(question: String) {
                val editor = waitForNode("assistant input") { it.isEditable }
                val input = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, question)
                }
                assertTrue(editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, input))
                click("发送")
            }

            if (enableSource) {
                val (pkg, label) = context.dailyNotificationApps().first { it.first == "com.android.settings" }
                sendQuestion("为什么读不到通知？")
                waitForNode("authorized without sources") { it.text?.toString()?.startsWith("Android 通知权限已开启。") == true }
                click("选择应用")
                val search = waitForNode("app search") { it.isEditable }
                val input = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, pkg) }
                assertTrue(search.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, input))
                click("允许 $label")
                waitForNode("enabled source status") { it.text?.toString()?.contains("已启用 1 个通知来源") == true }
                val store = DailyStore(context)
                val profile = store.currentProfile()
                val saved = checkNotNull(store.dao.source(profile, pkg))
                assertNotNull(saved.enabledAt)
                assertEquals(7, saved.retentionDays)
                store.source(profile, pkg, label, false, saved.retentionDays)
                return
            }

            sendQuestion("你能否读取通知")
            waitForNode("status dialog title") { it.text?.toString() == "通知读取状态" }
            waitForNode("authorized and connected") { it.text?.toString()?.startsWith("Android 通知读取已授权，通知监听已连接。") == true }
            click("查看原文")
            waitForNode("original preview title") { it.text?.toString() == "通知原文" }
            waitForNode("original preview after status check") { it.text?.toString() == original }

            click("关闭")
            sendQuestion("通知栏里有什么新通知？")
            waitForNode("original preview title") { it.text?.toString() == "通知原文" }
            waitForNode("original preview from notification shade question") { it.text?.toString() == original }

            click("关闭")
            click("更多")
            click("通知原文")
            waitForNode("original preview from the menu") { it.text?.toString() == original }
            click("刷新")
            waitForNode("original preview after refresh") { it.text?.toString() == original }
        } finally {
            test.runOnMainSync { activity.finish() }
        }
    }

    @Test fun a_operatingSystemNotificationToPersistedReminderAndRevocation() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("orchestra_daily") == "true")
        val store = DailyStore(context)
        val sync = OrchestraSync.get(context)
        val profile = store.currentProfile()
        assertEquals(LOCAL_ASSISTANT_PROFILE, profile)
        assertTrue(store.dao.sources(profile).first().isEmpty())
        assertTrue(store.dao.items(profile).first().isEmpty())
        val alerts = context.getSystemService(NotificationManager::class.java)
        test.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val user = shell("am get-current-user").trim().toInt()
        val fixture = InstrumentationRegistry.getArguments().getString("orchestra_notifier")
        val sourcePackage = fixture ?: "com.android.shell"
        val component = context.packageName + "/.DailyNotificationListener"
        val tag = "daily-ci-" + UUID.randomUUID().toString().take(8)
        val scope = sync.lifeTwin(lifeTwinProfile(null))
        scope.saveInterventions(LifeInterventionSettings(quietUntil = java.time.LocalTime.of(22,0)))
        shell("cmd notification allow_listener $component $user")
        try {
            withTimeout(15_000) { DailyListenerConnection.connected.first { it } }
            val statusQuery = checkNotNull(notificationOriginalRequest("你能否读取通知"))
            val noSources = DailyListenerConnection.originals(context, profile, statusQuery)
            assertTrue(noSources.explanation.startsWith("Android 通知权限已开启。"))
            assertEquals(NotificationNextStep.SELECT_SOURCE, noSources.next)
            assertAssistantChecksAccessAndReadsOriginal("", enableSource = true)
            fun post(unique: String, content: String = "请在明天晚上八点前提交档案清单，地点：东楼") = if (fixture == null) {
                shell("cmd notification post -t 事务接口验收 $unique $content")
            } else {
                shell("am broadcast --user $user -n $fixture/.PostReceiver --es tag $unique --es body $content")
            }
            post("$tag-blocked")
            delay(800)
            assertTrue(store.dao.items(profile).first().isEmpty())
            store.source(profile, sourcePackage, "Android 受控验收来源", true, 7)
            val originalOnly = "恭喜版本发布，辛苦了！"
            post("$tag-original", originalOnly)
            withTimeout(15_000) {
                var source = DailyListenerConnection.originals(context, profile, NotificationOriginalRequest())
                    .items.firstOrNull { it.text == originalOnly }
                while (source == null) {
                    delay(100)
                    source = DailyListenerConnection.originals(context, profile, NotificationOriginalRequest())
                        .items.firstOrNull { it.text == originalOnly }
                }
                assertEquals("Android 受控验收来源", source.label)
                assertTrue(source.time.toEpochMilli() > 0)
            }
            val status = DailyListenerConnection.originals(context, profile, statusQuery)
            assertEquals(NotificationNextStep.PREVIEW, status.next)
            assertTrue(status.items.isEmpty())
            assertAssistantChecksAccessAndReadsOriginal(originalOnly)
            assertTrue(store.dao.items(profile).first().isEmpty())
            if (InstrumentationRegistry.getArguments().getString("orchestra_preview_only") == "true") return@runBlocking
            post(tag)
            val observed = withTimeout(15_000) { store.dao.items(profile).first { it.isNotEmpty() }.single() }
            assertEquals("ANDROID_NOTIFICATION", observed.provenance)
            assertEquals("NEEDS_REVIEW", observed.processingStatus)
            assertEquals("档案清单", observed.fields().getString("title"))
            assertEquals("东楼", observed.fields().getString("location"))
            post(tag)
            delay(700)
            assertEquals(1, store.dao.items(profile).first().size)
            assertTrue(sync.assistantDao.entries(profile).first().isEmpty())

            val future = OffsetDateTime.now().plusSeconds(8)
            val task = store.confirm(profile, observed.id, observed.revision, IntakeReview("档案清单", future, "东楼", "", 0))
            assertEquals("USER_CONFIRMED_IMPORT", task.provenance)
            val reminderId = DailyStore.reminderId(task.id)
            withTimeout(40_000) {
                sync.assistantDao.entries(profile).first { rows -> rows.any { it.id == reminderId && it.status == "system_accepted" } }
            }
            val notification = alerts.activeNotifications.single { it.id == reminderId.hashCode() }
            assertEquals(Notification.VISIBILITY_PRIVATE, notification.notification.visibility)
            assertNotNull(notification.notification.contentIntent)
            assertEquals("解锁后查看事务", notification.notification.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            notification.notification.contentIntent.send()
            withTimeout(15_000) {
                fun has(node: AccessibilityNodeInfo?, title: String): Boolean {
                    if (node == null) return false
                    if (node.text?.toString() == title) return true
                    return (0 until node.childCount).any { has(node.getChild(it), title) }
                }
                while (!has(test.uiAutomation.rootInActiveWindow, "档案清单")) delay(100)
            }
            if (InstrumentationRegistry.getArguments().getString("orchestra_evidence") == "true") {
                val screenshot = checkNotNull(test.uiAutomation.takeScreenshot())
                try {
                    context.openFileOutput("daily-reminder-task.png", android.content.Context.MODE_PRIVATE).use {
                        check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                } finally { screenshot.recycle() }
            }
            val persisted = PrivateDatabase.open(context)
            try {
                assertEquals(task, persisted.assistantDao().find(task.id))
                assertEquals("CONFIRMED", persisted.dailyDao().item(profile, observed.id)?.processingStatus)
                assertTrue(persisted.dailyDao().items("unrelated-account").first().isEmpty())
                assertTrue(persisted.assistantDao().find(reminderId)!!.details.contains("system_accepted_at"))
            } finally { persisted.close() }
            store.finish(profile, task.id, "reported_done")
            assertEquals("reported_done", sync.assistantDao.find(task.id)?.status)
            assertEquals("canceled", sync.assistantDao.find(reminderId)?.status)
            withTimeout(10_000) {
                while (alerts.activeNotifications.any { it.id == reminderId.hashCode() }) delay(50)
            }
            store.source(profile, sourcePackage, "Android 受控验收来源", false, 7)
            post("$tag-revoked")
            delay(750)
            assertEquals(1, store.dao.items(profile).first().size)
            println("V1.4 Android notification fixture: actual NotificationManager delivery, listener, source allowlist, replay, private system receipt, Room readback and revocation")
        } finally {
            shell("cmd notification disallow_listener $component $user")
        }
    }

    @Test fun b_contentUriCourseAndNightShiftChangePersistAcrossDatabaseReopen() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("orchestra_daily") == "true")
        val store = DailyStore(context)
        val profile = store.currentProfile()
        val resolver = context.contentResolver
        val name = "orchestra-daily-" + UUID.randomUUID().toString().take(8) + ".csv"
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "text/csv")
        }))
        val day = OffsetDateTime.now().toLocalDate().plusDays(2)
        val series = "排班验收-" + UUID.randomUUID().toString().take(8)
        try {
            val csv = "编号,班次,日期,开始,结束,地点,状态\nS1,值班,$day,22:00,06:00,东门,上班"
            resolver.openOutputStream(uri)!!.bufferedWriter().use { it.write(csv) }
            val document = readDailyDocument(context, uri)
            assertEquals("CSV", document.format)
            val schedule = DailyScheduleImport.csv(document.text, ZoneId.systemDefault())
            assertEquals(1, store.importSchedule(profile, name, series, schedule))
            assertEquals(0, store.importSchedule(profile, name, series, schedule))
            assertEquals(1, store.confirmScheduleBatch(profile, series, 20))
            val first = store.dao.items(profile).first().single { it.sourceReference.startsWith("schedule:$series:") }
            val id = requireNotNull(first.entryId)
            val revised = DailyScheduleImport.csv(csv.replace("22:00", "21:00").replace("上班", "调班"), ZoneId.systemDefault())
            assertEquals(1, store.importSchedule(profile, name, series, revised))
            assertEquals(1, store.confirmScheduleBatch(profile, series, null))
            val database = PrivateDatabase.open(context)
            try {
                val updated = database.assistantDao().find(id)!!
                assertEquals("21:00", OffsetDateTime.parse(updated.startAt).toLocalTime().toString())
                assertEquals(day.plusDays(1), OffsetDateTime.parse(updated.endAt).toLocalDate())
                val reminder = database.assistantDao().find(DailyStore.reminderId(id))!!
                assertEquals("20:40", OffsetDateTime.parse(reminder.startAt).toLocalTime().toString())
                assertEquals(setOf(1, 2), database.dailyDao().linked(profile, id).map { it.revision }.toSet())
            } finally { database.close() }
            store.finish(profile, id, "canceled")
            assertEquals("canceled", OrchestraSync.get(context).assistantDao.find(DailyStore.reminderId(id))!!.status)
            val courseCsv = "编号,课程名称,星期,周次,节次,教室\nGIS,空间分析,周三,1-4双周,1-2,北楼"
            resolver.openOutputStream(uri, "wt")!!.bufferedWriter().use { it.write(courseCsv) }
            val semester = java.time.LocalDate.parse("2027-03-01")
            val config = ScheduleImportConfig(semester, mapOf(1 to "09:10-09:55", 2 to "10:10-10:55"))
            val courses = DailyScheduleImport.csv(readDailyDocument(context, uri).text, ZoneId.systemDefault(), config)
            assertEquals(listOf("2027-03-10", "2027-03-24"), courses.map { it.startsAt.toLocalDate().toString() })
            assertEquals(2, store.importSchedule(profile, name, series + "-课程", courses))
            assertEquals(2, store.confirmScheduleBatch(profile, series + "-课程", null))
            assertTrue(OrchestraSync.get(context).assistantDao.entries(profile).first().any { it.title == "空间分析" && it.type == "agenda" })
            val export = store.export(profile)
            assertEquals(0, store.restore(profile, org.json.JSONObject(export)))
            println("V1.4 Android CSV content URI: duplicate suppressed, night shift crossed midnight, revised start recomputed actual reminder and was persisted")
        } finally { resolver.delete(uri, null, null) }
    }

    @Test fun c_xlsxPdfAndIcsReadActualDocumentBytes() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("orchestra_daily") == "true")
        val resolver = context.contentResolver
        val created = mutableListOf<android.net.Uri>()
        fun file(name: String, mime: String, bytes: ByteArray): android.net.Uri {
            val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, UUID.randomUUID().toString().take(8) + "-" + name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
            }))
            created += uri
            resolver.openOutputStream(uri)!!.use { it.write(bytes) }
            return uri
        }
        try {
            val pdfBytes = ByteArrayOutputStream()
            val pdfDocument = PdfDocument()
            try {
                val pdf = pdfDocument
                val page = pdf.startPage(PdfDocument.PageInfo.Builder(300, 150, 1).create())
                page.canvas.drawText("Archive form", 16f, 32f, Paint().apply { textSize = 20f })
                pdf.finishPage(page)
                pdf.writeTo(pdfBytes)
            } finally { pdfDocument.close() }
            val pdf = file("notice.pdf", "application/pdf", pdfBytes.toByteArray())
            assertTrue(readDailyDocument(context, pdf).text.contains("Archive form"))
            val workbook = ByteArrayOutputStream()
            ZipOutputStream(workbook).use { zip ->
                val ns = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
                val relation = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
                fun part(name: String, data: String) {
                    zip.putNextEntry(ZipEntry(name)); zip.write(data.toByteArray()); zip.closeEntry()
                }
                part("xl/workbook.xml", """<workbook xmlns="$ns" xmlns:r="$relation"><sheets><sheet name="课程" sheetId="1" r:id="rId1"/></sheets></workbook>""")
                part("xl/_rels/workbook.xml.rels", """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="$relation/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""")
                part("xl/worksheets/sheet1.xml", """<worksheet xmlns="$ns"><sheetData>
                  <row r="1"><c r="A1" t="inlineStr"><is><t>课程名称</t></is></c><c r="B1" t="inlineStr"><is><t>日期</t></is></c><c r="C1" t="inlineStr"><is><t>开始</t></is></c><c r="D1" t="inlineStr"><is><t>结束</t></is></c></row>
                  <row r="2"><c r="A2" t="inlineStr"><is><t>地图学</t></is></c><c r="B2"><v>46364</v></c><c r="C2"><v>0.375</v></c><c r="D2"><v>0.5</v></c></row>
                </sheetData></worksheet>""")
            }
            val xlsx = file("calendar.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", workbook.toByteArray())
            val sheet = readDailyDocument(context, xlsx)
            val events = DailyScheduleImport.table(requireNotNull(sheet.table), ZoneId.systemDefault())
            assertEquals("地图学", events.single().title)
            assertEquals("09:00", events.single().startsAt.toLocalTime().toString())
            val ics = file("schedule.ics", "text/calendar", """
                BEGIN:VCALENDAR
                VERSION:2.0
                BEGIN:VEVENT
                UID:archive-work
                DTSTART:20261218T020000Z
                DTEND:20261218T030000Z
                SUMMARY:Archive
                END:VEVENT
                END:VCALENDAR
            """.trimIndent().toByteArray())
            val content = readDailyDocument(context, ics)
            assertEquals(0, DailyScheduleImport.ical(content.text, ZoneId.systemDefault()).single().startsAt.offset.totalSeconds)
            val share = Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(pdf,xlsx,ics))
            assertEquals(listOf(pdf,xlsx,ics), dailyShareUris(share))
            println("V1.4 Android file adapters: PDF text from PdfRenderer, real worksheet cells, timezone-aware ICS, multi-share URI list")
        } finally { created.forEach { resolver.delete(it,null,null) } }
    }
}
