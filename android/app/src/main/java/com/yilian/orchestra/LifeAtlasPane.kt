package com.yilian.orchestra

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private val knowledgeTopics = linkedMapOf(
    "" to "全部",
    "cinema" to "观影",
    "traffic" to "交通",
    "digital" to "数字生活",
    "public_service" to "公共服务",
    "home_life" to "居家安全",
    "learning_work" to "学习工作",
    "social" to "社交沟通",
    "health" to "健康常识",
)

private val correctionCategories = linkedMapOf("fact" to "事实错误", "source" to "来源问题", "scope" to "适用范围", "other" to "其他")
private val correctionStatuses = mapOf("pending" to "等待维护者处理", "resolved" to "已处理", "dismissed" to "未采纳")

private class KnowledgeCard(private val data: JSONObject) {
    val id: String get() = data.getString("id")
    val title: String get() = data.getString("title")
    val topic: String get() = data.getString("topic")
    val topicLabel: String get() = knowledgeTopics[topic] ?: topic
    val region: String get() = data.getString("region")
    val riskLabel: String get() = if (data.optString("risk") == "high") "高风险" else "低风险"
    val highRisk: Boolean get() = data.getString("risk") == "high"
    val reviewDue: String get() = data.getString("review_due")
    val version: JSONObject get() = data.getJSONObject("version")
    val revision: Int get() = version.getInt("revision")
    val progressKey: String get() = "answer.$id.$revision"
    val summary: String get() = data.getString("summary")
    val details: String get() = data.getString("details")
    val appliesWhen: String get() = data.getString("applies_when")
    val sources: JSONArray get() = data.getJSONArray("sources")
    val steps: List<JSONObject> get() = data.getJSONArray("steps").objects()
    val exercise: JSONObject? get() = data.optJSONObject("interactive_spec")

    fun available(today: LocalDate): Boolean = data.getString("availability") == "available" &&
        cinemaClaimCurrent(reviewDue, today)

    fun encode(): JSONObject = data
}

private class KnowledgeSituation(private val data: JSONObject) {
    val id: String get() = data.getString("id")
    val title: String get() = data.getString("title")
    val prompt: String get() = data.getString("prompt")
    val articles: List<JSONObject> get() = data.getJSONArray("articles").objects()
}

private data class KnowledgeFilter(val query: String, val topic: String, val region: String) {
    val empty: Boolean get() = query.isBlank() && topic.isBlank() && region.isBlank()

    fun querySuffix(): String {
        val fields = mapOf("query" to query, "topic" to topic, "region" to region).filterValues { it.isNotBlank() }
        if (fields.isEmpty()) return ""
        return fields.entries.joinToString("&", prefix = "?") { "${it.key}=${apiQueryParam(it.value)}" }
    }

    fun matches(card: KnowledgeCard, today: LocalDate): Boolean {
        if (topic.isNotEmpty() && topic != card.topic) return false
        if (region.isNotEmpty() && !card.region.equals("global", true) &&
            !region.equals(card.region, true) && !region.startsWith(card.region + "-", true)) return false
        if (query.isEmpty() || card.title.contains(query, true) || card.id.contains(query, true)) return true
        return !card.highRisk && card.available(today) && listOf(card.summary, card.details, card.appliesWhen).any { it.contains(query, true) }
    }
}

private class KnowledgeStore(context: Context) {
    private val settings = context.getSharedPreferences("lifeatlas", Context.MODE_PRIVATE)

    fun cards(): List<KnowledgeCard> =
        JSONArray(settings.getString("cards", "[]")).objects().map(::KnowledgeCard)

    fun write(cards: List<KnowledgeCard>) {
        settings.edit().putString("cards", JSONArray(cards.map(KnowledgeCard::encode)).toString()).apply()
    }

    fun attempts(): Map<String, Int> =
        settings.all.filterKeys { it.startsWith("answer.") }.mapValues { (_, value) -> value as Int }

    fun answer(card: KnowledgeCard, choice: Int) {
        settings.edit().putInt(card.progressKey, choice).apply()
    }
}

