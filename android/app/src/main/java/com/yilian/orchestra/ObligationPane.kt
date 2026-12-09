package com.yilian.orchestra

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private enum class ObligationTab(val title: String) {
    PROGRESS("进度"), STEPS("步骤"), SANDBOX("计划沙盘"), HISTORY("修订与证据"),
}

private val obligationProgressLabels = linkedMapOf(
    "preparing" to "准备中",
    "executing" to "执行中",
    "submitted" to "本人报告已提交",
    "reported_done" to "本人报告已完成",
    "unknown" to "结果未知",
    "failed" to "本人报告失败",
)

private val obligationRouteModes = linkedMapOf(
    "walking" to "步行", "bicycling" to "骑行", "transit" to "公交", "driving" to "驾车",
)

private data class ObligationStepInput(
    val id: String,
    val title: String = "",
    val minutes: String = "",
    val dependsOn: Set<String> = emptySet(),
    val completed: Boolean = false,
    val resource: String = "",
    val location: String = "",
    val proofIds: Set<String> = emptySet(),
) {
    fun toStep(): ObligationStep {
        require(title.isNotBlank()) { "请填写每个步骤的名称。" }
        val duration = minutes.trim().toLongOrNull()?.takeIf { it > 0 }
        requireNotNull(duration) { "请为「${title.trim()}」填写大于零的整数分钟。" }
        return ObligationStep(id, title.trim(), duration, dependsOn, completed, resource.trim(), location.trim(), proofIds)
    }
}

private data class ObligationSandboxInput(
    val earliest: String,
    val arrival: String,
    val preparation: String,
    val buffer: String,
    val priority: String,
    val resources: String,
    val route: ObligationRoute?,
    val routeRequired: Boolean,
    val interStepRoutes: List<ObligationRoute>,
) {
    fun toWorkspace(steps: List<ObligationStepInput>): ObligationWorkspace = ObligationWorkspace(
        steps = steps.map(ObligationStepInput::toStep),
        earliestStart = parseSandboxTime(earliest, "最早开始时间"),
        arrival = parseSandboxTime(arrival, "到达时间"),
        preparationMinutes = parseSandboxMinutes(preparation, "准备时长"),
        bufferMinutes = parseSandboxMinutes(buffer, "缓冲时长"),
        priority = priority,
        availableResources = resources.split(',', '，', '、', '\n').map(String::trim).filter(String::isNotEmpty).toSet(),
        route = route,
        routeRequired = routeRequired,
        interStepRoutes = interStepRoutes,
    )
}

private data class ObligationPreviewInputs(
    val workspace: ObligationWorkspace,
    val agenda: List<AssistantEntry>,
    val entry: AssistantEntry,
    val revision: Int?,
)

private data class ObligationRouteCandidate(val route: ObligationRoute, val city: String, val transitCode: String) {
    fun matches(origin: String, destination: String, city: String, transitCode: String) =
        route.origin == origin && route.destination == destination && this.city == city &&
            (route.mode != "transit" || this.transitCode == transitCode)
}

private data class ObligationRouteComparison(
    val inputs: ObligationPreviewInputs,
    val results: Map<ObligationRoute, ObligationPlanningResult>,
)

private fun ObligationRoute.expiresAt(): Instant = routeExpiresAt(fetchedAt, receivedAt)
private fun ObligationRoute.freshAt(now: Instant): Boolean = routeFreshAt(fetchedAt, receivedAt, now)

private data class ObligationLoad(val obligation: Obligation?)

private fun parseSandboxTime(raw: String, field: String): Instant? =
    if (raw.isBlank()) null else runCatching { dailyTime(raw)?.toInstant() }
        .getOrElse { throw IllegalArgumentException("${field}格式有误，请使用「年-月-日 时:分」。") }

private fun parseSandboxMinutes(raw: String, field: String): Long {
    if (raw.isBlank()) return 0
    return requireNotNull(raw.trim().toLongOrNull()?.takeIf { it >= 0 }) { "${field}需要填写大于或等于零的整数分钟。" }
}

private fun Instant.localTimeText(): String = formatTime(atZone(ZoneId.systemDefault()).toOffsetDateTime())

private fun Instant.editorTimeText(): String = atZone(ZoneId.systemDefault()).toOffsetDateTime().toString()

