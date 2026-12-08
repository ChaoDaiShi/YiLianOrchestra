package com.yilian.orchestra

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class LifePage(val label: String) { TODAY("概览"), DETAILS("维度"), PRIVACY("数据与授权") }

internal enum class LifeDestination { KNOWLEDGE, CHOICES, MICRO, SOCIAL, FABRIC, BRIDGE, MODEL, SCREEN }

@Composable
internal fun LifeTwinPane(
    session: Session?,
    pendingDraft: LifeDraft?,
    consumeDraft: () -> Unit,
    open: (LifeDestination) -> Unit,
    openBridge: (BlendClue, String) -> Unit,
    openKnowledge: (String?) -> Unit,
) {
    val context = LocalContext.current
    val sync = remember(context) { OrchestraSync.get(context) }
    val profile = lifeTwinProfile(session)
    val store = remember(profile) { sync.lifeTwin(profile, session) }
    val collector = remember(profile) { LifeEventCollector(context, store) }
    val fabric = remember(context) { PersonalFabric(context) }
    val runs by remember(profile) { fabric.runs(profile) }.collectAsStateWithLifecycle(emptyList())
    val assistantEntries by remember(profile) { sync.assistantDao.entries(assistantProfile(session)) }.collectAsStateWithLifecycle(emptyList())
    val scope = rememberCoroutineScope()
    var page by rememberSaveable(profile) { mutableStateOf(LifePage.TODAY) }
    var domain by rememberSaveable(profile) { mutableStateOf(LifeDomain.RHYTHM) }
    var data by remember(profile) { mutableStateOf<LifeAnalysisView?>(null) }
    val analysis by remember(profile) { store.observeAnalysis() }.collectAsStateWithLifecycle(null)
    var notice by remember(profile) { mutableStateOf("") }
    var busy by remember(profile) { mutableStateOf(false) }
    var draft by remember(profile) { mutableStateOf<LifeDraft?>(null) }
    var editing by remember(profile) { mutableStateOf<LifeEvent?>(null) }
    var editorOpen by remember(profile) { mutableStateOf(false) }
    var importRows by remember(profile) { mutableStateOf<List<SpendingRow>?>(null) }
    var deleteAll by remember(profile) { mutableStateOf(false) }
    var deleteRecord by remember(profile) { mutableStateOf<LifeEvent?>(null) }
    var revoke by remember(profile) { mutableStateOf<LifeSource?>(null) }
    var sourcesOpen by rememberSaveable(profile) { mutableStateOf(false) }

    suspend fun reload() {
        data = LifeAnalysisCoordinator.evaluate(store)
    }

    fun work(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                notice = ""
                action()
                reload()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (invalid: IllegalArgumentException) {
                notice = invalid.message ?: "请核对后重试。"
            } catch (_: SecurityException) {
                notice = "系统授权已变化，请在数据与授权中核对。"
                reload()
            } catch (_: Exception) {
                notice = "没有完成这次操作，请重试。"
            } finally {
                busy = false
            }
        }
    }

    fun openEditor(source: LifeDraft? = null, original: LifeEvent? = null) {
        notice = ""
        draft = source
        editing = original
        editorOpen = true
    }

    suspend fun refreshSensors() {
        collector.collectUsage()
        collector.collectCalendar()
        val active = sync.assistantDao.entries(assistantProfile(session)).first()
        refreshSelectedAssistantEntries(store, active)
        fabric.resume(profile)
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { work { } }
    LaunchedEffect(profile, analysis?.generation) { reload() }
    LaunchedEffect(pendingDraft) {
        if (pendingDraft != null) {
            openEditor(pendingDraft)
            consumeDraft()
        }
    }

    val calendarPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { enabled ->
        work {
            if (enabled) {
                LifeCollectionWorker.schedule(context)
                collector.collectCalendar()
            } else notice = "系统日历读取未授权，本机助手计划仍可逐条导入。"
        }
    }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { enabled ->
        notice = if (enabled) "通知已授权，请核对后批准提醒。" else "通知未授权，提醒需等待授权。"
    }
    val openCsv = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) work {
            importRows = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use(SpendingCsv::read)
                    ?: error("无法读取选择的文件。")
            }
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) work {
            val contents = store.export(Instant.now())
            withContext(Dispatchers.IO) {
                val stream = context.contentResolver.openOutputStream(uri) ?: error("无法写入选择的位置。")
                stream.bufferedWriter(Charsets.UTF_8).use { it.write(contents) }
            }
            notice = "已导出当前生活档案。文件副本由你管理。"
        }
    }

    val current = data
    val snapshot = current?.snapshot ?: LifeSnapshot()
    fun enabled(source: LifeSource) = snapshot.consents.firstOrNull { it.source == source }?.enabled ?: (source == LifeSource.MANUAL)
    fun setPreference(key: String, domain: LifeDomain, kind: LifePreferenceKind, title: String, active: Boolean) {
        val prior = snapshot.preferences.firstOrNull { it.id == "ui:$key" }
        work { store.savePreference(prior?.copy(enabled = active)
            ?: LifePreference("ui:$key", domain, kind, key, title, enabled = active)) }
    }
    fun feedback(finding: LifePrediction, kind: LifeFeedbackKind) {
        work {
            val saved = store.savePrediction(finding)
            if (!saved) throw IllegalArgumentException("此判断的证据已有变化，请刷新后再反馈。")
            val now = Instant.now()
            val id = UUID.randomUUID().toString()
            if (kind == LifeFeedbackKind.OUTCOME_CONFIRMED || kind == LifeFeedbackKind.OUTCOME_MISSED) {
                val title = kind.displayName()
                val recorded = store.record(LifeEvent(
                    id, finding.domains.firstOrNull() ?: LifeDomain.GOALS, "intervention_outcome", now, now,
                    ZoneId.systemDefault(), LifeSource.MANUAL, "decision:" + finding.id + ":" + id, LifeEvidence.OUTCOME,
                    label = title,
                ))
                if (!recorded) throw IllegalArgumentException("请先在数据与授权中启用手动记录。")
                store.labelPrediction(finding.id, LifeOutcome(title, now, listOf(id)))
            }
            store.addFeedback(LifeFeedback(id, finding.id, kind, now))
        }
    }
    fun choose(finding: LifePrediction, option: LifePredictionOption) {
        when (option.action) {
            LifeAction.NO_ACTION -> feedback(finding, LifeFeedbackKind.DECLINED)
            LifeAction.LEARN -> openKnowledge(option.targetId?.removePrefix("lifeatlas:"))
            LifeAction.REVIEW_BUDGET -> { domain = LifeDomain.SPENDING; page = LifePage.DETAILS }
            LifeAction.REVIEW -> {
                domain = finding.domains.firstOrNull() ?: domain
                page = LifePage.DETAILS
            }
            LifeAction.REMINDER -> work {
                val at = option.at ?: throw IllegalArgumentException("当前方案缺少可批准的提醒时间。")
                require(store.savePrediction(finding)) { "此判断的证据已有变化，请刷新后再选择方案。" }
                fabric.proposeReminder(profile, finding.id, option.title, at)
                notice = "提醒方案已生成，可在本机干预记录中核对并批准。"
            }
            LifeAction.RESCHEDULE -> work {
                val event = snapshot.events.firstOrNull { it.eventId == option.targetId || it.sourceReference == option.targetId }
                val entry = assistantEntries.firstOrNull { "assistant:" + it.id == event?.sourceReference }
                val at = option.at
                if (entry == null || at == null || event?.endedAt == null) {
                    domain = LifeDomain.SCHEDULE
                    page = LifePage.DETAILS
                    notice = "该安排来自系统日历或手动记录，请到来源中修改后刷新。"
                } else {
                    require(store.savePrediction(finding)) { "此判断的证据已有变化，请刷新后再选择方案。" }
                    fabric.proposeReschedule(profile, finding.id, entry, at, at.plus(java.time.Duration.between(event.occurredAt, event.endedAt)))
                    notice = "改期方案已生成，可在本机干预记录中核对并批准。"
                }
            }
        }
    }

    LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (target in LifePage.entries) {
                    FilterChip(page == target, { page = target }, label = { Text(target.label) })
                }
            }
        }
        if (notice.isNotBlank()) item { Hint(notice) }
        when (page) {
            LifePage.TODAY -> {
                val acknowledged = snapshot.feedback.filter { it.kind in setOf(LifeFeedbackKind.ACCEPTED, LifeFeedbackKind.DECLINED) }
                    .mapTo(mutableSetOf(), LifeFeedback::predictionId)
                val findings = current?.findings.orEmpty().filter { it.id !in acknowledged }
                item {
                    Panel {
                        SectionTitle(if (findings.isEmpty()) "生活近况" else "值得留意的事")
                        Text(when {
                            current == null -> if (busy) "正在读取本机证据…" else "暂时无法载入证据。"
                            findings.isNotEmpty() -> "有 " + findings.size + " 项可以核对"
                            snapshot.events.isEmpty() -> "这台设备还没有生活记录。"
                            else -> "当前没有需要处理的建议。"
                        }, style = MaterialTheme.typography.titleLarge)
                        if (current != null) Hint("本机 " + snapshot.events.size + " 条记录 · " +
                            snapshot.events.map(LifeEvent::domain).distinct().size + " 个维度已有证据")
                        current?.at?.let { Hint("最近评估 " + lifeDate(it) + " · " + LIFE_MODEL_VERSION) }
                        if (enabled(LifeSource.APP_USAGE)) {
                            val latest = snapshot.coverage.filter {
                                it.source == LifeSource.APP_USAGE && it.status == CoverageStatus.OBSERVED
                            }.maxOfOrNull(ObservationCoverage::end)
                            Hint(latest?.let { "屏幕观察截至 " + lifeDate(it) }
                                ?: "目前没有可用的屏幕交互时段")
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(onClick = { openEditor() }, enabled = !busy && enabled(LifeSource.MANUAL)) { Text("记一件事") }
                            TextButton(onClick = { work { refreshSensors() } }, enabled = !busy) { Text("刷新来源") }
                        }
                    }
                }
                items(findings, key = LifePrediction::id) { finding ->
                    LifeFindingCard(finding, snapshot.events, busy,
                        onViewed = { scope.launch { store.viewPrediction(finding.id) } },
                        onUnsuitable = { feedback(finding, it) },
                        stopKind = { work { store.saveInterventions(snapshot.interventions.copy(
                            disabled = snapshot.interventions.disabled + finding.kind,
                        )) } },
                    ) { choose(finding, it) }
                }
                item {
                    Panel {
                        SectionTitle("我的关注")
                        LifePreferenceToggle("改善夜间手机使用", snapshot, LifePreferenceKeys.NIGHT_USAGE, busy) {
                            setPreference(LifePreferenceKeys.NIGHT_USAGE, LifeDomain.DIGITAL, LifePreferenceKind.GOAL, "改善夜间手机使用", it)
                        }
                        val nightGoal = snapshot.preferences.firstOrNull {
                            it.key == LifePreferenceKeys.NIGHT_USAGE && it.enabled
                        }
                        if (nightGoal != null) {
                            var minutes by remember(nightGoal.value) { mutableStateOf(nightGoal.value?.toInt()?.toString().orEmpty()) }
                            val limit = minutes.toIntOrNull()?.takeIf { it in 1..480 }
                            OutlinedTextField(minutes, { minutes = it }, Modifier.fillMaxWidth(),
                                singleLine = true, label = { Text("夜间屏幕时间目标（分钟）") })
                            TextButton(enabled = !busy && limit != null, onClick = { work {
                                store.savePreference(nightGoal.copy(value = limit?.toDouble(), unit = "minutes"))
                            } }) { Text("保存夜间目标") }
                        }
                        LifePreferenceToggle("接收机会建议", snapshot, LifePreferenceKeys.OPPORTUNITIES, busy) {
                            setPreference(LifePreferenceKeys.OPPORTUNITIES, LifeDomain.GOALS, LifePreferenceKind.DECLARED, "接收机会建议", it)
                        }
                        LifePreferenceToggle("暂停全部建议", snapshot, LifePreferenceKeys.PAUSE_SUGGESTIONS, busy) {
                            setPreference(LifePreferenceKeys.PAUSE_SUGGESTIONS, LifeDomain.GOALS, LifePreferenceKind.PROHIBITION, "暂停全部建议", it)
                        }
                        LifeInterventionControls(snapshot.interventions, busy, askPermission = {
                            if (Build.VERSION.SDK_INT >= 33)
                                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            else context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                        }) { settings -> work { store.saveInterventions(settings) } }
                        snapshot.preferences.filter { it.enabled && it.id.startsWith("personal:") }.forEach { pref ->
                            Hint(pref.label)
                        }
                        TextButton(onClick = { open(LifeDestination.MODEL) }) { Text("个人目标、偏好与记忆") }
                    }
                }
                if (runs.isNotEmpty() || snapshot.predictions.isNotEmpty()) item {
                    Panel { SectionTitle("本机干预记录") }
                }
                items(runs, key = { "run:" + it.id }) { run ->
                    LifeRunCard(run, busy, approve = {
                        work {
                            fabric.approve(run)
                            val phase = fabric.runs(profile).first().firstOrNull { it.id == run.id }?.phase
                            val finding = snapshot.predictions.firstOrNull { it.id == run.findingId }
                            if (finding != null && phase in setOf(FabricActionPhase.AUTHORIZED, FabricActionPhase.SCHEDULED,
                                FabricActionPhase.DISPATCHED, FabricActionPhase.ACKNOWLEDGED, FabricActionPhase.VERIFIED)) store.addFeedback(
                                LifeFeedback(UUID.randomUUID().toString(), finding.id, LifeFeedbackKind.ACCEPTED, Instant.now()),
                            )
                            if (phase == FabricActionPhase.VERIFIED && run.effect == "RESCHEDULE") {
                                refreshSelectedAssistantEntries(store, sync.assistantDao.entries(assistantProfile(session)).first())
                            }
                        }
                    }, cancel = { work {
                        fabric.cancel(run)
                        if (run.effect == "RESCHEDULE") refreshSelectedAssistantEntries(store, sync.assistantDao.entries(assistantProfile(session)).first())
                    } }, askPermission = {
                        if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        else context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                    })
                }
                items(snapshot.predictions.filter { it.id !in findings.map(LifePrediction::id) }, key = { "history:" + it.id }) { finding ->
                    Panel {
                        SectionTitle(finding.title)
                        val recent = snapshot.feedback.filter { it.predictionId == finding.id }.maxByOrNull { it.at }
                        val stage = snapshot.predictionLifecycle.firstOrNull { it.predictionId == finding.id }?.stage
                        Hint(finding.outcome?.label ?: recent?.kind?.displayName() ?: stage?.label ?: "等待本人反馈")
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = { feedback(finding, LifeFeedbackKind.USEFUL) }, enabled = !busy) { Text("有帮助") }
                            TextButton(onClick = { feedback(finding, LifeFeedbackKind.NOT_USEFUL) }, enabled = !busy) { Text("帮助不大") }
                        }
                        if (runCanReportOutcome(runs, finding)) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = { feedback(finding, LifeFeedbackKind.OUTCOME_CONFIRMED) }, enabled = !busy) { Text("已达成") }
                            TextButton(onClick = { feedback(finding, LifeFeedbackKind.OUTCOME_MISSED) }, enabled = !busy) { Text("未达成") }
                        }
                    }
                }
                item { LifeModuleLinks(open) }
            }
            LifePage.DETAILS -> {
                val baselines = current?.baselines.orEmpty().filter { it.domain == domain }
                val events = snapshot.events.filter { it.domain == domain }.sortedByDescending { it.occurredAt }
                item {
                    Panel {
                        LifePick("生活维度", domain, LifeDomain.entries, LifeDomain::label) { domain = it }
                        val maturity = baselines.maxByOrNull { it.maturity.ordinal }?.maturity
                            ?: if (events.isEmpty()) LifeMaturity.NO_EVIDENCE else LifeMaturity.EARLY_OBSERVATION
                        Hint(maturity.label + " · " + events.size + " 条可追溯记录")
                        if (events.isEmpty()) Hint("暂时没有这个维度的记录。")
                        TextButton(onClick = { openEditor() }, enabled = !busy && enabled(LifeSource.MANUAL)) { Text("新增这类记录") }
                    }
                }
                items(baselines, key = RoutineBaseline::id) { LifeBaselineCard(it) }
                for (link in snapshot.dependencies) {
                    val from = snapshot.events.firstOrNull { it.eventId == link.fromId }
                    val to = snapshot.events.firstOrNull { it.eventId == link.toId }
                    if (from?.domain == domain || to?.domain == domain) item(key = "dep:" + link.id) {
                        Panel { SectionTitle(link.label); Hint((from?.label ?: "计划") + " · " + (to?.label ?: "关联记录")) }
                    }
                }
                items(snapshot.relations.filter { relation ->
                    domain in setOf(relation.fromDomain, relation.toDomain) && relation.validUntil > Instant.now() &&
                        relation.status in setOf(LifeRelationStatus.PROPOSED, LifeRelationStatus.CONFIRMED)
                }, key = { "relation:" + it.id }) { relation ->
                    Panel {
                        SectionTitle(if (relation.status == LifeRelationStatus.CONFIRMED) "已确认的观察关联" else "可核对的观察关联")
                        Text(relation.explanation)
                        Hint("使用 ${relation.observations} 个观察日 · 有效至 " + lifeDate(relation.validUntil))
                        snapshot.events.filter { it.eventId in relation.evidenceIds }.take(4).forEach { event ->
                            Hint(lifeDate(event.occurredAt, event.timezone) + " · " + (event.label ?: event.domain.label))
                        }
                        if (relation.status == LifeRelationStatus.PROPOSED) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                for ((label, confirm) in listOf("确认关联" to true, "拒绝关联" to false)) {
                                    TextButton(enabled = !busy, onClick = { work {
                                        if (!store.reviewRelation(relation.id, relation.version, confirm))
                                            notice = "关联依据已更新，请重新核对。"
                                    } }) { Text(label) }
                                }
                            }
                        }
                    }
                }
                if (domain in setOf(LifeDomain.LEARNING, LifeDomain.KNOWLEDGE)) items(snapshot.knowledge, key = { "knowledge:" + it.id }) {
                    Panel { SectionTitle(it.title); Hint(it.status.label + " · " + lifeDate(it.updatedAt)) }
                }
                items(events, key = LifeEvent::eventId) { event ->
                    val clue = if (event.domain in setOf(LifeDomain.WORK, LifeDomain.DEVICE))
                        blendClue(event.label.orEmpty(), null) else null
                    LifeEvidenceCard(event, busy, { openEditor(original = event) }, { deleteRecord = event },
                        clue?.let { { openBridge(it, event.eventId) } })
                }
            }
            LifePage.PRIVACY -> {
                item {
                    Panel {
                        SectionTitle("添加证据")
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            SpeechDraftButton(enabled = !busy && enabled(LifeSource.SENSEVOICE),
                                recognized = { openEditor(LifeDraft(LifeSource.SENSEVOICE, it)) }, failure = { notice = it })
                            TextButton(onClick = { open(LifeDestination.SCREEN) }, enabled = !busy) { Text("从截图识别") }
                        }
                        TextButton(onClick = { openCsv.launch(arrayOf("text/*", "application/csv", "application/vnd.ms-excel")) },
                            enabled = !busy && enabled(LifeSource.SPENDING_IMPORT)) { Text("选择 CSV 账目或预算") }
                        Hint("默认支出表头为 " + SpendingCsv.header +
                            "。可在末列加 kind 并用 expense 或 monthly_budget 标明类型。时间需含时区偏移。")
                        TextButton(onClick = { sourcesOpen = !sourcesOpen }, enabled = enabled(LifeSource.LOCAL_AGENDA)) {
                            Text(if (sourcesOpen) "收起助手计划" else "选择要导入的助手计划")
                        }
                        if (sourcesOpen && enabled(LifeSource.LOCAL_AGENDA)) {
                            for (entry in assistantEntries) {
                                val event = entry.asLifeAgenda(Instant.now()) ?: continue
                                TextButton(onClick = { work {
                                    val already = snapshot.events.filter {
                                        it.sourceType == LifeSource.LOCAL_AGENDA && it.sourceReference.startsWith("assistant:") &&
                                            it.eventId != event.eventId
                                    }
                                    val count = store.reconcileAgenda("assistant:", already + event)
                                    notice = if (count > 0) "已更新这项本机计划。" else "没有新增可导入的安排。"
                                } }, enabled = !busy) { Text(entry.title + " · " + lifeDate(event.occurredAt)) }
                            }
                        }
                    }
                }
                item {
                    Panel {
                        SectionTitle("授权管理")
                        Hint("原始生活证据存于本机。撤回来源将清理该来源的本机证据及相关推导。")
                        for (source in LifeSource.entries) {
                            LifeSourceRow(source, enabled(source), busy) { active ->
                                if (!active) revoke = source else work {
                                    store.setConsent(source, true)
                                    if (source == LifeSource.APP_USAGE && context.lifeUsageAllowed() ||
                                        source == LifeSource.LOCAL_AGENDA && context.lifeCalendarAllowed()
                                    ) LifeCollectionWorker.schedule(context)
                                }
                            }
                            if (source == LifeSource.LOCAL_AGENDA && enabled(source)) {
                                TextButton(onClick = {
                                    if (context.lifeCalendarAllowed()) work { collector.collectCalendar() }
                                    else calendarPermission.launch(Manifest.permission.READ_CALENDAR)
                                }, enabled = !busy) { Text(if (context.lifeCalendarAllowed()) "读取系统日历" else "授权系统日历") }
                            }
                            if (source == LifeSource.APP_USAGE && enabled(source)) {
                                TextButton(onClick = {
                                    if (context.lifeUsageAllowed()) work { collector.collectUsage() }
                                    else context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                                }, enabled = !busy && Build.VERSION.SDK_INT >= 28) {
                                    Text(if (context.lifeUsageAllowed()) "刷新屏幕记录" else "打开系统使用情况访问设置")
                                }
                            }
                        }
                    }
                }
                item {
                    Panel {
                        SectionTitle("本机档案")
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(onClick = { export.launch("life-twin.json") }, enabled = !busy) { Text("导出 JSON") }
                            TextButton(onClick = { deleteAll = true }, enabled = !busy) { Text("删除全部生活档案") }
                        }
                    }
                }
                item { LifeTwinSummaryPanel(snapshot, session, current?.baselines.orEmpty()) }
            }
        }
    }
    if (editorOpen) LifeEventEditor(domain, draft, editing,
        snapshot.events.filter { it.eventType == LifeEventTypes.AGENDA && it.occurredAt > Instant.now() },
        sourceEnabled = ::enabled, saveError = notice, busy = busy,
        dismiss = { editorOpen = false }, save = { event, anchor, grant ->
            work {
                if (grant) store.setConsent(event.sourceType, true)
                val saved = if (editing != null) store.correct(event) else store.record(event)
                if (saved && anchor != null) store.saveDependency(LifeDependency(
                    lifeStableId(anchor.eventId + "/" + event.eventId), anchor.eventId, event.eventId,
                    LifeDependencyKind.EXPLICIT_DEPENDENCY, "到达事项前预留行程时间", listOf(anchor.eventId, event.eventId),
                ))
                if (saved) {
                    editorOpen = false
                    notice = "已保存本机证据。"
                } else notice = "记录未保存，请检查来源授权。"
            }
        })
    importRows?.let { rows ->
        AlertDialog(onDismissRequest = { importRows = null }, title = { Text("核对要导入的账目") }, text = {
            Column(Modifier.heightIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Hint("共 " + rows.size + " 条。相同的记录 ID 已入档时会跳过。")
                for (row in rows.take(5)) Text(lifeDate(row.time.toInstant(), row.time.offset) + " · " +
                    row.category + " · " + row.amount.toPlainString() + " " + row.currency)
            }
        }, confirmButton = {
            TextButton(onClick = { work {
                val now = Instant.now()
                val count = store.recordAll(rows.map { it.asLifeSpendingEvent(now) })
                importRows = null
                notice = "已导入 $count 条账目。"
            } }, enabled = !busy) { Text("确认导入") }
        }, dismissButton = { TextButton(onClick = { importRows = null }) { Text("取消") } })
    }
    deleteRecord?.let { event ->
        LifeConfirmDelete("删除这条本机证据？", "关联的模型判断将根据余下证据重新计算。", busy,
            dismiss = { deleteRecord = null }, confirm = { work { store.deleteEvent(event.eventId); deleteRecord = null } })
    }
    revoke?.let { source ->
        LifeConfirmDelete("撤回" + source.displayName() + "授权？", "撤回后会停止采集并删除此来源的本机证据。", busy,
            dismiss = { revoke = null }, confirm = { work { store.setConsent(source, false); revoke = null } })
    }
    if (deleteAll) LifeConfirmDelete("删除全部生活档案？", "将删除本机生活证据、授权、干预记录和等待中的提醒。", busy,
        dismiss = { deleteAll = false }, confirm = { work { fabric.purge(profile); store.deleteAll(); deleteAll = false } })
}

internal fun lifeDate(at: Instant, zone: ZoneId = ZoneId.systemDefault()): String =
    at.atZone(zone).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.SIMPLIFIED_CHINESE))
