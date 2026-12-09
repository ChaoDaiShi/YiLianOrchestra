package com.yilian.orchestra

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private data class ChatRow(
    val id: String,
    val text: String,
    val user: Boolean = false,
    val action: JSONObject? = null,
    val links: JSONArray? = null,
    val entryIds: List<String> = emptyList(),
    val invite: JSONObject? = null,
    val model: Boolean = false,
    val purchase: JSONObject? = null,
    val cinema: JSONObject? = null,
    val cinemaInput: CinemaInput? = null,
    val planId: String? = null,
) {
    fun encode() = JSONObject().apply {
        put("id", id); put("text", text); put("user", user); put("action", action); put("links", links)
        put("entries", JSONArray(entryIds)); put("invite", invite); put("model", model); put("purchase", purchase)
        put("cinema", cinema)
        put("cinema_input", cinemaInput?.encode())
        put("plan_id", planId)
    }
    companion object {
        fun decode(row: JSONObject): ChatRow {
            val ids = row.optJSONArray("entries") ?: JSONArray()
            return ChatRow(row.getString("id"), row.getString("text"), row.optBoolean("user"),
                row.optJSONObject("action"), row.optJSONArray("links"), List(ids.length()) { ids.getString(it) },
                row.optJSONObject("invite"), row.optBoolean("model"), row.optJSONObject("purchase"),
                row.optJSONObject("cinema"), row.optJSONObject("cinema_input")?.let(CinemaInput::decode), row.stringOrNull("plan_id"))
        }
    }
}

private fun PrivateDraftState.serialize() = JSONObject().apply {
    put("kind", kind); put("title", title); put("day", day); put("clock", clock)
    put("minutes", minutes); put("endClock", endClock)
}
private fun JSONObject.stringOrNull(key: String) = optString(key).takeIf { has(key) && !isNull(key) && it.isNotBlank() }
private fun JSONObject.privateDraft() = PrivateDraftState(getString("kind"), optString("title"),
    stringOrNull("day"), stringOrNull("clock"), stringOrNull("minutes")?.toLongOrNull(), stringOrNull("endClock"))

private fun AssistantEntry.action(): JSONObject = json("kind" to "save", "label" to when (type) {
    "agenda" -> "保存日程"; "reminder" -> "设置提醒"; else -> "记下待办"
}, "data" to JSONObject().apply {
    put("type", type); put("title", title); put("start_at", startAt); put("end_at", endAt); put("details", details)
})