private fun AssistantEntry.obligationStatus(): String =
    if (status == "active") "待开始" else obligationProgressLabels[status] ?: assistantEntryStatus(this)

@Composable
internal fun ObligationPane(session: Session?, entryId: String, onAssistant: (AssistantEntry) -> Unit) {
    val context = LocalContext.current
    val profile = assistantProfile(session)
    val store = remember(context) { ObligationStore(context) }
    val sync = remember(context) { OrchestraSync.get(context) }
    val observed by remember(profile, entryId) { store.observe(profile, entryId).map(::ObligationLoad) }
        .collectAsStateWithLifecycle(initialValue = null)
    val entries by remember(profile) { sync.assistantDao.entries(profile) }.collectAsStateWithLifecycle(initialValue = emptyList())
    val obligation = observed?.obligation
    if (obligation == null) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
            item { Panel { Text(if (observed == null) "正在读取义务记录…" else "此档案当前没有可打开的义务记录。") } }
        }
        return
    }

    val scope = rememberCoroutineScope()
    var tab by remember(profile, entryId) { mutableStateOf(ObligationTab.PROGRESS) }
    var notice by remember(profile, entryId) { mutableStateOf("") }
    var error by remember(profile, entryId) { mutableStateOf("") }
    var busy by remember(profile, entryId) { mutableStateOf(false) }
    var applying by remember(profile, entryId) { mutableStateOf(false) }
    var transfer by remember(profile, entryId) { mutableStateOf(false) }
    var recordState by remember(profile, entryId) { mutableStateOf<String?>(null) }
    var reportNote by remember(profile, entryId) { mutableStateOf("") }
    var steps by remember(profile, entryId, obligation.workspace) {
        mutableStateOf(obligation.workspace.steps.map {
            ObligationStepInput(it.id, it.title, it.minutes.toString(), it.dependsOn, it.completed, it.resource, it.location, it.proofIds)
        })
    }
    var sandbox by remember(profile, entryId, obligation.workspace) {
        val saved = obligation.workspace
        mutableStateOf(ObligationSandboxInput(
            saved.earliestStart?.editorTimeText().orEmpty(), saved.arrival?.editorTimeText().orEmpty(),
            saved.preparationMinutes.takeIf { it > 0 }?.toString().orEmpty(),
            saved.bufferMinutes.takeIf { it > 0 }?.toString().orEmpty(), saved.priority,
            saved.availableResources.sorted().joinToString("、"), saved.route, saved.routeRequired, saved.interStepRoutes,
        ))
    }
    var plan by remember(profile, entryId) { mutableStateOf<ObligationPlanningResult?>(null) }
    var routeCandidates by remember(profile, entryId) { mutableStateOf<List<ObligationRouteCandidate>>(emptyList()) }
    var comparison by remember(profile, entryId) { mutableStateOf<ObligationRouteComparison?>(null) }
    var routeClock by remember(profile, entryId) { mutableStateOf(Instant.now()) }
    LaunchedEffect(routeCandidates, sandbox.route) {
        while (true) {
            val now = Instant.now()
            routeClock = now
            val fresh = routeCandidates.filter { it.route.freshAt(now) }
            if (fresh != routeCandidates) routeCandidates = fresh
            val expiry = (fresh.map(ObligationRouteCandidate::route) + listOfNotNull(sandbox.route))
                .map(ObligationRoute::expiresAt).filter { it > now }.minOrNull() ?: break
            delay(Duration.between(now, expiry).toMillis() + 1)
        }
    }
    val activeSchedules = entries.filter { it.type == "agenda" && it.id != entryId && it.status in obligationOpenStates }
    val latestRevision = obligation.revisions.firstOrNull()?.revision
    var planInputs by remember(profile, entryId) { mutableStateOf<ObligationPreviewInputs?>(null) }
    val workspaceDraft = remember(sandbox, steps) { runCatching { sandbox.toWorkspace(steps) }.getOrNull() }
    val comparisonInputs = workspaceDraft?.let { ObligationPreviewInputs(it.copy(route = null), activeSchedules, obligation.entry, latestRevision) }
    val comparisonResults = comparison?.takeIf { it.inputs == comparisonInputs }?.results.orEmpty()
    val latestPlan = plan?.takeIf {
        val reviewed = planInputs
        reviewed != null && reviewed.agenda == activeSchedules && reviewed.entry == obligation.entry &&
            reviewed.revision == latestRevision && reviewed.workspace == workspaceDraft &&
            reviewed.workspace.route?.freshAt(routeClock) != false
    }

    fun work(block: suspend () -> String) {
        if (busy) return
        busy = true
        notice = ""
        error = ""
        scope.launch {
            try {
                notice = block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "暂时无法完成这次操作。"
            } finally {
                busy = false
            }
        }
    }

    fun saveWorkspace() {
        work {
            store.saveWorkspace(profile, obligation, sandbox.toWorkspace(steps))
            "工作区已保存。"
        }
    }

    fun queryRoute(origin: String, destination: String, mode: String, city: String, cityCode: String,
        receive: (ObligationRoute) -> Unit) {
        work {
            val actor = checkNotNull(session) { "登录后可查询高德路线。" }
            val input = json("origin" to origin, "destination" to destination, "modes" to JSONArray(listOf(mode)),
                "city" to city, "transit_city_code" to cityCode.takeIf(String::isNotBlank))
            val reply = JSONObject(sync.remote.fabricPost(actor, "/daily/routes", input, UUID.randomUUID().toString()))
            val choices = reply.getJSONArray("routes")
            val available = checkNotNull((0 until choices.length()).map(choices::getJSONObject)
                .firstOrNull { it.optString("mode") == mode }) { "本次没有返回所选方式的路线。" }
            check(available.optString("status") == "available") {
                available.optString("reason").ifBlank { "暂时无法取得这条路线。" }
            }
            receive(ObligationRoute(available.getLong("minutes"), mode, Instant.parse(available.getString("fetched_at")),
                origin, destination, available.optString("navigation"), receivedAt = Instant.now()))
            "已取得本次路线。"
        }
    }

    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) scope.launch { restoreDailyReminders(context) }
    }
    if (applying) AlertDialog(
        onDismissRequest = { applying = false },
        title = { Text("应用行动提醒") },
        text = { Text("按当前要求和日程重新计算，并保存准备、出发或首步开始提醒。") },
        confirmButton = { TextButton(onClick = {
            applying = false
            work {
                val count = store.applyPlan(profile, obligation, sandbox.toWorkspace(steps))
                if (Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                "已排程 $count 项行动提醒。"
            }
        }) { Text("确认排程") } },
        dismissButton = { TextButton(onClick = { applying = false }) { Text("返回") } },
    )

    val proofPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) work {
            store.addFile(profile, entryId, uri)
            "已记录所选文件作为本人提供的证据。"
        }
    }
    val entry = obligation.entry
    LazyColumn(
        Modifier.fillMaxSize().imePadding(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Panel {
                SectionTitle(entry.title)
                Text(entry.obligationStatus())
                entry.startAt?.let { raw ->
                    val date = runCatching { formatTime(OffsetDateTime.parse(raw)) }.getOrDefault(raw)
                    Text((if (entry.type == "agenda") "开始 " else "截止 ") + date)
                }
                entry.endAt?.takeIf { entry.type == "agenda" }?.let { raw ->
                    Text("结束 " + runCatching { formatTime(OffsetDateTime.parse(raw)) }.getOrDefault(raw))
                }
                if (entry.details.isNotBlank()) Text(entry.details)
                TextButton(onClick = { onAssistant(entry) }) { Text("在助手中继续") }
            }
        }
        item {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (option in ObligationTab.entries) {
                    FilterChip(selected = tab == option, onClick = { tab = option }, label = { Text(option.title) })
                }
            }
        }
        if (error.isNotBlank() || notice.isNotBlank()) item {
            Text(error.ifBlank { notice }, color = if (error.isBlank()) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.error)
        }
        when (tab) {
            ObligationTab.PROGRESS -> {
                item {
                    Panel {
                        SectionTitle("报告进度")
                        Hint("状态会随本人报告更新。可附上报告依据。")
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for ((state, label) in obligationProgressLabels) {
                                FilterChip(selected = recordState == state, enabled = !busy,
                                    onClick = { recordState = state }, label = { Text(label) })
                            }
                        }
                        OutlinedTextField(reportNote, { reportNote = it }, Modifier.fillMaxWidth(), label = { Text("报告说明（选填）") })
                        Button(enabled = recordState != null && !busy, onClick = {
                            val state = recordState ?: return@Button
                            work {
                                store.report(profile, entryId, state, reportNote.trim())
                                recordState = null
                                reportNote = ""
                                "本人报告已记录。"
                            }
                        }) { Text("记录本人报告") }
                    }
                }
                item {
                    Panel {
                        SectionTitle("执行证据")
                        if (obligation.proofs.isEmpty()) Hint("暂无执行证据。可选择回执、提交文件或照片。")
                        OutlinedButton(enabled = !busy, onClick = { proofPicker.launch(arrayOf("*/*")) }) { Text("添加证据文件") }
                    }
                }
                items(obligation.proofs, key = { it.id }) { proof ->
                    Panel {
                        Text(proof.label)
                        Hint("${proofOrigin(proof.source)} · ${Instant.ofEpochMilli(proof.recordedAt).localTimeText()}")
                        obligationProgressLabels[proof.entryStatus]?.let { Hint(it) }
                        proof.digest?.let { digest -> SelectionContainer { Text("SHA-256  $digest") } }
                        if (proof.source == "USER_FILE") {
                            TextButton(enabled = !busy, onClick = {
                                work {
                                    if (store.inspectFile(profile, entryId, proof)) "本机文件与登记的指纹一致。"
                                    else "当前文件缺失或指纹已变化。"
                                }
                            }) { Text("核对本机文件") }
                        }
                    }
                }
            }
            ObligationTab.STEPS -> {
                item {
                    Panel {
                        SectionTitle("执行步骤")
                        if (steps.isEmpty()) Hint("还没有步骤。添加步骤后可以设置前置关系和所需资源。")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(enabled = !busy, onClick = {
                                steps = steps + ObligationStepInput(UUID.randomUUID().toString())
                            }) { Text("添加步骤") }
                            Button(enabled = !busy, onClick = ::saveWorkspace) { Text("保存工作区") }
                        }
                    }
                }
                items(steps, key = { it.id }) { step ->
                    val index = steps.indexOfFirst { it.id == step.id }
                    ObligationStepEditor(
                        step, steps.filter { it.id != step.id }, obligation.proofs.filter { it.source == "USER_FILE" }, !busy,
                        canMoveUp = index > 0, canMoveDown = index < steps.lastIndex,
                        onMove = { offset ->
                            steps = steps.toMutableList().apply { add(index + offset, removeAt(index)) }
                        },
                        onChange = { changed -> steps = steps.map { if (it.id == changed.id) changed else it } },
                        onRemove = {
                            steps = steps.filter { it.id != step.id }.map { it.copy(dependsOn = it.dependsOn - step.id) }
                        },
                    )
                }
            }
            ObligationTab.SANDBOX -> {
                item {
                    ObligationSandboxEditor(
                        sandbox, !busy, onChange = { sandbox = it }, save = ::saveWorkspace,
                        onPlan = {
                            work {
                                val candidate = sandbox.toWorkspace(steps)
                                plan = withContext(Dispatchers.Default) {
                                    store.plan(obligation.copy(workspace = candidate), activeSchedules, Instant.now())
                                }
                                planInputs = ObligationPreviewInputs(candidate, activeSchedules, entry, latestRevision)
                                ""
                            }
                        },
                    )
                }
                if (sandbox.routeRequired) item {
                    ObligationRouteEditor(
                        route = sandbox.route, enabled = !busy, onRoute = { sandbox = sandbox.copy(route = it) },
                        candidates = routeCandidates, compared = comparisonResults, currentTime = routeClock,
                        compare = { routes ->
                            work {
                                val base = sandbox.toWorkspace(steps).copy(route = null)
                                val now = Instant.now()
                                val fresh = routes.filter { it.freshAt(now) }
                                require(fresh.size >= 2) { "请查询至少两种仍有效的出行方式。" }
                                val results = withContext(Dispatchers.Default) {
                                    fresh.associateWith { route ->
                                        store.plan(obligation.copy(workspace = base.copy(route = route)), activeSchedules, now)
                                    }
                                }
                                comparison = ObligationRouteComparison(
                                    ObligationPreviewInputs(base, activeSchedules, entry, latestRevision), results,
                                )
                                ""
                            }
                        },
                        query = { origin, destination, mode, city, code ->
                            queryRoute(origin, destination, mode, city, code) { route ->
                                val new = ObligationRouteCandidate(route, city, code)
                                routeCandidates = routeCandidates.filter {
                                    it.city == city && it.route.origin == origin && it.route.destination == destination && it.route.mode != mode
                                } + new
                                if (sandbox.route == null || sandbox.route?.mode == mode) sandbox = sandbox.copy(route = route)
                            }
                        },
                    )
                }
                item {
                    Panel {
                        TextButton(onClick = { transfer = !transfer }, enabled = !busy) {
                            Text(if (transfer) "收起步骤间路线" else "添加步骤间路线")
                        }
                        for (route in sandbox.interStepRoutes) {
                            Text("${route.origin} → ${route.destination} · ${route.minutes} 分钟")
                            TextButton(onClick = { sandbox = sandbox.copy(interStepRoutes = sandbox.interStepRoutes - route) },
                                enabled = !busy) { Text("移除这条路线") }
                        }
                    }
                }
                if (transfer) item {
                    ObligationRouteEditor(null, !busy, onRoute = {}, query = { origin, destination, mode, city, code ->
                        queryRoute(origin, destination, mode, city, code) { route ->
                            sandbox = sandbox.copy(interStepRoutes = sandbox.interStepRoutes.filterNot {
                                it.origin == route.origin && it.destination == route.destination && it.mode == route.mode
                            } + route)
                            transfer = false
                        }
                    })
                }
                item {
                    if (latestPlan != null) ObligationPlanPreview(latestPlan, steps, activeSchedules)
                    else Panel {
                        SectionTitle("推演结果")
                        Hint(if (plan == null) "填写本次约束后，计算预计完成时间与冲突。" else "输入或日程有变化，可以重新推演。")
                    }
                    if (latestPlan?.feasible == true && entry.status in obligationActionableStates) {
                        Button(onClick = { applying = true }, enabled = !busy) { Text("应用行动提醒") }
                    }
                }
            }
            ObligationTab.HISTORY -> {
                item {
                    Panel {
                        SectionTitle("修订历史")
                        if (obligation.revisions.isEmpty()) Hint("这条义务暂无修订记录。")
                    }
                }
                items(obligation.revisions.sortedByDescending { it.revision }, key = { "revision-${it.revision}" }) { revision ->
                    ObligationRevisionCard(revision, obligation.events.firstOrNull { it.id == revision.evidenceId })
                }
                item {
                    Panel {
                        SectionTitle("来源原文")
                        if (obligation.events.isEmpty()) Hint("当前没有与这条义务关联的采集来源。")
                    }
                }
                items(obligation.events, key = { "source-${it.id}" }) { event ->
                    ObligationSourceCard(event)
                }
            }
        }
    }
}