private fun JSONArray.objects(): List<JSONObject> = List(length(), this::getJSONObject)

@Composable
internal fun LifeAtlasPane(session: Session?, requestedTopicId: String?, consumeRequest: () -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { KnowledgeStore(context) }
    val api = remember { GoalApi(BuildConfig.API_URL) }
    val scope = rememberCoroutineScope()
    val profile = lifeTwinProfile(session)
    val lifeStore = remember(context, profile) { OrchestraSync.get(context).lifeTwin(profile, session) }
    val today = LocalDate.now(ZoneOffset.UTC)
    var query by rememberSaveable { mutableStateOf("") }
    var topic by rememberSaveable { mutableStateOf("") }
    var region by rememberSaveable { mutableStateOf("") }
    var situations by remember { mutableStateOf(emptyList<KnowledgeSituation>()) }
    var selectedSituationId by rememberSaveable { mutableStateOf<String?>(null) }
    val selectedSituation = situations.firstOrNull { it.id == selectedSituationId }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var cache by remember { mutableStateOf(store.cards()) }
    var attempts by remember { mutableStateOf(store.attempts()) }
    var matches by remember { mutableStateOf<List<KnowledgeCard>>(emptyList()) }
    var searched by remember { mutableStateOf(false) }
    var freshSearchIds by remember { mutableStateOf(emptySet<String>()) }
    var freshDetailId by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    fun save(cards: List<KnowledgeCard>) {
        cache = cards
        store.write(cards)
    }

    fun merge(cards: List<KnowledgeCard>) {
        save((cache.associateBy { it.id } + cards.associateBy { it.id }).values.toList())
    }

    fun search() {
        if (busy) return
        searched = true
        val filter = KnowledgeFilter(query.trim(), topic, region.trim())
        busy = true
        message = ""
        freshSearchIds = emptySet()
        matches = cache.filter { filter.matches(it, today) }
        scope.launch {
            try {
                val response = api.publicGet("/lifeatlas/knowledge" + filter.querySuffix())
                val cards = response.getJSONArray("items").objects().map(::KnowledgeCard)
                if (filter.empty) save(cards) else merge(cards)
                matches = cards
                freshSearchIds = cards.map(KnowledgeCard::id).toSet()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                message = if (cache.isEmpty()) "暂时无法连接知识库。联网后可搜索并保存已查看的知识。"
                else "暂时无法连接知识库，正在搜索本机已缓存的条目。"
            } finally {
                busy = false
            }
        }
    }

    fun open(id: String) {
        if (busy) return
        selectedId = id
        freshDetailId = null
        message = ""
        busy = true
        scope.launch {
            try {
                val updated = KnowledgeCard(api.publicGet("/lifeatlas/knowledge/" + apiQueryParam(id)))
                merge(listOf(updated))
                freshDetailId = id
                matches = matches.map { if (it.id == id) updated else it }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (error is ApiException && error.status == 404) {
                    save(cache.filterNot { it.id == id })
                    matches = matches.filterNot { it.id == id }
                    selectedId = null
                    message = "此条目已从知识库移除。"
                } else {
                    message = "暂时无法获取最新版本，正在显示本机缓存。"
                }
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(Unit) {
        val target = requestedTopicId ?: selectedId
        if (requestedTopicId != null) consumeRequest()
        target?.let(::open)
    }

    fun loadSituations() = scope.launch {
        try {
            situations = api.publicGet("/lifeatlas/situations")
                .getJSONArray("items").objects().map(::KnowledgeSituation)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // The existing knowledge search and offline cache remain usable.
        }
    }
    BackHandler(selectedId != null) { selectedId = null; message = "" }

    val detail = cache.firstOrNull { it.id == selectedId }
    if (selectedId != null) {
        LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = contentPadding,
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { TextButton(onClick = { selectedId = null; message = "" }) { Text("返回知识目录") } }
            if (message.isNotEmpty()) item { Hint(message) }
            if (detail != null) item {
                KnowledgeDetail(detail, today, !detail.highRisk || freshDetailId == detail.id, attempts[detail.progressKey]) { choice ->
                    store.answer(detail, choice)
                    attempts = attempts + (detail.progressKey to choice)
                }
            }
            if (detail?.available(today) == true && (!detail.highRisk || freshDetailId == detail.id)) item {
                LifeKnowledgeFeedback(detail, attempts[detail.progressKey], lifeStore)
            }
            if (detail != null) item { KnowledgeCorrections(detail) }
        }
        return
    }

    LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (situations.isNotEmpty()) item {
            Panel {
                SectionTitle("你现在遇到了什么？")
                for (situation in situations) {
                    FilterChip(selectedSituationId == situation.id,
                        { selectedSituationId = situation.id },
                        label = { Text(situation.title) })
                }
                selectedSituation?.let { situation ->
                    Hint(situation.prompt)
                    for (article in situation.articles) {
                        val suffix = if (article.getString("availability") == "needs_review") "（待复核）" else ""
                        TextButton(enabled = !busy, onClick = { open(article.getString("id")) }) {
                            Text(article.getString("title") + suffix)
                        }
                    }
                }
            }
        }
        item {
            Panel {
                OutlinedTextField(query, { query = it.take(120) }, Modifier.fillMaxWidth(),
                    label = { Text("搜索关键词") }, singleLine = true)
                for (part in knowledgeTopics.entries.chunked(3)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for ((key, label) in part) FilterChip(topic == key, { topic = key }, label = { Text(label) })
                    }
                }
                OutlinedTextField(region, { region = it.take(30) }, Modifier.fillMaxWidth(),
                    label = { Text("地域（选填）") }, placeholder = { Text("CN 或 global") }, singleLine = true)
                Button(enabled = !busy, onClick = ::search) {
                    Text(if (busy) "正在查询" else if (query.isBlank() && topic.isBlank() && region.isBlank()) "浏览公共知识" else "搜索知识")
                }
                if (situations.isEmpty()) TextButton(onClick = { loadSituations() }) { Text("按问题查知识") }
                if (!searched) Hint("输入关键词、选择主题，或浏览公共知识。")
                if (message.isNotEmpty()) Hint(message)
            }
        }
        if (searched && !busy && matches.isEmpty()) item { Hint("没有找到符合条件的条目。") }
        items(matches, key = KnowledgeCard::id) { card ->
            Panel {
                SectionTitle(card.title)
                Hint("${card.topicLabel} · ${card.region}")
                if (card.available(today) && (!card.highRisk || card.id in freshSearchIds)) {
                    Text(card.summary)
                    val answer = attempts[card.progressKey]
                    if (answer != null) Hint(if (answer == card.exercise?.getInt("answer")) "练习已完成" else "练习进行中")
                } else Hint("待复核 · 暂停学习内容")
                TextButton(onClick = { open(card.id) }) { Text("查看条目") }
            }
        }
    }
}