@Composable
internal fun AssistantPane(
    model: OrchestraViewModel,
    openFabric: () -> Unit,
    openCinemaLive: () -> Unit,
    openScreenAssist: () -> Unit,
    openBridge: (String) -> Unit,
    openDaily: () -> Unit,
    openNotificationSources: () -> Unit,
    openConnection: () -> Unit,
    openAccount: () -> Unit,
    screenDraft: String?,
    consumeScreenDraft: () -> Unit,
    obligationId: String? = null,
    openObligation: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val app = context.applicationContext
    val sync = remember(app) { OrchestraSync.get(app) }
    val api = sync.remote
    val modelState by model.state.collectAsState()
    val profile = assistantProfile(modelState.session)
    val prefs = remember(app, profile) {
        val name = if (profile == LOCAL_ASSISTANT_PROFILE) "assistant-transcript" else "assistant-transcript-${lifeStableId(profile)}"
        app.getSharedPreferences(name, Context.MODE_PRIVATE)
    }
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val entries by sync.assistantDao.entries(profile).collectAsState(initial = emptyList())
    val daily = remember(app) { DailyStore(app) }
    val intake by remember(profile) { daily.dao.items(profile) }.collectAsState(initial = emptyList())
    LaunchedEffect(entries) {
        entries.filter { it.type == "reminder" && it.status == "active" }.forEach { AssistantReminder.update(app, it) }
    }
    val rows = remember {
        val data = JSONArray(prefs.getString("rows", "[]") ?: "[]")
        mutableStateListOf<ChatRow>().apply { for (i in 0 until data.length()) add(ChatRow.decode(data.getJSONObject(i))) }
    }
    var privateDraft by remember { mutableStateOf(prefs.getString("private_draft", null)?.let { JSONObject(it).privateDraft() }) }
    var cloudDraft by remember { mutableStateOf(prefs.getString("cloud_draft", null)?.let(::JSONObject)) }
    var editing by remember { mutableStateOf(prefs.getString("editing", null)) }
    var buffer by remember { mutableIntStateOf(prefs.getInt("buffer", 10)) }
    var text by rememberSaveable { mutableStateOf(prefs.getString("pending_turn_key", null)?.substringAfter(':', "").orEmpty()) }
    LaunchedEffect(screenDraft) {
        if (screenDraft != null) {
            text = appendScreenDraft(text, screenDraft)
            consumeScreenDraft()
        }
    }
    var busy by remember { mutableStateOf(false) }
    var notificationPreview by rememberSaveable(profile, stateSaver = notificationRequestSaver) {
        mutableStateOf<NotificationOriginalRequest?>(null)
    }
    var error by remember { mutableStateOf("") }
    var retry by remember { mutableStateOf<String?>(null) }
    var signIn by remember { mutableStateOf(false) }
    var connectionIssue by remember { mutableStateOf(false) }
    val addressProblem = remember { serviceAddressProblem(BuildConfig.API_URL, isOrchestraEmulator()) }
    var knowledgeDay by remember { mutableStateOf(LocalDate.now(ZoneOffset.UTC)) }
    LaunchedEffect(Unit) {
        while (true) {
            val now = OffsetDateTime.now(ZoneOffset.UTC)
            knowledgeDay = now.toLocalDate()
            val midnight = knowledgeDay.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC)
            delay(Duration.between(now, midnight).toMillis() + 1)
        }
    }
    val list = rememberLazyListState()
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) error = "提醒已保存。系统通知关闭时，无法弹出到期通知。"
    }

    fun persist() {
        prefs.edit().putString("rows", JSONArray().apply { rows.forEach { put(it.encode()) } }.toString())
            .putString("private_draft", privateDraft?.serialize()?.toString())
            .putString("cloud_draft", cloudDraft?.toString()).putString("editing", editing).putInt("buffer", buffer).apply()
    }
    fun append(message: String, user: Boolean = false, action: JSONObject? = null, links: JSONArray? = null,
               ids: List<String> = emptyList(), invite: JSONObject? = null, source: Boolean = false,
               purchase: JSONObject? = null, cinema: JSONObject? = null, planId: String? = null) {
        rows.add(ChatRow(UUID.randomUUID().toString(), message, user, action, links, ids, invite, source, purchase, cinema, planId = planId))
        persist()
    }
    fun clearCards() {
        for (index in rows.indices) if (rows[index].action != null) rows[index] = rows[index].copy(action = null)
    }
    fun acceptInput(message: String) {
        prefs.edit().remove("pending_turn_key").remove("pending_turn_id").apply()
        text = ""
        append(message, user = true)
    }
    fun work(task: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = ""
        retry = null
        signIn = false
        connectionIssue = false
        scope.launch {
            try { task() }
            catch (exception: CancellationException) { throw exception }
            catch (exception: Exception) {
                signIn = exception is AccountAccessError
                connectionIssue = exception is ServiceAddressUnavailable || exception is ServiceConnectionFailed
                error = exception.message?.takeIf { it.any { char -> char in '\u4e00'..'\u9fff' } }
                    ?: "本次操作未完成，请重试。"
            }
            finally { busy = false; persist() }
        }
    }
    fun identity(): Session = sync.sessions.load() ?: throw SignInRequired()
    fun isActive(item: AssistantEntry) =
        item.status in setOf("active", "permission", "preparing", "executing", "unknown", "failed")
    suspend fun completeTask(item: AssistantEntry): Boolean {
        val session = sync.sessions.load()
        val life = sync.lifeTwin(lifeTwinProfile(session))
        val current = sync.assistantDao.find(item.id)?.takeIf { it.profile == profile } ?: return false
        if (!isActive(current) && current.status != "submitted" || current.type != "task") return false
        val now = Instant.now()
        val imported = life.snapshot(now).events.any { it.sourceReference == "assistant:" + current.id }
        daily.finish(profile, item.id, "reported_done")
        if (imported) {
            val reference = "assistant-outcome:" + current.id
            life.record(LifeEvent(
                lifeStableId(reference), LifeDomain.WORK, "task_completion", now, now, ZoneId.systemDefault(),
                LifeSource.LOCAL_AGENDA, reference, LifeEvidence.OUTCOME, label = current.title,
            ))
        }
        return true
    }
    fun localDate(value: String) = OffsetDateTime.parse(value).atZoneSameInstant(ZoneId.systemDefault()).toLocalDate().toString()
    suspend fun calendarSlots(): List<LifeEvent> {
        val session = sync.sessions.load()
        val store = sync.lifeTwin(lifeTwinProfile(session), session)
        if (!context.lifeCalendarAllowed() || store.consent(LifeSource.LOCAL_AGENDA)?.enabled != true) return emptyList()
        return CalendarLifeSensor(context).collect(Instant.now(), ZoneId.systemDefault())
    }
    suspend fun pendingTasks(day: String?) {
        val matching = sync.assistantDao.entries(profile).first().filter {
            it.type == "task" && isActive(it) && (day == null || it.startAt?.let(::localDate) == day || it.startAt == null)
        }
        append(if (matching.isEmpty()) "本机没有未完成的待办。" else "本机有 ${matching.size} 项未完成的待办。",
            ids = matching.map { it.id })
    }
    suspend fun review(day: String) {
        val matching = sync.assistantDao.entries(profile).first().filter { item -> isActive(item) &&
            (item.startAt?.let(::localDate) == day || item.startAt == null && item.type == "task") }
        val previous = sync.fabricDao.agenda().first().filter { localDate(it.startAt) == day }
        val calendar = calendarSlots().filter { it.occurredAt.atZone(ZoneId.systemDefault()).toLocalDate().toString() == day }
        val minutes = matching.filter { it.type == "agenda" && it.startAt != null && it.endAt != null }.sumOf {
            Duration.between(OffsetDateTime.parse(it.startAt), OffsetDateTime.parse(it.endAt)).toMinutes()
        }
        val summary = if (matching.isEmpty() && previous.isEmpty() && calendar.isEmpty()) "$day 暂无安排。" else "$day 有 ${matching.size + previous.size + calendar.size} 项安排。" +
            (if (minutes >= 240) " 已安排较多，可留出转场或休息时间。" else "")
        val details = previous.map { "• ${it.title} ${formatTime(OffsetDateTime.parse(it.startAt))}" } + calendar.map {
            "• ${it.label} ${formatTime(it.occurredAt.atZone(ZoneId.systemDefault()).toOffsetDateTime())} · 系统日历"
        }
        append((listOf(summary) + details).joinToString("\n"), ids = matching.map { it.id })
    }
    suspend fun showRuns() {
        val actor = sync.sessions.load()
        if (actor == null) { append("还没有协作记录。"); return }
        val data = JSONArray(api.fabricGet(actor, "/workflow-runs"))
        if (data.length() == 0) { append("目前没有开始运行的协作。"); return }
        val labels = mapOf("WAITING" to "等待参与", "SUCCEEDED" to "流程已结束", "BLOCKED" to "待处理", "PAUSED" to "已暂停", "CANCELLED" to "已取消")
        val rows = List(data.length()) {
            val item = data.getJSONObject(it)
            val state = item.getString("state")
            val source = fabricProvenanceLabel(item.optString("provenance"))
            listOfNotNull("• ${item.getString("title")} · ${labels[state] ?: state}", source).joinToString("\n")
        }
        append("当前协作进度\n" + rows.joinToString("\n"), action=json("kind" to "details", "label" to "查看评估和审批", "data" to JSONObject()))
    }
    suspend fun replyFromLocalContext(message: String): String? {
        val memory = Regex("^(?:帮我)?(?:查询?|检索|搜索)本机记忆[：: ]*").find(message)
        if (memory != null) {
            val query = message.substring(memory.range.last + 1).trim()
            if (query.isBlank()) return "请告诉我想查找的记忆关键词。"
            val session = sync.sessions.load()?.takeIf { it.isAccount } ?: return "登录对应账号后可以查找这个设备上的私人记忆。"
            val store = PersonalModelStore(app, sync.profile(session))
            val files = PersonalEmbeddingFiles(app)
            val model = if (store.semanticSearchEnabled() && files.isInstalled()) {
                try { files.load() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
            } else null
            val hits = withContext(Dispatchers.Default) { PersonalMemoryIndex(store.load().records, store.memoryExpirations(), LocalDate.now(), model).search(query, 5) }
            return if (hits.isEmpty()) "没有找到匹配的本机记忆。" else "来源 · 本机私人记忆\n" + hits.joinToString("\n") { it.record.content }
        }
        if (Regex("^(?:帮我)?检查.*(?:近期|生活|我的)?安排.*(?:问题|冲突)?").containsMatchIn(message)) {
            val session = sync.sessions.load()
            val view = LifeAnalysisCoordinator.evaluate(sync.lifeTwin(lifeTwinProfile(session),session))
            val conflicts = view.findings.filter { it.kind == LifeFindingKind.GOAL_CONFLICT && LifeDomain.SCHEDULE in it.domains }
            if (conflicts.isNotEmpty()) return "来源 · 本机生活孪生\n" + conflicts.take(5).joinToString("\n") { finding ->
                val options = finding.options.filter { it.at != null }.joinToString("；") { it.title }
                listOf("${finding.title} · ${finding.explanation}", options).filter(String::isNotBlank).joinToString("\n")
            }
            val now = OffsetDateTime.now()
            val slots = sync.assistantDao.entries(profile).first().filter { entry -> entry.type == "agenda" && isActive(entry) &&
                entry.startAt != null && entry.endAt?.let { OffsetDateTime.parse(it) > now } == true }
            val overlaps = slots.flatMapIndexed { index, a -> slots.drop(index+1).filter { b ->
                OffsetDateTime.parse(a.startAt) < OffsetDateTime.parse(b.endAt) && OffsetDateTime.parse(b.startAt) < OffsetDateTime.parse(a.endAt)
            }.map { b -> "${a.title} 与 ${b.title} 的时段重叠" } }
            if (overlaps.isNotEmpty()) return "来源 · 万象序本机安排\n" + overlaps.joinToString("\n")
            return if (slots.isEmpty() && view.snapshot.events.none { it.domain == LifeDomain.SCHEDULE }) "本机没有足够的时段证据。可以先记下安排，或开启生活孪生来源。"
                else "按已登记的本机安排，当前没有查到时段重叠。未登记的安排无法核对。"
        }
        return null
    }

    fun send(input: String = text) {
        val message = input.trim()
        if (message.isBlank() || busy) return
        notificationOriginalRequest(message)?.let { request ->
            keyboard?.hide()
            text = ""
            error = ""
            retry = null
            notificationPreview = request
            return
        }
        work {
            if (obligationId != null && Regex("这个任务|这项任务|这项事务|当前任务|当前履约|这项履约|它的|本项|^下一步|^截止时间|^(?:什么时候|哪天|几点)截止|^查看证据")
                    .containsMatchIn(message)) {
                val item = sync.assistantDao.find(obligationId)?.takeIf { it.profile == profile && it.type != "reminder" }
                acceptInput(message)
                if (item == null) append("当前履约记录已移除。")
                else {
                    val view = ObligationStore(context).observe(profile, item.id).first()
                    val plan = view?.takeIf { it.workspace.steps.isNotEmpty() }?.let {
                        ObligationStore(context).plan(it, sync.assistantDao.entries(profile).first())
                    }
                    val next = view?.workspace?.steps?.filter { it.id in plan?.readyStepIds.orEmpty() }?.joinToString("、") { it.title }
                    val timing = item.startAt?.let(OffsetDateTime::parse)?.let(::formatTime)
                    val hasEvidenceRequest = Regex("证据|变更|凭证").containsMatchIn(message)
                    val evidence = if (hasEvidenceRequest && view != null) {
                        "\n已有 ${view.events.size} 条来源、${view.revisions.size} 个版本、${view.proofs.size} 条凭证或操作记录。"
                    } else ""
                    append("「${item.title}」 · ${assistantEntryStatus(item)}" +
                        (timing?.let { "\n${if (item.type == "task") "截止" else "开始"} $it" } ?: "\n尚未确认准确时间。") +
                        (next?.takeIf(String::isNotBlank)?.let { "\n可继续 $it" }
                            ?: plan?.issues?.firstOrNull()?.message?.let { "\n$it" }.orEmpty()) + evidence,
                        action = json("kind" to "obligation", "label" to "打开履约视图", "data" to json("id" to item.id)))
                }
                return@work
            }
            if (isAssistantGreeting(message)) {
                acceptInput(message)
                append("你好。你可以在这里记待办、查看日程，也可以打开事务收件箱整理通知和文件。")
                return@work
            }
            if (Regex("整理.*(?:收到|通知).*(?:任务|事务)|(?:今天|本周|这周|下周|明天).*(?:有什么|哪些|还有).*(?:要交|待交|需要提交)|通知.*截止时间.*(?:改了|变更)")
                    .containsMatchIn(message)) {
                val now = LocalDate.now()
                val snapshot = sync.assistantDao.entries(profile).first()
                val unreviewed = daily.dao.items(profile).first().filter { it.processingStatus in DailyStore.reviewable }
                acceptInput(message); clearCards(); privateDraft = null; cloudDraft = null
                if ("要交" in message || "待交" in message || "需要提交" in message) {
                    val days = when {
                        "下周" in message -> {
                            val monday = now.with(java.time.temporal.TemporalAdjusters.next(java.time.DayOfWeek.MONDAY))
                            monday..monday.plusDays(6)
                        }
                        "明天" in message -> now.plusDays(1)..now.plusDays(1)
                        "今天" in message -> now..now
                        else -> now..now.with(java.time.temporal.TemporalAdjusters.nextOrSame(java.time.DayOfWeek.SUNDAY))
                    }
                    val dates = intake.filter { it.entryId != null }.groupBy { it.entryId }.mapValues { (_, items) ->
                        items.maxBy(DailyIntake::updatedAt).fields().dailyText("day")?.let(LocalDate::parse)
                    }
                    val tasks = snapshot.filter { it.type == "task" && isActive(it) &&
                        (it.startAt?.let(::localDate)?.let(LocalDate::parse) ?: dates[it.id])?.let { day -> day in days } == true }
                    append(if (tasks.isEmpty()) "这个时段没有查到已确认、带期限的待办。" else "本机有 " + tasks.size + " 项待交事务。",
                        ids = tasks.map { it.id })
                } else {
                    append(if (unreviewed.isEmpty()) "这台设备暂无待核对的采集记录。请检查来源，或主动导入通知。"
                        else "有 " + unreviewed.size + " 条本机信息等待核对。请在收件箱检查来源和截止时间。",
                        action = json("kind" to "daily", "label" to "打开事务收件箱", "data" to JSONObject()))
                }
                return@work
            }
            replyFromLocalContext(message)?.let { local ->
                clearCards(); cloudDraft = null; privateDraft = null
                acceptInput(message); append(local); return@work
            }
            val local = privateAssistantTurn(message, privateDraft, OffsetDateTime.now())
            if (local != null) {
                acceptInput(message)
                clearCards()
                cloudDraft = null
                privateDraft = local.draft
                if (local.draft == null) editing = null
                when (local.operation) {
                    "review" -> review(local.value ?: LocalDate.now().toString())
                    "pending" -> pendingTasks(local.value)
                    "done" -> {
                        val item = sync.assistantDao.entries(profile).first().find { it.type == "task" && isActive(it) && !local.value.isNullOrBlank() && it.title.contains(local.value) }
                        if (item == null) append("没有找到这项未完成的待办。你可以说「查看待办」。")
                        else if (completeTask(item)) append("已记录你报告「${item.title}」已完成。")
                    }
                    "preference" -> if (local.value == null) append("请告诉我出发前想预留多少分钟。") else {
                        val minutes = local.value.toIntOrNull()?.coerceIn(0,180) ?: 10
                        append("将默认出发缓冲设为 $minutes 分钟。", action=json("kind" to "preference","label" to "保存偏好","data" to json("buffer" to minutes)))
                    }
                    else -> append(local.text, action = local.action?.action())
                }
            } else {
                val key = "true:$message"
                val requestId = prefs.getString("pending_turn_id", null)?.takeIf { prefs.getString("pending_turn_key", null) == key }
                    ?: UUID.randomUUID().toString()
                prefs.edit().putString("pending_turn_key", key).putString("pending_turn_id", requestId).apply()
                val body = json("text" to message, "now" to apiTime(OffsetDateTime.now()), "buffer" to buffer, "use_model" to true,
                    "plan_tools" to true, "request_id" to requestId)
                cloudDraft?.let { body.put("draft", it) }
                val response = try { api.assistantTurn(body, sync.sessions.load()) }
                catch (failure: ServiceConnectionFailed) {
                    retry = message
                    throw failure
                }
                acceptInput(message)
                clearCards()
                privateDraft = null
                cloudDraft = response.optJSONObject("draft")
                val action = response.optJSONObject("action")
                when (action?.optString("kind")) {
                    "orders" -> {
                        val owner = sync.sessions.load()
                        val purchases = owner?.let { JSONArray(api.fabricGet(it, "/assistant/orders")) } ?: JSONArray()
                        if (purchases.length() == 0) append("还没有确认过订单。")
                        else for (i in 0 until minOf(purchases.length(), 8)) {
                            append("订单复核记录", purchase = purchases.getJSONObject(i))
                        }
                    }
                    "collaboration" -> showRuns()
                    "review" -> review(action.getJSONObject("data").getString("day"))
                    "pending" -> pendingTasks(action.getJSONObject("data").stringOrNull("day"))
                    else -> append(response.getString("text"), action = action, links = response.optJSONArray("links"),
                        source = response.optString("source") == "deepseek", cinema = response.optJSONObject("cinema"),
                        planId = response.stringOrNull("plan_id"))
                }
            }
        }
    }

    notificationPreview?.let { request ->
        NotificationOriginalsDialog(
            profile, request, openSources = openNotificationSources,
            openOriginals = { notificationPreview = request.copy(statusOnly = false) },
            onDismiss = { notificationPreview = null },
        )
    }
    suspend fun save(data: JSONObject): Boolean {
        val original = editing?.let { sync.assistantDao.find(it)?.takeIf { row -> row.profile == profile } }
        val item = AssistantEntry(original?.id ?: UUID.randomUUID().toString(), data.getString("type"),
            data.getString("title"), data.stringOrNull("start_at"), data.stringOrNull("end_at"),
            data.optString("details").ifBlank { original?.details.orEmpty() }, profile = profile,
            provenance = original?.provenance ?: "USER_CREATED")
        if (item.type == "agenda" && item.startAt != null && item.endAt != null) {
            val start = OffsetDateTime.parse(item.startAt)
            val end = OffsetDateTime.parse(item.endAt)
            if (!isLocallyAvailable(TimeWindow(start,end), modelState.busyWindow)) {
                append("这个时间与本机忙碌时段重叠。换个时间，我再帮你检查。")
                return false
            }
            fun intersects(a:String,b:String) = start.isBefore(OffsetDateTime.parse(b)) && OffsetDateTime.parse(a).isBefore(end)
            val overlap = sync.assistantDao.entries(profile).first().firstOrNull {
                it.id != item.id && it.type == "agenda" && isActive(it) && it.startAt != null && it.endAt != null && intersects(it.startAt,it.endAt)
            }?.title ?: sync.fabricDao.agenda().first().firstOrNull { intersects(it.startAt,it.endAt) }?.title
                ?: calendarSlots().firstOrNull { it.endedAt?.let(start.toInstant()::isBefore) == true &&
                    it.occurredAt.isBefore(end.toInstant()) }?.let { "${it.label}（系统日历）" }
            if (overlap != null) {
                append("这个时间与「$overlap」重叠。告诉我另一个时间。")
                return false
            }
        }
        when {
            item.type == "reminder" -> sync.assistantDao.save(item)
            original != null -> daily.editConfirmed(profile, original, item.copy(status = original.status))
            else -> daily.saveManual(profile, item)
        }
        if (item.type == "reminder") {
            AssistantReminder.update(context,item)
            if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                permissions.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        editing = null
        append("已保存「${item.title}」。",ids=listOf(item.id))
        return true
    }
    fun confirm(row: ChatRow) {
        val action = row.action ?: return
        if (action.optString("kind") == "traffic_refresh") {
            send(action.getJSONObject("data").getString("query"))
            return
        }
        work {
            val data = action.getJSONObject("data")
            when (action.getString("kind")) {
                "save", "departure" -> if (!save(data)) {
                    val i=rows.indexOfFirst { it.id==row.id }
                    if(i>=0) rows[i]=rows[i].copy(action=null)
                    return@work
                }
                "order" -> {
                    val owner = identity()
                    val purchase = JSONObject(api.fabricPost(owner,"/assistant/orders",data,row.id))
                    append("已记录你的确认。接下来可到商家页面核对金额、填写配送信息并下单。",purchase=purchase)
                }
                "preference" -> {
                    buffer=data.getInt("buffer")
                    append("已保存出发缓冲 $buffer 分钟。")
                }
                "details" -> { openFabric(); return@work }
                "daily" -> { openDaily(); return@work }
                "obligation" -> { openObligation?.invoke(data.getString("id")); return@work }
                "share" -> {
                    val actor=identity()
                    val created=JSONObject(api.fabricPost(actor,"/goals",json("title" to data.getString("title")), row.id))
                    val invite=json("goal_id" to created.getString("id"),"code" to created.getString("invite_code"),"schedule" to data)
                    append("邀请已生成。参与者加入后，再开始协调。",invite=invite)
                }
                "join" -> {
                    val actor=identity()
                    val goal=data.getString("goal_id")
                    api.fabricPost(actor,"/goals/$goal/join",json("expected_revision" to 0,"invite_code" to data.getString("invite_code")),row.id)
                    append("你已加入活动。可以说「查看协作进度」。")
                }
            }
            val i=rows.indexOfFirst { it.id==row.id }
            if(i>=0) rows[i]=rows[i].copy(action=null)
            if (action.getString("kind") != "details") { privateDraft=null; cloudDraft=null }
        }
    }
    fun begin(row: ChatRow) {
        val invite=row.invite?:return
        work {
            val actor=identity()
            val id=invite.getString("goal_id")
            val goal=api.snapshot(actor,id)
            val count=goal.getJSONArray("participants").length()
            if (count<2) {append("目前只有你。至少一位参与者加入后，再开始协调。");return@work}
            val schedule=invite.getJSONObject("schedule")
            val start=OffsetDateTime.parse(schedule.getString("start_at"))
            api.fabricPost(actor,"/workflow-runs",json("goal_id" to id,
                "definition" to json("id" to "collaboration.activity","version" to 1),
                "inputs" to json("window_start" to apiTime(start),"duration_min" to schedule.getInt("duration_min"),
                    "activity_ref" to id,"deadline_at" to apiTime(start.plusDays(1)))),UUID.nameUUIDFromBytes((row.id+"-start").toByteArray()).toString())
            invite.put("started",true)
            val i=rows.indexOfFirst { it.id==row.id }
            if(i>=0) rows[i]=rows[i].copy(invite=JSONObject(invite.toString()))
            append("已开始收集 $count 位成员的可行性反馈。",action=json("kind" to "details","label" to "查看评估和审批","data" to JSONObject()))
        }
    }
    fun merchantReport(purchase: JSONObject) {
        work {
            val owner = sync.sessions.load() ?: return@work
            val id = purchase.getString("id")
            val updated = JSONObject(api.fabricPost(owner,"/assistant/orders/$id/report",JSONObject(),UUID.randomUUID().toString()))
            for (index in rows.indices) {
                if (rows[index].purchase?.optString("id") == id) rows[index] = rows[index].copy(purchase = updated)
            }
            append("已登记你报告的商家下单结果。")
        }
    }
    LaunchedEffect(rows.size) { if (rows.isNotEmpty()) list.scrollToItem(rows.lastIndex) }
    Column(Modifier.fillMaxSize()) {
        entries.firstOrNull { it.id == obligationId }?.let { entry ->
            Surface(modifier = Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceVariant) {
                Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("当前履约 · ${entry.title}", Modifier.weight(1f), maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    TextButton(onClick = { openObligation?.invoke(entry.id) }) { Text("查看") }
                }
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state=list, contentPadding=PaddingValues(16.dp),
            verticalArrangement=Arrangement.spacedBy(10.dp)) {
            if (rows.isEmpty() && (intake.any { it.processingStatus in DailyStore.reviewable } || entries.any { it.type in setOf("task","agenda") && isActive(it) })) item {
                val today = LocalDate.now().toString()
                val due = entries.filter { it.type in setOf("task","agenda") && isActive(it) && it.startAt?.let(::localDate) == today }
                val pending = intake.count { it.processingStatus in DailyStore.reviewable }
                Panel {
                    SectionTitle("今天")
                    if (pending > 0) Text("$pending 条信息待核对")
                    due.take(3).forEach { Text(it.title) }
                    TextButton(onClick = openDaily) { Text("查看事务收件箱") }
                }
            }
            if (rows.isEmpty()) item {
                Text("你想完成什么？",style=MaterialTheme.typography.headlineMedium,fontWeight=FontWeight.Bold)
                Text("描述你的目标，已知的条件也可以一起告诉我。",color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(rows,key={it.id}) { row ->
                val colors=MaterialTheme.colorScheme
                BoxWithConstraints(Modifier.fillMaxWidth(),contentAlignment=if(row.user) Alignment.CenterEnd else Alignment.CenterStart) {
                    Surface(shape=RoundedCornerShape(16.dp),color=if(row.user) colors.primary else colors.surface,
                        contentColor=if(row.user) colors.onPrimary else colors.onSurface,
                        modifier=if (row.user) Modifier.widthIn(max = maxWidth * 0.80f) else Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(13.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                            val owner = modelState.session
                            if (row.planId != null && owner != null) {
                                AssistantPlanCard(owner, row.planId, openBridge, openFabric,
                                    eager = rows.lastOrNull { it.planId != null }?.id == row.id)
                            } else Text(row.text)
                            if (row.model) Text("DeepSeek 理解",style=MaterialTheme.typography.labelSmall,color=colors.onSurfaceVariant)
                            row.action?.let { action ->
                                Button(enabled=!busy,onClick={confirm(row)}) {
                                    Text(if(action.optString("kind") in setOf("details", "traffic_refresh")) action.optString("label") else "确认"+action.optString("label"))
                                }
                            }
                            val links=row.links
                            if (links!=null) for(i in 0 until links.length()) {
                                val link=links.getJSONObject(i)
                                TextButton(onClick={context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(link.getString("url"))))}) {Text(link.getString("label"))}
                            }
                            row.cinema?.let { catalog ->
                                TextButton(onClick = openCinemaLive) { Text("查询影院场次") }
                                CinemaCard(catalog, row.cinemaInput ?: CinemaInput(), knowledgeDay) { input ->
                                    val index = rows.indexOfFirst { it.id == row.id }
                                    rows[index] = rows[index].copy(cinemaInput = input)
                                    persist()
                                }
                            }
                            row.purchase?.let { purchase ->
                                val report = purchase.optString("status") == "merchant_reported"
                                val total = java.lang.String.format(java.util.Locale.ROOT,"%.2f",purchase.getLong("total_minor")/100.0)
                                Text(purchase.getString("title") + " · " + purchase.getString("merchant"), fontWeight=FontWeight.SemiBold)
                                Text(if(report) "¥$total · 用户已登记下单" else "¥$total · 等待商家结果")
                                if (!report) {
                                    purchase.stringOrNull("checkout_url")?.let { url ->
                                        TextButton(onClick={
                                            try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                                            catch (_: android.content.ActivityNotFoundException) { error = "设备没有可打开商家页面的浏览器。" }
                                        }) { Text("在商家页面核对并下单") }
                                    }
                                    TextButton(onClick={merchantReport(purchase)},enabled=!busy) { Text("标记我已在商家下单") }
                                }
                            }
                            row.invite?.let { invite ->
                                val textInvite="加入活动 ${invite.getString("goal_id")} ${invite.getString("code")}"
                                Text(textInvite, style=MaterialTheme.typography.bodySmall)
                                Row(horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                                    TextButton(onClick={
                                        context.getSystemService(ClipboardManager::class.java)
                                            .setPrimaryClip(ClipData.newPlainText("活动邀请",textInvite))
                                        append("已复制邀请。")
                                    }) {Text("复制邀请")}
                                    if(!invite.optBoolean("started")) TextButton(onClick={begin(row)},enabled=!busy) {Text("开始协调")}
                                }
                            }
                            row.entryIds.mapNotNull { id -> entries.find { it.id==id } }.forEach { item ->
                                Text(item.title,fontWeight=FontWeight.SemiBold)
                                item.startAt?.let { Text(formatTime(OffsetDateTime.parse(it)),style=MaterialTheme.typography.labelMedium) }
                                if (item.status == "permission") Hint(assistantEntryStatus(item))
                                if(isActive(item)) Row(horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                                    if(item.type=="task") TextButton(onClick={work {
                                        if (completeTask(item)) append("已记录你报告「${item.title}」已完成。")
                                    }}) {Text("标记为已完成")}
                                    if(item.type in setOf("agenda","reminder")) TextButton(onClick={
                                        clearCards(); editing=item.id; cloudDraft=null
                                        val minutes=if(item.startAt!=null && item.endAt!=null)
                                            Duration.between(OffsetDateTime.parse(item.startAt),OffsetDateTime.parse(item.endAt)).toMinutes() else null
                                        privateDraft=PrivateDraftState(item.type,item.title,minutes=minutes)
                                        append("「${item.title}」改到什么时候？")
                                    }) {Text("修改")}
                                    TextButton(onClick={work {
                                        if (item.provenance == "USER_CONFIRMED_IMPORT" && item.type != "reminder") daily.finish(profile, item.id, "canceled")
                                        else {
                                            val canceled=item.copy(status="canceled")
                                            sync.assistantDao.save(canceled)
                                            if(item.type=="reminder") AssistantReminder.update(context,canceled)
                                        }
                                        append("已取消「${item.title}」。")
                                    }}) {Text("取消安排")}
                                } else Text(assistantEntryStatus(item), style=MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
        }
        val composerMessage = error.ifBlank { if (addressProblem == null) "" else "当前可使用本机功能" }
        if (composerMessage.isNotBlank()) {
            Surface(color = if (error.isBlank()) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.errorContainer,
                shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp)) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Text(composerMessage, style = MaterialTheme.typography.bodyMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (connectionIssue || addressProblem != null) TextButton(onClick = openConnection) { Text("连接说明") }
                        if (retry == text.trim()) {
                            TextButton(enabled = !busy, onClick = { send() }) { Text("重试") }
                        }
                        if (signIn) TextButton(onClick = openAccount) { Text("打开账号") }
                    }
                }
            }
        }
        Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
                OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), label = { Text("说说你想做的事") },
                    maxLines = 3, shape = RoundedCornerShape(16.dp), readOnly = busy)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    SpeechDraftButton(enabled = !busy, recognized = { speech ->
                        text = if (text.isBlank()) speech else "$text\n$speech"
                    }, failure = { error = it })
                    TextButton(onClick = openScreenAssist, enabled = !busy) { Text("屏幕识别") }
                    Spacer(Modifier.weight(1f))
                    Button(onClick = { send() }, enabled = !busy && text.isNotBlank(), modifier = Modifier.widthIn(min = 84.dp)) {
                        Text(if (busy) "处理中" else "发送")
                    }
                }
            }
        }
    }
}