@Composable
private fun ObligationStepEditor(
    step: ObligationStepInput, otherSteps: List<ObligationStepInput>, proofs: List<ObligationProof>, enabled: Boolean,
    canMoveUp: Boolean, canMoveDown: Boolean, onMove: (Int) -> Unit,
    onChange: (ObligationStepInput) -> Unit, onRemove: () -> Unit,
) {
    Panel {
        OutlinedTextField(step.title, { onChange(step.copy(title = it)) }, Modifier.fillMaxWidth(),
            enabled = enabled, label = { Text("步骤名称") }, singleLine = true)
        OutlinedTextField(step.minutes, { onChange(step.copy(minutes = it)) }, Modifier.fillMaxWidth(),
            enabled = enabled, label = { Text("预计分钟") }, singleLine = true)
        OutlinedTextField(step.resource, { onChange(step.copy(resource = it)) }, Modifier.fillMaxWidth(),
            enabled = enabled, label = { Text("所需资源（选填）") }, singleLine = true)
        OutlinedTextField(step.location, { onChange(step.copy(location = it)) }, Modifier.fillMaxWidth(),
            enabled = enabled, label = { Text("步骤地点（选填）") }, singleLine = true)
        if (otherSteps.isNotEmpty()) {
            Hint("需先完成的步骤")
            for (candidate in otherSteps) {
                FilterChip(selected = candidate.id in step.dependsOn, enabled = enabled && candidate.title.isNotBlank(),
                    onClick = {
                        val selected = if (candidate.id in step.dependsOn) step.dependsOn - candidate.id else step.dependsOn + candidate.id
                        onChange(step.copy(dependsOn = selected))
                    }, label = { Text(candidate.title.ifBlank { "未命名步骤" }) })
            }
        }
        if (proofs.isNotEmpty()) {
            Hint("关联本项履约的文件")
            for (proof in proofs) FilterChip(selected = proof.id in step.proofIds, enabled = enabled,
                onClick = {
                    val selection = if (proof.id in step.proofIds) step.proofIds - proof.id else step.proofIds + proof.id
                    onChange(step.copy(proofIds = selection))
                }, label = { Text(proof.label) })
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { onMove(-1) }, enabled = enabled && canMoveUp) { Text("向前移动") }
            TextButton(onClick = { onMove(1) }, enabled = enabled && canMoveDown) { Text("向后移动") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = step.completed, enabled = enabled,
                onClick = { onChange(step.copy(completed = !step.completed)) }, label = { Text("本人已完成") })
            TextButton(onClick = onRemove, enabled = enabled) { Text("移除步骤") }
        }
    }
}

