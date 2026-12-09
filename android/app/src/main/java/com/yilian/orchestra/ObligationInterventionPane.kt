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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.withTransaction
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private val supportedCategories = listOf("待办", "安排", "课程", "班次")
private val scheduledStatuses = setOf("active", "permission", "system_accepted")

@Composable
internal fun ObligationInterventionPane(session: Session?) {
    val context = LocalContext.current
    val sync = remember(context) { OrchestraSync.get(context) }
    val profile = assistantProfile(session)
    val habitProfile = lifeTwinProfile(session)
    val store = remember(habitProfile) { sync.lifeTwin(habitProfile, session) }
    val daily = remember(context) { DailyStore(context) }
    val scope = rememberCoroutineScope()
    val entries by remember(profile) { sync.assistantDao.entries(profile) }.collectAsStateWithLifecycle(emptyList())
    val intake by remember(profile) { daily.dao.items(profile) }.collectAsStateWithLifecycle(emptyList())
    val analysis by remember(habitProfile) { store.observeAnalysis() }.collectAsStateWithLifecycle(null)
    var category by rememberSaveable(profile) { mutableStateOf(supportedCategories.first()) }
    var selected by rememberSaveable(profile) { mutableStateOf<String?>(null) }
    var selecting by rememberSaveable(profile) { mutableStateOf(false) }
    var details by rememberSaveable(profile, category) { mutableStateOf(false) }
    var observed by rememberSaveable(profile, selected) { mutableStateOf("") }
    var snapshot by remember(habitProfile) { mutableStateOf<LifeSnapshot?>(null) }
    var aggregate by remember(habitProfile, category) { mutableStateOf<RoutineBaseline?>(null) }
    var now by remember { mutableStateOf(Instant.now()) }
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember(habitProfile) { mutableStateOf(false) }
    var message by remember(habitProfile) { mutableStateOf("") }

    LaunchedEffect(habitProfile, category, analysis?.generation, refresh) {
        val checkedAt = Instant.now()
        try {
            val current = store.snapshot(checkedAt)
            val routine = preparationBaseline(store, category, checkedAt)
            snapshot = current
            aggregate = routine
            now = checkedAt
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            message = "本机档案暂时无法读取。"
        }
    }

    fun change(action: suspend () -> String) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                check(daily.currentProfile() == profile) { "档案已切换，请重新打开干预中心。" }
                message = action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (invalid: IllegalArgumentException) {
                message = invalid.message ?: "请核对输入。"
            } catch (conflict: IllegalStateException) {
                message = conflict.message ?: "本次设置未保存。"
            } catch (_: Exception) {
                message = "本次设置未保存，请稍后再试。"
            } finally {
                busy = false
                refresh++
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        message = if (granted) "通知权限已开启，可以核对并确认提醒。" else "系统通知权限未开启。"
    }
    fun openNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }
    }

    val evidence = snapshot
    val settings = evidence?.interventions ?: LifeInterventionSettings()
    val latestIntake = intake.groupBy(DailyIntake::entryId).mapValues { (_, rows) -> rows.maxBy(DailyIntake::updatedAt) }
    val candidates = entries.filter { entry ->
        entry.type in setOf("task", "agenda") && entry.status in setOf("active", "done", "reported_done") &&
            obligationCategory(entry, latestIntake[entry.id]) == category
    }
    val target = candidates.firstOrNull { it.id == selected }
    val zone = ZoneId.systemDefault()
    val baseline = remember(evidence, aggregate, category, now, target) {
        evidence?.let { obligationPreparationByContext(it, category, aggregate, target?.obligationTime(), now, zone) }
    }
    val review = evidence?.let { obligationRoutineReview(it, baseline) }
    val learningPaused = evidence?.let(::obligationLearningPaused) == true
    val feedback = evidence?.let { obligationFeedbackHistory(it, category, now) }.orEmpty()
    val defaultPreparation = evidence?.let { obligationDefault(it, category, OBLIGATION_PREPARATION_DEFAULT) }
    val defaultLead = evidence?.let { obligationDefault(it, category, OBLIGATION_REMINDER_LEAD) }
    val preparationSamples = evidence?.let { obligationPreparationEvents(it, category) }.orEmpty()
    var preparationInput by rememberSaveable(profile, category, defaultPreparation) { mutableStateOf(defaultPreparation?.toString().orEmpty()) }
    var leadInput by rememberSaveable(profile, category, defaultLead) { mutableStateOf(defaultLead?.toString().orEmpty()) }

    fun plan(current: LifeSnapshot, routine: RoutineBaseline?, entry: AssistantEntry?, latest: List<AssistantEntry>,
        at: Instant): Pair<ObligationTiming, ObligationIntervention> {
        val evaluationSettings = current.interventions.copy(paused = current.interventions.paused ||
            current.preferences.any { it.enabled && it.key == LifePreferenceKeys.PAUSE_SUGGESTIONS })
        val timing = obligationTiming(routine, obligationDefault(current, category, OBLIGATION_PREPARATION_DEFAULT),
            obligationDefault(current, category, OBLIGATION_REMINDER_LEAD),
            obligationFeedbackHistory(current, category, at).map { it.second },
            obligationRoutineReview(current, routine) == ObligationRoutineReview.REJECTED)
        val deadline = entry?.takeIf { it.status == "active" }?.obligationTime()
        val proposalDay = deadline?.let { time -> timing.leadMinutes?.let { time.minus(it, ChronoUnit.MINUTES) } }
            ?.atZone(zone)?.toLocalDate()
        val existing = entry?.let { task ->
            latest.firstOrNull { it.id == DailyStore.reminderId(task.id) && it.status in scheduledStatuses }
        }
        val plannedCount = if (proposalDay == null) 0 else latest.count { row ->
            row.type == "reminder" && row.status in scheduledStatuses && row.id != existing?.id &&
                row.obligationTime()?.atZone(zone)?.toLocalDate() == proposalDay
        }
        return timing to assessObligationIntervention(deadline, timing, evaluationSettings, at, zone,
            current.notices, existing?.obligationTime(), plannedCount)
    }
    val (timing, policy) = evidence?.let { plan(it, baseline, target, entries, now) }
        ?: (ObligationTiming(null, null, false, 0, null) to ObligationIntervention(LifeInterventionDecision.NO_ACTION, "正在读取本机档案。"))
    val reminder = target?.let { entry -> entries.firstOrNull { it.id == DailyStore.reminderId(entry.id) } }

    LazyColumn(Modifier.fillMaxSize().imePadding(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Panel {
                SectionTitle("个体化干预中心")
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (option in supportedCategories) FilterChip(selected = option == category, onClick = {
                        category = option
                        selected = null
                    }, label = { Text(option) }, enabled = !busy)
                }
                if (message.isNotBlank()) Hint(message)
                TextButton(enabled = !busy, onClick = { refresh++ }) { Text("刷新") }
            }
        }
        item {
            Panel {
                SectionTitle("准备时长")
                val routine = baseline
                if (routine == null) {
                    Hint(if (evidence == null) "正在读取准备时间记录。" else "这类事务暂无有效准备时间样本。")
                } else {
                    Text(routine.maturity.label + (review?.let { " · ${it.label}" } ?: ""))
                    Hint(when (routine.group) {
                        "weekday" -> "按工作日准备样本"
                        "weekend" -> "按周末准备样本"
                        else -> "按本类事务准备样本"
                    })
                    Hint("本人登记 ${routine.sampleCount} 条 · 有效样本 ${routine.effectiveSamples} · ${routine.observedDays} 个独立观察日")
                    Hint(if (routine.coverageKnown) "观察覆盖 ${(routine.completeness * 100).roundToInt()}%" else
                        "样本覆盖 ${routine.observedDays}/${routine.windowDays} 个可观察日，整体采集覆盖未知。")
                    routine.value?.let { stats ->
                        Hint("中位数 ${stats.median.roundToInt()} 分钟 · 中位绝对偏差 ${stats.mad.roundToInt()} 分钟 · 近期加权 ${stats.ewma.roundToInt()} 分钟")
                        if (stats.changePoint) Hint("近期准备时长与以往有变化。")
                    }
                    Hint(routine.uncertainty)
                    TextButton(onClick = { details = !details }) { Text(if (details) "收起样本" else "查看依据") }
                    if (details) for (sample in preparationSamples.filter { it.eventId in routine.evidenceIds }) {
                        Text("${lifeDate(sample.occurredAt)} · ${sample.value?.roundToInt()} 分钟 · 本人登记")
                    }
                    if (routine.maturity >= LifeMaturity.EARLY_BASELINE) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (response in ObligationRoutineReview.entries) TextButton(enabled = !busy, onClick = {
                            change {
                                check(recordObligationRoutineReview(store, routine, response)) { "未能保存规律反馈。" }
                                response.label + "该规律。"
                            }
                        }) { Text(if (response == ObligationRoutineReview.CONFIRMED) "确认规律" else "拒绝规律") }
                    }
                }
                timing.preparationMinutes?.let {
                    Text("当前准备时间估计 $it 分钟")
                    if (defaultPreparation != null) Hint("采用你填写的准备时长。")
                }
                TextButton(enabled = !busy && evidence != null, onClick = {
                    change {
                        check(store.savePreference(LifePreference("ui:$OBLIGATION_LEARNING_PAUSED", LifeDomain.HABIT,
                            LifePreferenceKind.PROHIBITION, OBLIGATION_LEARNING_PAUSED, "暂停个体学习", enabled = !learningPaused)))
                        if (learningPaused) "已恢复个体学习。" else "已暂停收集新的准备时间和提醒反馈。"
                    }
                }) { Text(if (learningPaused) "恢复个体学习" else "暂停个体学习") }
            }
        }
        item {
            Panel {
                SectionTitle("提醒策略")
                OutlinedButton(enabled = !busy && candidates.isNotEmpty(), onClick = { selecting = true }) {
                    Text(target?.title ?: "选择已有事务")
                }
                if (candidates.isEmpty()) Hint("这类事务暂无已保存的本机记录。")
                Text(when (policy.decision) {
                    LifeInterventionDecision.NO_ACTION -> "不打扰"
                    LifeInterventionDecision.DEFER -> "暂缓提醒"
                    LifeInterventionDecision.SUGGEST -> "建议"
                    LifeInterventionDecision.REQUEST_CONFIRMATION -> "等待你确认"
                    LifeInterventionDecision.EXECUTE_AUTHORIZED -> "已授权提醒"
                })
                Hint(policy.reason)
                policy.remindAt?.let { Text("提醒时间 ${lifeDate(it)}") }
                reminder?.let { Hint("本机提醒 · ${assistantEntryStatus(it)}") }
                if (policy.decision == LifeInterventionDecision.REQUEST_CONFIRMATION && target != null && policy.remindAt != null) {
                    Button(enabled = !busy, onClick = {
                        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                            openNotificationPermission()
                        } else change {
                            val checkedAt = Instant.now()
                            val latest = sync.assistantDao.entries(profile).first()
                            check(latest.firstOrNull { it.id == target.id } == target) { "事务已修改，请重新核对提醒。" }
                            val current = store.snapshot(checkedAt)
                            val routine = obligationPreparationByContext(current, category, preparationBaseline(store, category, checkedAt),
                                target.obligationTime(), checkedAt, zone)
                            val (freshTiming, freshPlan) = plan(current, routine, target, latest, checkedAt)
                            check(freshPlan.decision == LifeInterventionDecision.REQUEST_CONFIRMATION && freshPlan.remindAt == policy.remindAt) {
                                "提醒条件已变化，请重新核对。"
                            }
                            daily.changeReminder(profile, target.id, checkNotNull(freshTiming.leadMinutes))
                            val saved = sync.assistantDao.find(DailyStore.reminderId(target.id))
                            check(saved?.obligationTime() == freshPlan.remindAt) { "本机尚未读到这条提醒。" }
                            "已保存本机提醒，时间 ${lifeDate(checkNotNull(saved?.obligationTime()))}。"
                        }
                    }) { Text("确认设置提醒") }
                }
                if (!learningPaused && target != null && (timing.leadMinutes != null || reminder != null)) {
                    Hint("这次建议的时间合适吗？")
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (response in ObligationFeedback.entries) TextButton(enabled = !busy, onClick = {
                            change {
                                check(recordObligationFeedback(store, target.id, category, response)) { "未能保存提醒反馈。" }
                                "已记录「${response.label}」反馈。"
                            }
                        }) { Text(response.label) }
                    }
                }
                if (!learningPaused && target != null && (target.status in setOf("done", "reported_done") ||
                        target.obligationTime()?.let { it <= now } == true)) {
                    OutlinedTextField(observed, { observed = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("实际准备时长（分钟）") })
                    OutlinedButton(enabled = !busy && observed.trim().toLongOrNull()?.let { it in 1L..360L } == true, onClick = {
                        change {
                            check(recordPreparation(store, target.id, category, observed.trim().toLong())) {
                                "该事务已登记准备时长，或手动记录未获授权。"
                            }
                            observed = ""
                            "已登记本人报告的准备时长。"
                        }
                    }) { Text("登记实际时长") }
                }
            }
        }
        item {
            Panel {
                SectionTitle("本类事务默认值")
                if (timing.adjustment != 0L) Hint("近期反馈将提前量调整了 ${if (timing.adjustment > 0) "+" else ""}${timing.adjustment} 分钟。")
                if (feedback.isNotEmpty()) {
                    Hint("最近反馈")
                    for ((event, reaction) in feedback.takeLast(3).asReversed()) {
                        Text("${lifeDate(event.occurredAt)} · ${reaction.label}")
                    }
                }
                OutlinedTextField(preparationInput, { preparationInput = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("默认准备分钟（留空使用基线）") })
                OutlinedTextField(leadInput, { leadInput = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("默认提前分钟（留空使用准备时长）") })
                val valid = preparationInput.isBlank() || preparationInput.trim().toLongOrNull()?.let { it in 1L..360L } == true
                val leadValid = leadInput.isBlank() || leadInput.trim().toLongOrNull()?.let { it in 0L..360L } == true
                OutlinedButton(enabled = !busy && evidence != null && valid && leadValid, onClick = {
                    val preparation = preparationInput
                    val lead = leadInput
                    change {
                        sync.privateDatabase.withTransaction {
                            storeObligationDefault(store, category, OBLIGATION_PREPARATION_DEFAULT, "默认准备时长", preparation)
                            storeObligationDefault(store, category, OBLIGATION_REMINDER_LEAD, "默认提醒提前量", lead)
                        }
                        "已保存本类事务的默认值。"
                    }
                }) { Text("保存默认值") }
            }
        }
        item {
            Panel {
                SectionTitle("低打扰设置")
                TextButton(enabled = !busy && evidence != null, onClick = {
                    change {
                        store.saveInterventions(settings.copy(paused = !settings.paused))
                        if (settings.paused) "已恢复主动建议。" else "已暂停主动建议。"
                    }
                }) { Text(if (settings.paused) "恢复主动建议" else "暂停主动建议") }
                LifeInterventionControls(settings, busy || evidence == null, ::openNotificationPermission) { value ->
                    change { store.saveInterventions(value); "已保存提示偏好。" }
                }
            }
        }
    }

    if (selecting) AlertDialog(onDismissRequest = { selecting = false }, title = { Text("选择已有事务") },
        text = {
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(candidates, key = AssistantEntry::id) { entry ->
                    TextButton(onClick = { selected = entry.id; selecting = false }) {
                        Column {
                            Text(entry.title)
                            entry.obligationTime()?.let { Hint(lifeDate(it)) }
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { selecting = false }) { Text("关闭") } })
}

private fun AssistantEntry.obligationTime(): Instant? =
    startAt?.let { raw -> runCatching { OffsetDateTime.parse(raw).toInstant() }.getOrNull() }

private fun obligationCategory(entry: AssistantEntry, intake: DailyIntake?): String =
    when (intake?.fields()?.optString("schedule_kind")) {
        "COURSE" -> "课程"
        "SHIFT" -> "班次"
        else -> if (entry.type == "task") "待办" else "安排"
    }

private suspend fun storeObligationDefault(store: LifeTwinStore, category: String, key: String, label: String, raw: String) {
    val id = "ui:$key:$category"
    if (raw.isBlank()) {
        store.deletePreference(id)
    } else {
        check(store.savePreference(LifePreference(id, LifeDomain.HABIT, LifePreferenceKind.DECLARED, key, label,
            value = raw.trim().toDouble(), unit = "minutes", context = category)))
    }
}