@Composable
private fun LifeKnowledgeFeedback(card: KnowledgeCard, attempt: Int?, store: LifeTwinStore) {
    val scope = rememberCoroutineScope()
    var enabled by remember(store) { mutableStateOf(false) }
    var known by remember(store, card.id) { mutableStateOf<LifeKnowledgeStatus?>(null) }
    var notice by remember(store, card.id) { mutableStateOf("") }
    var busy by remember(store, card.id) { mutableStateOf(false) }
    val topic = "lifeatlas:" + card.id
    LaunchedEffect(store, card.id) {
        enabled = store.consent(LifeSource.LEARNING_FEEDBACK)?.enabled == true
        if (enabled) known = store.snapshot().knowledge.firstOrNull { it.topicId == topic }?.status
    }
    if (!enabled) return

    fun record(status: LifeKnowledgeStatus) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val now = Instant.now()
                val reference = topic + ":" + card.revision + ":" + status.name
                val eventId = lifeStableId(reference)
                store.record(LifeEvent(
                    eventId, LifeDomain.KNOWLEDGE, LifeEventTypes.KNOWLEDGE, now, now, ZoneId.systemDefault(),
                    LifeSource.LEARNING_FEEDBACK, reference, LifeEvidence.OUTCOME,
                    label = card.title, category = card.topic,
                ))
                val saved = store.saveKnowledge(LifeKnowledge(lifeStableId(topic), topic, card.title, status, now, listOf(eventId)))
                if (saved) known = status
                notice = if (saved) "已更新本机学习状态。" else "记录未保存，请核对学习反馈授权。"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                notice = "无法保存这次反馈，可重试。"
            } finally {
                busy = false
            }
        }
    }
    Panel {
        SectionTitle("生活孪生中的学习状态")
        known?.let { Hint(it.label) }
        TextButton(onClick = { record(LifeKnowledgeStatus.UNFAMILIAR) }, enabled = !busy) { Text("我还不熟悉") }
        TextButton(onClick = { record(LifeKnowledgeStatus.LEARNED) }, enabled = !busy) { Text("我已学习") }
        if (attempt != null) {
            val understood = attempt == card.exercise?.optInt("answer")
            TextButton(onClick = { record(if (understood) LifeKnowledgeStatus.PRACTICED else LifeKnowledgeStatus.NEEDS_REVIEW) },
                enabled = !busy) { Text("记录这次练习结果") }
        }
        if (notice.isNotBlank()) Hint(notice)
    }
}