@Composable
private fun ObligationSandboxEditor(
    value: ObligationSandboxInput, enabled: Boolean,
    onChange: (ObligationSandboxInput) -> Unit, save: () -> Unit, onPlan: () -> Unit,
) {
    Panel {
        SectionTitle("沙盘输入")
        Hint("日期时间格式为「年-月-日 时:分」。推演结果可用于核对步骤和时间安排。")
        OutlinedTextField(value.earliest, { onChange(value.copy(earliest = it)) }, Modifier.fillMaxWidth(),
            enabled = enabled, label = { Text("最早开始时间（选填）") }, singleLine = true)
        OutlinedTextField(value.arrival, { onChange(value.copy(arrival = it)) }, Modifier.fillMaxWidth(),
            enabled = enabled, label = { Text("需要到达的时间（选填）") }, singleLine = true)
        OutlinedTextField(value.preparation, { onChange(value.copy(preparation = it)) }, Modifier.fillMaxWidth(),
            enabled = enabled, label = { Text("准备分钟（选填）") }, singleLine = true)
        OutlinedTextField(value.buffer, { onChange(value.copy(buffer = it)) }, Modifier.fillMaxWidth(),
            enabled = enabled, label = { Text("缓冲分钟（选填）") }, singleLine = true)
        OutlinedTextField(value.resources, { onChange(value.copy(resources = it)) }, Modifier.fillMaxWidth(),
            enabled = enabled, label = { Text("可用资源（用逗号分隔）") }, singleLine = true)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val priorities = linkedMapOf("low" to "低优先级", "normal" to "常规优先级", "high" to "高优先级")
            for ((priority, label) in priorities) {
                FilterChip(selected = value.priority == priority, enabled = enabled, onClick = { onChange(value.copy(priority = priority)) },
                    label = { Text(label) })
            }
        }
        FilterChip(selected = value.routeRequired, enabled = enabled,
            onClick = { onChange(value.copy(routeRequired = !value.routeRequired, route = if (value.routeRequired) null else value.route)) },
            label = { Text("需要线下出行") })
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onPlan, enabled = enabled) { Text("运行推演") }
            OutlinedButton(onClick = save, enabled = enabled) { Text("保存工作区") }
        }
    }
}

