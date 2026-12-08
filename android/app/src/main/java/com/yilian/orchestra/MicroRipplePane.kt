package com.yilian.orchestra

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private val microTimeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

@Composable
internal fun MicroRipplePane(session: Session?, back: () -> Unit) {
    val context = LocalContext.current
    val sync = remember(context) { OrchestraSync.get(context) }
    val key = microRipplePartition(BuildConfig.API_URL, session?.userId)
    val store = remember(context, key) { MicroRippleStore(context, key) }
    val lifeStore = remember(context, key) { sync.lifeTwin(key, session) }
    val scope = rememberCoroutineScope()
    val initial = remember(store) { runCatching(store::load) }
    var model by remember(store) { mutableStateOf(initial.getOrDefault(MicroRippleModel())) }
    var selectedId by rememberSaveable(key) { mutableStateOf(model.goals.firstOrNull()?.id.orEmpty()) }
    var editing by rememberSaveable(key) { mutableStateOf(model.goals.isEmpty()) }
    var replace by rememberSaveable(key) { mutableStateOf(false) }
    var deleteId by rememberSaveable(key) { mutableStateOf<String?>(null) }
    var notice by remember(store) { mutableStateOf(initial.exceptionOrNull()?.message.orEmpty()) }
    var lifeSnapshot by remember(lifeStore) { mutableStateOf(LifeSnapshot()) }
    var shareWithLife by rememberSaveable(key) { mutableStateOf(false) }
    val selected = model.goals.firstOrNull { it.id == selectedId }

    fun apply(change: (MicroRippleModel) -> MicroRippleModel): Boolean {
        notice = ""
        return try {
            check(key == microRipplePartition(BuildConfig.API_URL, sync.sessions.load()?.userId)) { "当前账号已切换，请重新打开微涟。" }
            model = store.update(change)
            true
        } catch (error: Exception) {
            notice = error.message ?: "无法保存微涟本机记录。"
            false
        }
    }

    fun applyGoal(change: (MicroGoal) -> MicroGoal): Boolean = apply { it.update(selectedId, change) }

    LaunchedEffect(lifeStore, selectedId) { lifeSnapshot = lifeStore.snapshot() }
    BackHandler(onBack = back)

    LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Panel {
                SectionTitle("微涟行为辅助")
                Hint(if (session == null) "未登录 · 记录仅保存在此安装内" else "当前账号 · 记录仅保存在此安装内")
                TextButton(onClick = back) { Text("返回") }
            }
        }
        item {
            Panel {
                SectionTitle("我的目标")
                if (model.goals.isEmpty()) Hint("暂无目标。")
                for (goal in model.goals) {
                    val mode = when {
                        goal.settings.paused -> "已暂停"
                        goal.settings.prompts -> "允许按个人规律提示"
                        else -> "仅记录"
                    }
                    TextButton(onClick = {
                        selectedId = goal.id
                        editing = false
                        replace = false
                    }) { Text("${goal.settings.title} · $mode") }
                }
                TextButton(onClick = {
                    editing = true
                    replace = false
                }) { Text("新建目标") }
            }
        }
        if (notice.isNotBlank()) item { Hint(notice) }
        if (editing) item {
            MicroGoalEditor(if (replace) selected?.settings else null, session, onSave = { settings ->
                val saved = if (replace) applyGoal { it.configure(settings) } else apply { it.add(settings) }
                if (saved) {
                    if (!replace) selectedId = model.goals.first().id
                    editing = false
                    notice = "目标已保存到本机。"
                }
            }, cancel = if (selected == null) null else ({ editing = false }))
        }
        if (!editing && selected != null) {
            item {
                Panel {
                    SectionTitle(selected.settings.title)
                    Hint(when {
                        selected.settings.paused -> "已暂停"
                        selected.settings.prompts -> "允许按个人规律提示 · 冷却 ${selected.settings.cooldownHours} 小时"
                        else -> "仅记录，关闭提示"
                    })
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        TextButton(onClick = { replace = true; editing = true }) { Text("编辑设置") }
                        TextButton(onClick = {
                            applyGoal { goal ->
                                goal.configure(goal.settings.copy(paused = !goal.settings.paused))
                            }
                        }) { Text(if (selected.settings.paused) "恢复目标" else "暂停目标") }
                        TextButton(onClick = { deleteId = selected.id }) { Text("删除目标") }
                    }
                    if (!selected.settings.paused && MicroSource.Manual in selected.settings.sources) {
                        if (lifeSnapshot.consents.none { it.source == LifeSource.MANUAL && !it.enabled }) {
                            MicroCheckbox("同时用于本机生活孪生", shareWithLife) { shareWithLife = it }
                        }
                        MicroEventTime(selected.id) { time ->
                            val current = System.currentTimeMillis()
                            var accepted = false
                            if (applyGoal { old ->
                                val updated = old.recordManual(time, current)
                                accepted = old != updated
                                updated
                            }) {
                                notice = if (accepted) "已记录这次行为。" else "这个时间已有一条本人登记。"
                                if (accepted && shareWithLife) scope.launch {
                                    val reference = "microripple:" + selected.id + ":" + time
                                    try {
                                        val saved = lifeStore.record(LifeEvent(
                                            lifeStableId(reference), LifeDomain.HABIT, "behavior_outcome",
                                            Instant.ofEpochMilli(time), Instant.ofEpochMilli(current), ZoneId.systemDefault(),
                                            LifeSource.MANUAL, reference, LifeEvidence.OUTCOME,
                                            label = selected.settings.title, category = selected.id,
                                        ))
                                        lifeSnapshot = lifeStore.snapshot()
                                        if (!saved) notice = "已登记到微涟。生活孪生记录需具备手动来源授权。"
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        notice = "已登记到微涟，生活孪生这次未保存。"
                                    }
                                }
                            }
                        }
                    }
                    if (!selected.settings.paused && MicroSource.SocialFeedback in selected.settings.sources) {
                        Hint("在言涟取得建议后，可主动选择此目标记录反馈。")
                    }
                }
            }
            item {
                val now = Instant.now()
                val ownEvents = lifeSnapshot.events.filter { it.category == selected.id && it.domain in setOf(LifeDomain.HABIT, LifeDomain.SOCIAL) }
                val baseline = remember(ownEvents) {
                    TemporalFeatureEngine.analyze(ownEvents, now).maxByOrNull { it.sampleCount }
                }
                val active = selected.settings.prompts && !selected.settings.paused &&
                    lifeSnapshot.preferences.none { it.key == LifePreferenceKeys.PAUSE_SUGGESTIONS && it.enabled }
                val changed = active && baseline != null && baseline.maturity.ordinal >= LifeMaturity.EARLY_BASELINE.ordinal &&
                    baseline.intervalsMinutes?.changePoint == true
                val evidence = baseline?.evidenceIds.orEmpty().sorted()
                val source = if (baseline?.domain == LifeDomain.SOCIAL) MicroSource.SocialFeedback else MicroSource.Manual
                val noticeId = remember(selected.id, evidence) { lifeStableId("micro:${selected.id}:${evidence.joinToString()}") }
                var admitted by remember(noticeId, changed) { mutableStateOf(false) }
                LaunchedEffect(selected.id, changed, evidence) {
                    if (!changed) return@LaunchedEffect
                    val next = selected.offerBaseline(now.toEpochMilli(), source, evidence)
                    if (next.visiblePrompt(now.toEpochMilli())?.eventIds == evidence &&
                        lifeStore.presentBehaviorNotice(noticeId, evidence, now, ZoneId.systemDefault())) {
                        admitted = applyGoal { it.offerBaseline(now.toEpochMilli(), source, evidence) }
                    }
                }
                if (baseline != null) LifeBaselineCard(baseline)
                Panel {
                    SectionTitle("个人规律与建议")
                    val prompt = selected.visiblePrompt(now.toEpochMilli())?.takeIf { admitted && it.eventIds == evidence }
                    if (baseline != null && prompt != null) {
                        Text("这项目标的两次行动间隔最近有变化。")
                        Hint("以本人确认的 " + baseline.sampleCount + " 条记录为依据，可检查当前目标或调整下次记录时间。")
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = { applyGoal { it.respond(prompt.id, MicroPromptStatus.Ignored) } }) { Text("暂不处理") }
                            TextButton(onClick = { applyGoal { it.respond(prompt.id, MicroPromptStatus.Helpful) } }) { Text("有帮助") }
                            TextButton(onClick = { applyGoal { it.respond(prompt.id, MicroPromptStatus.NotHelpful) } }) { Text("帮助不大") }
                        }
                    } else {
                        Hint(if (ownEvents.isEmpty()) "还没有用于该目标的生活孪生证据。" else "暂无需要处理的行为建议。")
                    }
                }
            }
            item { MicroEvidence(selected) }
        }
    }

    deleteId?.let { id ->
        AlertDialog(onDismissRequest = { deleteId = null }, title = { Text("删除本机目标") },
            text = { Text("目标及其本机事件、提示与反馈将一起删除。") },
            confirmButton = {
                TextButton(onClick = {
                    if (apply { it.delete(id) }) {
                        selectedId = model.goals.firstOrNull()?.id.orEmpty()
                        replace = false
                        editing = model.goals.isEmpty()
                    }
                    deleteId = null
                }) { Text("删除") }
            }, dismissButton = { TextButton(onClick = { deleteId = null }) { Text("取消") } })
    }
}

