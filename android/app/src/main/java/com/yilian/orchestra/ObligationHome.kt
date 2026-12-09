package com.yilian.orchestra

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine

private data class ObligationHomeSnapshot(
    val entries: List<AssistantEntry>,
    val pending: List<DailyIntake>,
    val workspaces: List<ObligationWorkspaceRow>,
)

private data class ObligationListItem(
    val entry: AssistantEntry,
    val start: OffsetDateTime?,
    val end: OffsetDateTime?,
) {
    val id: String get() = entry.id
    val open: Boolean get() = entry.status in obligationOpenStates
    val isAgenda: Boolean get() = entry.type == "agenda"
}

private data class ObligationNextStep(val item: ObligationListItem, val step: ObligationStep)

private val dateTitle = DateTimeFormatter.ofPattern("M月d日 EEEE", Locale.SIMPLIFIED_CHINESE)

@Composable
internal fun ObligationHome(
    session: Session?, page: String, openPlan: () -> Unit, openFulfillment: () -> Unit,
    openIntervention: () -> Unit, openIntake: () -> Unit, openObligation: (String) -> Unit,
) {
    val context = LocalContext.current
    val profile = assistantProfile(session)
    val sync = remember(context) { OrchestraSync.get(context) }
    val daily = remember(context) { DailyStore(context) }
    key(profile) {
        val snapshot by remember(profile) {
            combine(
                sync.assistantDao.entries(profile), daily.dao.items(profile),
                sync.privateDatabase.obligationDao().observeWorkspaces(profile),
            ) { entries, events, workspaces ->
                ObligationHomeSnapshot(
                    entries = entries.filter { it.type in setOf("task", "agenda") },
                    pending = events.filter { it.processingStatus in DailyStore.reviewable }
                        .sortedByDescending(DailyIntake::capturedAt),
                    workspaces = workspaces,
                )
            }
        }.collectAsStateWithLifecycle(initialValue = null)
        var now by remember { mutableStateOf(Instant.now()) }
        LaunchedEffect(Unit) {
            while (true) {
                now = Instant.now()
                delay(30_000)
            }
        }
        val current = snapshot
        val zone = ZoneId.systemDefault()
        val today = now.atZone(zone).toLocalDate()
        val localEntries = remember(current) {
            current?.entries.orEmpty().map { entry ->
                ObligationListItem(entry, entry.startAt.asObligationTime(), entry.endAt.asObligationTime())
            }.sortedWith(compareBy<ObligationListItem> { it.start?.toInstant() ?: Instant.MAX }.thenBy { it.entry.title }.thenBy { it.id })
        }
        LazyColumn(
            Modifier.fillMaxSize(), contentPadding = contentPadding,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (page == "今日") item {
                Panel {
                    SectionTitle(today.format(dateTitle))
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = openPlan) { Text("计划") }
                        OutlinedButton(onClick = openFulfillment) { Text("履约") }
                        OutlinedButton(onClick = openIntervention) { Text("干预中心") }
                    }
                }
            }
            if (current == null) {
                item { Panel { Hint("正在读取本机履约记录…") } }
            } else when (page) {
                "今日" -> todaySections(today, zone, now, localEntries, current, openIntake, openObligation)
                "计划" -> planSections(localEntries, today, zone, now, openObligation)
                "履约" -> fulfillmentSections(localEntries, zone, openObligation)
                else -> Unit
            }
        }
    }
}

private fun String?.asObligationTime(): OffsetDateTime? = this?.let { runCatching { OffsetDateTime.parse(it) }.getOrNull() }