@Composable
private fun ObligationRouteEditor(
    route: ObligationRoute?, enabled: Boolean, onRoute: (ObligationRoute?) -> Unit,
    query: (String, String, String, String, String) -> Unit,
    candidates: List<ObligationRouteCandidate> = emptyList(),
    compared: Map<ObligationRoute, ObligationPlanningResult> = emptyMap(),
    currentTime: Instant = Instant.now(),
    compare: ((List<ObligationRoute>) -> Unit)? = null,
) {
    var origin by remember { mutableStateOf(route?.origin.orEmpty()) }
    var destination by remember { mutableStateOf(route?.destination.orEmpty()) }
    var mode by remember { mutableStateOf(route?.mode ?: "walking") }
    var city by remember { mutableStateOf("") }
    var cityCode by remember { mutableStateOf("") }
    val choices = (candidates.filter { it.matches(origin.trim(), destination.trim(), city.trim(), cityCode.trim()) }
        .map(ObligationRouteCandidate::route) + listOfNotNull(route?.takeIf {
        it.origin == origin.trim() && it.destination == destination.trim()
    })).filter { it.freshAt(currentTime) }.distinctBy(ObligationRoute::mode).sortedBy(ObligationRoute::minutes)
    Panel {
        SectionTitle("出行路线")
        Hint("查询时会将你填写的起点、终点和所选方式发送给高德路线服务。")
        OutlinedTextField(origin, { origin = it; if (route != null) onRoute(null) }, Modifier.fillMaxWidth(),
            enabled = enabled, label = { Text("出发地") }, singleLine = true)
        OutlinedTextField(destination, { destination = it; if (route != null) onRoute(null) }, Modifier.fillMaxWidth(),
            enabled = enabled, label = { Text("目的地") }, singleLine = true)
        OutlinedTextField(city, { city = it; if (route != null) onRoute(null) }, Modifier.fillMaxWidth(),
            enabled = enabled, label = { Text("城市（选填）") }, singleLine = true)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((option, label) in obligationRouteModes) {
                FilterChip(selected = option == mode, enabled = enabled, onClick = { mode = option }, label = { Text(label) })
            }
        }
        if (mode == "transit") OutlinedTextField(cityCode, { cityCode = it; if (route?.mode == "transit") onRoute(null) }, Modifier.fillMaxWidth(),
            enabled = enabled, label = { Text("高德公交城市编码") }, singleLine = true)
        OutlinedButton(enabled = enabled && origin.isNotBlank() && destination.isNotBlank() &&
            (mode != "transit" || cityCode.trim().matches(Regex("[0-9]{3,6}"))),
            onClick = { query(origin.trim(), destination.trim(), mode, city.trim(), cityCode.trim()) }) { Text("查询高德预计用时") }
        if (route != null && !route.freshAt(currentTime)) Hint("所选路线已过期，请重新查询后推演。")
        if (compare != null) {
            if (choices.isEmpty()) Hint("同一起点和终点查询多种出行方式后，可以比较行动方案。")
            for (choice in choices) {
                HorizontalDivider()
                val label = obligationRouteModes[choice.mode] ?: choice.mode
                Text("$label · 预计 ${choice.minutes} 分钟")
                Hint("高德地图 · ${choice.fetchedAt.localTimeText()} 查询")
                compared[choice]?.let { outcome ->
                    if (outcome.feasible) {
                        Hint(outcome.latestDeparture?.let { "当前约束下可行 · 最晚 ${it.localTimeText()} 出发" } ?: "当前约束下可行")
                    } else {
                        Hint(outcome.issues.firstOrNull()?.message ?: "当前约束下无法安排。")
                    }
                }
                TextButton(enabled = enabled && route != choice, onClick = { onRoute(choice) }) {
                    Text(if (route == choice) "已选择$label" else "选择$label")
                }
            }
            if (choices.size >= 2) {
                OutlinedButton(enabled = enabled, onClick = { compare(choices) }) { Text("比较行动方案") }
            }
        }
    }
}