@Composable
private fun MicroGoalEditor(initial: MicroGoalSettings?, session: Session?, onSave: (MicroGoalSettings) -> Unit, cancel: (() -> Unit)?) {
    val context = LocalContext.current
    var title by rememberSaveable(initial?.title) { mutableStateOf(initial?.title.orEmpty()) }
    var manual by rememberSaveable(initial) { mutableStateOf(initial?.sources?.contains(MicroSource.Manual) == true) }
    var social by rememberSaveable(initial) { mutableStateOf(initial?.sources?.contains(MicroSource.SocialFeedback) == true) }
    var prompts by rememberSaveable(initial) { mutableStateOf(initial?.prompts ?: false) }
    var cooldown by rememberSaveable(initial) { mutableStateOf((initial?.cooldownHours ?: 48).toString()) }
    var linkedId by rememberSaveable(initial) { mutableStateOf(initial?.linkedGoalId) }
    var links by remember(initial) { mutableStateOf<List<PersonalRecord>?>(null) }
    var linkError by remember(initial) { mutableStateOf("") }
    val hours = cooldown.toIntOrNull()
    Panel {
        SectionTitle(if (initial == null) "新建目标" else "目标设置")
        if (session?.isAccount == true) {
            TextButton(onClick = {
                val profile = OrchestraSync.get(context).profile(session)
                runCatching { PersonalModelStore(context, profile).load() }.onSuccess { model ->
                    links = model.records.filter { it.active && it.kind == PersonalRecordKind.Goal }
                    linkError = if (links.isNullOrEmpty()) "个人模型中暂无可引用的目标。" else ""
                }.onFailure { linkError = "暂时无法读取本机个人模型。" }
            }) { Text("引用个人模型目标（选填）") }
            if (linkError.isNotBlank()) Hint(linkError)
            links?.forEach { record ->
                TextButton(onClick = {
                    linkedId = record.id
                    if (title.isBlank()) title = record.content.take(160)
                    links = null
                }) { Text(record.content) }
            }
            if (linkedId != null) TextButton(onClick = { linkedId = null }) { Text("取消个人模型引用") }
        }
        OutlinedTextField(title, { title = it.take(160) }, Modifier.fillMaxWidth(), label = { Text("我想做的事") })
        SectionTitle("记录哪些事件")
        MicroCheckbox("本人登记", manual) { manual = it }
        MicroCheckbox("言涟自愿反馈", social) { social = it }
        if (social) Hint("只记录你主动提交的反馈和时间。原文与改写留在言涟。")
        MicroCheckbox("有本人规律与变化证据时显示建议", prompts) { prompts = it }
        if (prompts) {
            OutlinedTextField(cooldown, { cooldown = it.filter(Char::isDigit).take(3) }, Modifier.fillMaxWidth(),
                label = { Text("提示冷却（1–720 小时）") }, singleLine = true)
            Hint("只有来自当前目标的本人证据形成个人基线后，才评估行动间隔的变化。")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = title.isNotBlank() && (manual || social) && (!prompts || hours != null && hours in 1..720),
                onClick = {
                    val sources = buildSet {
                        if (manual) add(MicroSource.Manual)
                        if (social) add(MicroSource.SocialFeedback)
                    }
                    onSave(MicroGoalSettings(title, sources, prompts, if (hours != null && hours in 1..720) hours else 48,
                        initial?.paused ?: false, linkedId))
                }) { Text("保存目标") }
            if (cancel != null) TextButton(onClick = cancel) { Text("取消") }
        }
    }
}