@Composable
private fun KnowledgeDetail(card: KnowledgeCard, today: LocalDate, liveReview: Boolean, answer: Int?, submit: (Int) -> Unit) {
    var exerciseOpen by rememberSaveable(card.progressKey) { mutableStateOf(false) }
    Panel {
        SectionTitle(card.title)
        Hint("${card.topicLabel} · ${card.region} · ${card.riskLabel}")
        Hint("版本 ${card.revision} · 复核截止 ${card.reviewDue}")
        if (liveReview && card.available(today)) {
            Text(card.summary, style = MaterialTheme.typography.titleSmall)
            Text(card.details)
            Text("适用条件", style = MaterialTheme.typography.titleSmall)
            Text(card.appliesWhen)
            if (card.steps.isNotEmpty()) {
                Text("步骤", style = MaterialTheme.typography.titleSmall)
                for ((index, step) in card.steps.withIndex()) {
                    Text("${index + 1}. ${step.getString("title")}")
                    Hint(step.getString("description"))
                }
            }
            card.exercise?.let {
                TextButton(onClick = { exerciseOpen = !exerciseOpen }) {
                    Text(if (exerciseOpen) "收起练习" else "开始练习")
                }
                if (exerciseOpen) KnowledgeExercise(card.progressKey, it, answer, submit)
            }
        } else {
            Text(if (!liveReview) "该条目需联网核对最新审校状态。可查看出处和版本。"
                else "该条目待复核。可查看出处和版本。")
        }
        LifeAtlasSources(card.sources)
    }
}