@Composable
private fun ObligationPlanPreview(
    result: ObligationPlanningResult, steps: List<ObligationStepInput>, agenda: List<AssistantEntry>,
) {
    val stepTitles = steps.associate { it.id to it.title }
    val knownConflicts = agenda.filter { it.id in result.conflictingBusyIds }
    Panel {
        SectionTitle("推演结果")
        Text(if (result.feasible) "按当前约束可安排" else "当前约束下无法排出完整计划")
        result.estimatedFinish?.let { Text("预计完成 ${it.localTimeText()}") }
        result.latestStart?.let { Text("最晚开始 ${it.localTimeText()}") }
        result.preparationAt?.let { Text("开始准备 ${it.localTimeText()}") }
        result.latestDeparture?.let { Text("最晚出发 ${it.localTimeText()}") }
        result.estimatedArrival?.let { Text("预计到达 ${it.localTimeText()}") }
        result.slackMinutes?.let { Text(if (it < 0) "预计超时 ${-it} 分钟" else "剩余余量 $it 分钟") }
        val readyTitles = result.readyStepIds.mapNotNull(stepTitles::get)
        if (readyTitles.isNotEmpty()) Text("可开始 ${readyTitles.joinToString("、")}")
        for (issue in result.issues) Hint(issue.message)
        if (knownConflicts.isNotEmpty()) {
            Text("冲突日程")
            for (entry in knownConflicts) Hint(entry.title)
        }
        if (result.placements.isNotEmpty()) {
            HorizontalDivider()
            for (placement in result.placements) {
                Text(stepTitles[placement.stepId].orEmpty())
                Hint("${placement.start.localTimeText()} 至 ${placement.end.localTimeText()}")
            }
        }
        if (result.transfers.isNotEmpty()) {
            HorizontalDivider()
            Text("步骤间转移")
            for (transfer in result.transfers) {
                Text("${transfer.route.origin} 到 ${transfer.route.destination}")
                Hint("${transfer.start.localTimeText()} 至 ${transfer.end.localTimeText()}")
            }
        }
    }
}