private fun LazyListScope.todaySections(
    today: LocalDate, zone: ZoneId, now: Instant, entries: List<ObligationListItem>, snapshot: ObligationHomeSnapshot,
    openIntake: () -> Unit, openObligation: (String) -> Unit,
) {
    val startOfDay = today.atStartOfDay(zone).toInstant()
    val nextDay = today.plusDays(1).atStartOfDay(zone).toInstant()
    val open = entries.filter(ObligationListItem::open)
    val due = open.filter { item -> !item.isAgenda && item.start?.toInstant()?.let { it < nextDay } == true }
    val upcomingDeadlines = open.filter { item -> !item.isAgenda && item.start?.toInstant()?.let { it >= nextDay } == true }
        .take(3)
    val schedule = open.filter { item ->
        item.isAgenda && item.start?.toInstant()?.let { start ->
            start < nextDay && (item.end?.toInstant()?.let { it > startOfDay } ?: (start >= startOfDay))
        } == true
    }
    val unscheduled = open.filter { !it.isAgenda && it.start == null }
    val nextSteps = nextObligationSteps(open, snapshot.workspaces)
    val pending = snapshot.pending
    obligationRows("今日和已逾期的义务", due, zone, openObligation, "暂无到期或逾期义务。", now)
    obligationRows("接下来到期", upcomingDeadlines, zone, openObligation, "暂无更晚的截止时间。")
    obligationRows("今日日程", schedule, zone, openObligation, "今天没有已登记的日程。")
    item {
        Panel {
            SectionTitle("下一步")
            if (nextSteps.isEmpty()) Hint("当前没有前置依赖已满足的未完成步骤。")
            else {
                Hint("前置依赖已满足。可在履约详情中核对执行条件。")
                for ((entry, step) in nextSteps) {
                    Text(step.title)
                    Hint(entry.entry.title)
                    TextButton(onClick = { openObligation(entry.id) }) { Text("打开履约") }
                }
            }
        }
    }
    item {
        Panel {
            SectionTitle(if (pending.isEmpty()) "待核对来源" else "待核对来源 · ${pending.size} 条")
            if (pending.isEmpty()) Hint("没有等待确认的新来源。")
            for (event in pending.take(3)) {
                val label = event.fields().dailyText("title") ?: event.title.ifBlank { event.sourceApp }
                Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            TextButton(onClick = openIntake) { Text("打开事务收件箱") }
        }
    }
    if (unscheduled.isNotEmpty()) obligationRows("未安排时间的义务", unscheduled, zone, openObligation)
}

private fun nextObligationSteps(
    entries: List<ObligationListItem>, workspaces: List<ObligationWorkspaceRow>,
): List<ObligationNextStep> {
    val byId = workspaces.associateBy(ObligationWorkspaceRow::obligationId)
    return entries.asSequence().flatMap { entry ->
        val steps = byId[entry.id]?.decode()?.steps.orEmpty()
        val completed = steps.filter(ObligationStep::completed).mapTo(hashSetOf(), ObligationStep::id)
        steps.asSequence()
            .filter { !it.completed && completed.containsAll(it.dependsOn) }
            .map { ObligationNextStep(entry, it) }
    }.take(2).toList()
}

private fun LazyListScope.planSections(
    entries: List<ObligationListItem>, today: LocalDate, zone: ZoneId, now: Instant, openObligation: (String) -> Unit,
) {
    val open = entries.filter(ObligationListItem::open)
    if (open.isEmpty()) {
        item { Panel { Hint("当前没有需要安排的义务或日程。") } }
        return
    }
    val scheduled = open.filter { it.start != null }
    val unresolvedPast = scheduled.filter { item ->
        (if (item.isAgenda) item.end ?: item.start else item.start)?.toInstant()?.isBefore(now) == true
    }
    val pastIds = unresolvedPast.mapTo(hashSetOf(), ObligationListItem::id)
    val upcoming = scheduled.filter { it.id !in pastIds }
    val (todayItems, later) = upcoming.partition {
        it.start?.atZoneSameInstant(zone)?.toLocalDate()?.let { date -> date <= today } == true
    }
    if (unresolvedPast.isNotEmpty()) obligationRows("已过计划时间", unresolvedPast, zone, openObligation, checkedAt = now)
    if (todayItems.isNotEmpty()) obligationRows("今日安排", todayItems, zone, openObligation)
    if (later.isNotEmpty()) obligationRows("后续安排", later, zone, openObligation)
    val withoutTime = open.filter { it.start == null }
    if (withoutTime.isNotEmpty()) obligationRows("未安排时间", withoutTime, zone, openObligation)
}

private fun LazyListScope.fulfillmentSections(
    entries: List<ObligationListItem>, zone: ZoneId, openObligation: (String) -> Unit,
) {
    if (entries.isEmpty()) {
        item { Panel { Hint("当前档案还没有履约记录。确认一条事务后，可在这里查看进度和凭证。") } }
        return
    }
    val inProgress = entries.filter { it.open && it.entry.status != "submitted" }
    val submitted = entries.filter { it.entry.status == "submitted" }
    val finished = entries.filterNot { it.open }
        .sortedByDescending { it.start?.toInstant() ?: Instant.MIN }
    if (inProgress.isNotEmpty()) obligationRows("待履约", inProgress, zone, openObligation)
    if (submitted.isNotEmpty()) obligationRows("本人已报告提交", submitted, zone, openObligation)
    if (finished.isNotEmpty()) obligationRows("已结束及归档", finished, zone, openObligation)
}

private fun LazyListScope.obligationRows(
    title: String, rows: List<ObligationListItem>, zone: ZoneId, openObligation: (String) -> Unit,
    empty: String? = null, checkedAt: Instant? = null,
) {
    item(key = "section-$title") {
        if (rows.isEmpty() && empty != null) Panel { SectionTitle(title); Hint(empty) }
        else SectionTitle(title)
    }
    items(rows, key = { it.id }) { item -> ObligationListCard(item, zone, checkedAt, openObligation) }
}

@Composable
private fun ObligationListCard(
    item: ObligationListItem, zone: ZoneId, checkedAt: Instant?, openObligation: (String) -> Unit,
) {
    Panel {
        Text(item.entry.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        val time = item.start?.let { formatTime(it.atZoneSameInstant(zone).toOffsetDateTime()) }
        val end = item.end?.let { formatTime(it.atZoneSameInstant(zone).toOffsetDateTime()) }
        val timeLabel = when {
            time == null -> "时间待定"
            !item.isAgenda -> "截止 $time"
            end == null -> "开始 $time"
            else -> "$time 至 $end"
        }
        Text(timeLabel)
        val status = if (item.entry.status == "active") "待开始" else assistantEntryStatus(item.entry)
        val overdue = !item.isAgenda && checkedAt != null && item.start?.toInstant()?.isBefore(checkedAt) == true
        Hint(if (overdue) "$status · 已过截止时间" else status)
        TextButton(onClick = { openObligation(item.id) }) { Text("打开履约") }
    }
}