@Composable
private fun KnowledgeCorrections(card: KnowledgeCard) {
    val context = LocalContext.current
    val sync = remember(context) { OrchestraSync.get(context) }
    val scope = rememberCoroutineScope()
    val path = "/lifeatlas/knowledge/${apiQueryParam(card.id)}/corrections"
    var expanded by rememberSaveable(card.id) { mutableStateOf(false) }
    var description by rememberSaveable(card.progressKey) { mutableStateOf("") }
    var link by rememberSaveable(card.progressKey) { mutableStateOf("") }
    var category by rememberSaveable(card.progressKey) { mutableStateOf("fact") }
    var pendingKey by rememberSaveable(card.progressKey) { mutableStateOf<String?>(null) }
    var reports by remember(card.id) { mutableStateOf(emptyList<JSONObject>()) }
    var busy by remember(card.id) { mutableStateOf(false) }
    var feedback by remember(card.id) { mutableStateOf("") }
    val session = sync.sessions.load()

    fun refresh() {
        val actor = sync.sessions.load() ?: return
        if (busy) return
        busy = true
        feedback = ""
        scope.launch {
            try {
                reports = sync.remote.publicGet(path, actor).getJSONArray("items").objects()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                feedback = (failure as? ApiException)?.detail?.ifBlank { null }
                    ?: failure.message ?: "暂时无法读取我的纠错。"
            } finally {
                busy = false
            }
        }
    }

    fun submit() {
        val actor = sync.sessions.load() ?: return
        if (busy || description.isBlank()) return
        val key = pendingKey ?: UUID.randomUUID().toString().also { pendingKey = it }
        val payload = json("revision" to card.revision, "category" to category, "description" to description.trim(),
            "source_url" to (link.trim().ifBlank { null } ?: JSONObject.NULL))
        busy = true
        feedback = ""
        scope.launch {
            try {
                val report = JSONObject(sync.remote.fabricPost(actor, path, payload, key))
                reports = listOf(report) + reports.filterNot { it.optString("id") == report.getString("id") }
                pendingKey = null
                description = ""
                link = ""
                feedback = "已提交给维护者。"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                feedback = (failure as? ApiException)?.detail?.ifBlank { null }
                    ?: failure.message ?: "纠错提交失败，请重试。"
            } finally {
                busy = false
            }
        }
    }

    Panel {
        TextButton(onClick = {
            expanded = !expanded
            if (expanded) refresh()
        }) { Text(if (expanded) "收起纠错与处理结果" else "纠错与处理结果") }
        if (expanded && session == null) Hint("请先从账号页面登录，再提交纠错或查看处理结果。")
        if (expanded && session != null) {
            for (part in correctionCategories.entries.chunked(2)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((key, label) in part) FilterChip(category == key, { category = key; pendingKey = null },
                        label = { Text(label) }, enabled = !busy)
                }
            }
            OutlinedTextField(description, { description = it.take(1000); pendingKey = null }, Modifier.fillMaxWidth(),
                label = { Text("问题说明") }, enabled = !busy)
            OutlinedTextField(link, { link = it; pendingKey = null }, Modifier.fillMaxWidth(),
                label = { Text("公开出处（选填）") }, singleLine = true, enabled = !busy)
            Button(enabled = !busy && description.isNotBlank(), onClick = ::submit) { Text("提交纠错") }
            TextButton(enabled = !busy, onClick = ::refresh) { Text("刷新处理结果") }
            if (busy) Hint("正在连接知涟知识库。")
            if (feedback.isNotBlank()) Hint(feedback)
            for (report in reports) {
                val status = report.getString("status")
                Text("第 ${report.getInt("revision")} 版 · ${correctionStatuses[status] ?: status}",
                    style = MaterialTheme.typography.titleSmall)
                Text(report.getString("description"))
                if (!report.isNull("decision_reason")) Hint(report.getString("decision_reason"))
                if (!report.isNull("resolution_revision")) Hint("处理关联第 ${report.getInt("resolution_revision")} 版")
            }
        }
    }
}

@Composable
private fun KnowledgeExercise(key: String, data: JSONObject, answer: Int?, submit: (Int) -> Unit) {
    var choice by rememberSaveable(key) { mutableStateOf(answer) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SectionTitle("练习")
        Text(data.getString("question"))
        val choices = data.getJSONArray("choices")
        for (index in 0 until choices.length()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(choice == index, onClick = { choice = index })
                TextButton(onClick = { choice = index }) { Text(choices.getString(index)) }
            }
        }
        Button(enabled = choice != null, onClick = { choice?.let(submit) }) { Text("提交答案") }
        if (answer != null) {
            Text(if (answer == data.getInt("answer")) "回答正确，已记录本机学习进度。" else "可以调整选项后再试。")
            Hint(data.getString("explanation"))
        }
    }
}

@Composable
internal fun LifeAtlasSources(sources: JSONArray) {
    val uri = LocalUriHandler.current
    for (source in sources.objects()) {
        TextButton(onClick = { uri.openUri(source.getString("url")) }) {
            Text("官方出处 · ${source.getString("publisher")}")
        }
        Text("查阅于 ${source.getString("accessed_at")} · ${source.getString("validity")}",
            style = MaterialTheme.typography.bodySmall)
    }
}