private val revisionFieldNames = linkedMapOf(
    "title" to "名称", "deadline_at" to "截止时间", "status" to "状态", "details" to "详情",
    "location" to "地点", "required_materials" to "所需材料", "action" to "行动",
    "submission_method" to "提交方式", "assignee_scope" to "对象", "starts_at" to "开始时间", "ends_at" to "结束时间",
)

@Composable
private fun ObligationRevisionCard(revision: ObligationRevision, source: DailyIntake?) {
    var expanded by remember(revision.obligationId, revision.revision) { mutableStateOf(false) }
    val before = remember(revision.before) { runCatching { JSONObject(revision.before) }.getOrDefault(JSONObject()) }
    val after = remember(revision.after) { runCatching { JSONObject(revision.after) }.getOrDefault(JSONObject()) }
    val changed = revisionFieldNames.filterKeys { before.dailyText(it) != after.dailyText(it) }
    Panel {
        Text("修订 ${revision.revision} · ${proofOrigin(revision.origin)}")
        Hint(Instant.ofEpochMilli(revision.changedAt).localTimeText())
        if (changed.isNotEmpty()) Hint(changed.values.joinToString("、"))
        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起修订" else "核对本次修订") }
        if (expanded) {
            for ((field, label) in changed) {
                Text(label)
                val earlier = before.dailyText(field)
                val later = after.dailyText(field)
                if (earlier != null) Hint("原值 $earlier")
                if (later != null) Text("现值 $later") else Hint("本次留空")
            }
            if (changed.isEmpty()) Hint("已保留本次操作的修订记录。")
            if (source != null) {
                HorizontalDivider()
                ObligationSourceDetails(source)
            } else if (revision.evidenceId != null) Hint("本次修订的原始证据当前不可用。")
        }
    }
}