@Composable
private fun MicroCheckbox(label: String, active: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = active, onCheckedChange = change)
        TextButton(onClick = { change(!active) }) { Text(label) }
    }
}

@Composable
private fun MicroEventTime(id: String, submit: (Long) -> Unit) {
    val context = LocalContext.current
    var moment by rememberSaveable(id) { mutableStateOf(LocalDateTime.now().withSecond(0).withNano(0).toString()) }
    val selected = LocalDateTime.parse(moment)
    Hint("发生时间 ${selected.format(microTimeFormat)}")
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(onClick = {
            DatePickerDialog(context, { _, year, month, date ->
                moment = LocalDateTime.of(LocalDate.of(year, month + 1, date), selected.toLocalTime()).toString()
            }, selected.year, selected.monthValue - 1, selected.dayOfMonth).apply {
                datePicker.maxDate = System.currentTimeMillis()
            }.show()
        }) { Text("选择日期") }
        TextButton(onClick = {
            TimePickerDialog(context, { _, hour, minute ->
                moment = LocalDateTime.of(selected.toLocalDate(), LocalTime.of(hour, minute)).toString()
            }, selected.hour, selected.minute, DateFormat.is24HourFormat(context)).show()
        }) { Text("选择时间") }
    }
    Button(onClick = { submit(selected.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()) }) { Text("登记这次行为") }
}