@Composable
private fun ObligationSourceCard(event: DailyIntake) {
    var expanded by remember(event.id) { mutableStateOf(false) }
    Panel {
        Text(event.sourceApp)
        event.receivedAt?.let { Hint("收到 ${Instant.ofEpochMilli(it).localTimeText()}") }
        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起来源" else "核对来源原文") }
        if (expanded) ObligationSourceDetails(event)
    }
}

@Composable
private fun ObligationSourceDetails(event: DailyIntake) {
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Hint("来源 ${event.sourceApp}")
            if (event.contentAvailable) {
                if (event.title.isNotBlank()) Text(event.title)
                if (event.body.isNotBlank()) Text(event.body)
                if (event.title.isBlank() && event.body.isBlank()) Hint("此来源使用结构化字段。")
            } else Hint("当前没有可查看的原始正文。")
            Hint("来源编号 ${event.sourceReference}")
            if (event.contentDigest.isNotBlank()) Hint("SHA-256  ${event.contentDigest}")
            val evidence = event.fields().optJSONObject("field_evidence")
            for ((key, label) in revisionFieldNames) {
                val field = evidence?.optJSONObject(key) ?: continue
                val quote = field.dailyText("quote") ?: field.dailyText("text") ?: field.dailyText("excerpt")
                if (quote != null) Hint("${label}证据  $quote")
            }
        }
    }
}

private fun proofOrigin(value: String): String = when (value.lowercase()) {
    "user_report", "user_reported", "report" -> "本人报告"
    "file", "user_file", "user_provided_file", "local_file" -> "本人选择的文件"
    "user_review", "confirmed", "user_confirmed_import", "intake_confirmed" -> "本人核对"
    "user_edit", "workspace", "workspace_saved" -> "本人编辑"
    "user_created", "manual" -> "本人创建"
    else -> value
}