@Composable
private fun MicroEvidence(goal: MicroGoal) {
    val result = goal.summary()
    Panel {
        SectionTitle("记录小结")
        Text("本人登记 ${result.manual} 条 · 言涟自愿反馈 ${result.social} 条")
        Text("提示已显示 ${result.shown} 次 · 忽略 ${result.ignored} 次")
        Text("提示自愿反馈：有帮助 ${result.helpful} 次，没帮助 ${result.notHelpful} 次")
        if (goal.events.isEmpty()) Hint("还没有事件记录。")
        for (event in goal.events.sortedByDescending(MicroEvent::at).take(8)) {
            val time = Instant.ofEpochMilli(event.at).atZone(ZoneId.systemDefault()).format(microTimeFormat)
            Hint("$time · ${event.source.label}" + if (event.feedback == null) "" else " · ${event.feedback.label}")
        }
    }
}

@Composable
internal fun MicroRippleSocialFeedback(responseId: String, partition: String) {
    val context = LocalContext.current
    val sync = remember(context) { OrchestraSync.get(context) }
    val store = remember(context, partition) { MicroRippleStore(context, partition) }
    val scope = rememberCoroutineScope()
    var options by remember(responseId) { mutableStateOf<List<MicroGoal>?>(null) }
    var selection by rememberSaveable(responseId) { mutableStateOf("") }
    var saved by remember(responseId) { mutableStateOf(false) }
    var message by remember(responseId) { mutableStateOf("") }

    fun inSameScope(): Boolean = partition == microRipplePartition(BuildConfig.API_URL, sync.sessions.load()?.userId)

    fun submit(feedback: MicroFeedback) {
        if (!inSameScope()) {
            message = "账号已切换，请在当前账号下重新完成本次表达辅助。"
            return
        }
        try {
            store.update { it.recordSocial(selection, responseId, feedback, System.currentTimeMillis()) }
            saved = true
            message = "本次反馈已记到微涟。"
            val actor = sync.sessions.load()
            val goalId = selection
            scope.launch {
                try {
                    val life = sync.lifeTwin(partition, actor)
                    val now = Instant.now()
                    val reference = "social-feedback:$responseId"
                    if (life.consent(LifeSource.SOCIAL_FEEDBACK)?.enabled == true) life.record(LifeEvent(
                        lifeStableId(reference), LifeDomain.SOCIAL, "behavior_outcome", now, now, ZoneId.systemDefault(),
                        LifeSource.SOCIAL_FEEDBACK, reference, LifeEvidence.OUTCOME, label = feedback.label, category = goalId,
                    ))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    message = "本次反馈已记到微涟。生活孪生这次未保存。"
                }
            }
        } catch (failure: Exception) {
            message = failure.message ?: "未能保存本机反馈。"
        }
    }

    Panel {
        if (options == null && !saved) TextButton(onClick = {
            if (!inSameScope()) message = "账号已切换，请在当前账号下重新完成本次表达辅助。"
            else runCatching { store.load().goals.filter { !it.settings.paused && MicroSource.SocialFeedback in it.settings.sources } }
                .onSuccess { options = it }
                .onFailure { message = "未能读取本机微涟目标。" }
        }) { Text("记录本次效果到微涟") }

        if (!saved) options?.let { goals ->
            if (goals.isEmpty()) Hint("没有启用言涟反馈的目标，可从账号页打开微涟设置。")
            else {
                SectionTitle("选择微涟目标")
                for (goal in goals) Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = selection == goal.id, onClick = { selection = goal.id })
                    TextButton(onClick = { selection = goal.id }) { Text(goal.settings.title) }
                }
                Hint("仅记录你选择的反馈和时间。")
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(enabled = selection.isNotEmpty(), onClick = { submit(MicroFeedback.Helpful) }) { Text("这次有帮助") }
                    TextButton(enabled = selection.isNotEmpty(), onClick = { submit(MicroFeedback.NotHelpful) }) { Text("这次没有帮助") }
                }
            }
        }
        if (message.isNotBlank()) Hint(message)
    }
}
