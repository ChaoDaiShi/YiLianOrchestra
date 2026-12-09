package com.yilian.orchestra

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class DailyShare(
    val uris: List<Uri> = emptyList(), val text: String? = null, val provenance: String = "USER_SHARED",
    val document: DailyDocument? = null,
)

internal fun dailyTime(text: String, zone: ZoneId = ZoneId.systemDefault()): OffsetDateTime? {
    val value = text.trim().replace(' ', 'T')
    if (value.isBlank()) return null
    return runCatching { OffsetDateTime.parse(value) }.getOrElse { LocalDateTime.parse(value).atZone(zone).toOffsetDateTime() }
}

@Composable
internal fun DailyInboxPane(
    session: Session?, shared: DailyShare?, consumeShare: () -> Unit, targetId: String?, showSources: Boolean,
    openObligation: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val profile = assistantProfile(session)
    val sync = remember(context) { OrchestraSync.get(context) }
    val store = remember(context) { DailyStore(context) }
    val scope = rememberCoroutineScope()
    val records by remember(profile) { store.dao.items(profile) }.collectAsStateWithLifecycle(initialValue = emptyList())
    val entries by remember(profile) { sync.assistantDao.entries(profile) }.collectAsStateWithLifecycle(initialValue = emptyList())
    var tab by rememberSaveable(profile, targetId, showSources) {
        mutableStateOf(if (showSources) "来源与提醒" else if (targetId != null) "日程" else "待核对")
    }
    var error by remember(profile) { mutableStateOf("") }
    var notice by remember(profile) { mutableStateOf("") }
    var busy by remember(profile) { mutableStateOf(false) }
    var documents by remember(profile) { mutableStateOf<List<DailyDocument>>(emptyList()) }
    var paste by rememberSaveable(profile) { mutableStateOf(false) }
    var pasted by rememberSaveable(profile) { mutableStateOf("") }
    var received by rememberSaveable(profile) { mutableStateOf("") }
    var textProvenance by rememberSaveable(profile) { mutableStateOf("USER_PROVIDED") }
    var reviewId by rememberSaveable(profile) { mutableStateOf<String?>(null) }
    var range by rememberSaveable(profile) { mutableStateOf("全部") }
    var deleteId by remember(profile) { mutableStateOf<String?>(null) }
    var batchSeries by rememberSaveable(profile) { mutableStateOf<String?>(null) }
    var batchLead by rememberSaveable(profile) { mutableStateOf("") }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) scope.launch { restoreDailyReminders(context.applicationContext) }
    }

    fun work(block: suspend () -> String) {
        if (busy) return
        error = ""
        notice = ""
        busy = true
        scope.launch {
            try { notice = block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: "本次操作没有保存。" }
            finally { busy = false }
        }
    }
    fun read(uris: List<Uri>) {
        work {
            val failures = mutableListOf<String>()
            val decoded = uris.take(12).mapNotNull { uri ->
                try { readDailyDocument(context, uri) } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { failures += failure.message ?: "不能读取其中一个文件。"; null }
            }
            documents = documents + decoded
            tab = "待核对"
            if (failures.isNotEmpty()) error = failures.joinToString("\n")
            if (decoded.isEmpty()) "" else "打开待核对的文件预览。"
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> if (uris.isNotEmpty()) read(uris) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) work {
            val exported = store.export(profile)
            withContext(Dispatchers.IO) {
                checkNotNull(context.contentResolver.openOutputStream(uri)) { "无法写入所选文件。" }
                    .bufferedWriter(Charsets.UTF_8).use { it.write(exported) }
            }
            "已写入你选择的本机文件。"
        }
    }
    LaunchedEffect(shared) {
        shared ?: return@LaunchedEffect
        if (shared.text != null) { pasted = shared.text; textProvenance = shared.provenance; paste = true }
        shared.document?.let { documents = listOf(it) + documents; tab = "待核对" }
        if (shared.uris.isNotEmpty()) read(shared.uris)
        consumeShare()
    }
    LaunchedEffect(profile) {
        store.dao.expire(profile, Instant.now().toEpochMilli())
        requestDailyRetention(context)
    }
    val reviewable = records.filter { it.processingStatus in DailyStore.reviewable }
    val today = LocalDate.now()
    val zone = ZoneId.systemDefault()
    val agenda = entries.filter { it.type in setOf("task", "agenda", "event", "schedule") && it.status != "archived" }.filter { row ->
        val day = row.startAt?.let { OffsetDateTime.parse(it).atZoneSameInstant(zone).toLocalDate() }
        when (range) {
            "今天" -> day == today || (day == null && row.type == "task" && row.status == "active")
            "七天" -> day != null && day in today..today.plusDays(6)
            else -> true
        }
    }.sortedBy { if (it.id == targetId) 0 else 1 }

    LazyColumn(contentPadding = contentPadding, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                for (name in listOf("待核对", "日程", "来源与提醒")) {
                    FilterChip(selected = tab == name, onClick = { tab = name }, label = { Text(name) })
                }
            }
            if (notice.isNotBlank()) Hint(notice)
            if (error.isNotBlank()) Text(error)
        }
        if (tab == "待核对") {
            item {
                Panel {
                    SectionTitle("事务收件箱")
                    if (reviewable.isEmpty() && documents.isEmpty()) Hint("暂无待核对信息。你可以导入一则通知、课程表或排班表。")
                    OutlinedButton(onClick = { paste = !paste }) { Text("整理文字") }
                    OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !busy) { Text("导入文件") }
                    if (paste) {
                        OutlinedTextField(pasted, { pasted = it }, Modifier.fillMaxWidth(), label = { Text("通知或要求原文") }, minLines = 3, maxLines = 8)
                        OutlinedTextField(received, { received = it }, Modifier.fillMaxWidth(), label = { Text("消息原始时间（选填）") },
                            placeholder = { Text("YYYY-MM-DD HH:mm") })
                        Hint("相对日期使用填写的原始消息时间。没有时间证据时，可以在核对时手动确认。")
                        Button(enabled = pasted.isNotBlank() && !busy, onClick = {
                            work {
                                val body = pasted.trim()
                                val time = dailyTime(received)?.toInstant()
                                val reference = digestText(body + "|" + time.toString())
                                val added = store.importText(profile, IntakeText("本人提供", "local.text", reference,
                                    "", body, time, textProvenance))
                                pasted = ""; received = ""; textProvenance = "USER_PROVIDED"; paste = false
                                if (added != null) "已加入待核对。" else "这段内容已经登记。"
                            }
                        }) { Text("提取事务") }
                    }
                }
            }
            documents.firstOrNull()?.let { file ->
                item {
                    if (file.format == "BACKUP") {
                        Panel {
                            SectionTitle(file.name)
                            Hint("恢复写入当前本机档案。通知来源授权和旧提醒需要重新确认。")
                            Button(enabled = !busy, onClick = {
                                work {
                                    val count = store.restore(profile, org.json.JSONObject(file.text))
                                    documents = documents.drop(1)
                                    "已从备份恢复 $count 条来源记录。"
                                }
                            }) { Text("确认恢复本机事务") }
                            TextButton(onClick = { documents = documents.drop(1) }) { Text("关闭文件") }
                        }
                    } else DailyDocumentReview(file, busy,
                        dismiss = { documents = documents.drop(1) },
                        save = { text, series, term ->
                            work {
                                val count = if (series.isBlank()) {
                                    val draft = store.importText(profile, IntakeText(file.name, "local.document", digestText(file.name + text),
                                        file.name, text, null, "USER_IMPORTED_" + file.format))
                                    if (draft == null) 0 else 1
                                } else {
                                    val rows = if (file.format == "ICS") DailyScheduleImport.ical(text, zone) else DailyScheduleImport.csv(text, zone, term)
                                    val added = store.importSchedule(profile, file.name, series, rows)
                                    if (added > 0) batchSeries = series
                                    added
                                }
                                documents = documents.drop(1)
                                if (count == 0) "没有新的记录。" else "已保存 $count 条待核对信息。"
                            }
                        })
                }
            }
            batchSeries?.let { series ->
                item {
                    Panel {
                        SectionTitle(series)
                        OutlinedTextField(batchLead, { batchLead = it }, Modifier.fillMaxWidth(), label = { Text("未来安排提前提醒分钟（选填）") })
                        OutlinedButton(enabled = !busy, onClick = {
                            work {
                                val count = store.confirmScheduleBatch(profile, series, reminderLead(batchLead))
                                batchSeries = null
                                if (batchLead.isNotBlank() && Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                                "已确认 $count 条安排。"
                            }
                        }) { Text("确认本批已核对的安排") }
                    }
                }
            }
            items(reviewable, key = { it.id }) { item ->
                DailySourceCard(item,
                    review = { reviewId = if (reviewId == item.id) null else item.id },
                    dismiss = { work { store.dismiss(profile, item.id); "已忽略。" } },
                )
                if (reviewId == item.id) DailyReviewEditor(item, entries, records, busy) { choice ->
                    work {
                        val entry = store.confirm(profile, item.id, item.revision, choice)
                        reviewId = null
                        if (choice.reminderLead != null && Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                        "已更新「" + entry.title + "」。"
                    }
                }
            }
        }
        if (tab == "日程") {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    for (name in listOf("全部", "今天", "七天")) FilterChip(selected = range == name, onClick = { range = name }, label = { Text(name) })
                }
                if (agenda.isEmpty()) Hint("这个时段没有本机记录。")
            }
            items(agenda, key = { it.id }) { entry ->
                val history = records.filter { it.entryId == entry.id }
                val reminder = entries.firstOrNull { it.id == DailyStore.reminderId(entry.id) }
                DailyAgendaCard(entry, history, reminder, busy, expanded = targetId == entry.id,
                    openObligation = openObligation?.takeIf { entry.type in setOf("task", "agenda") }
                        ?.let { open -> { open(entry.id) } }, action = { state ->
                    work { store.finish(profile, entry.id, state); "事务状态已保存。" }
                }, remind = { lead ->
                    work {
                        store.changeReminder(profile, entry.id, lead)
                        if (lead != null && Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                        if (lead != null) "提醒已排程，可查看系统状态。" else "已取消提醒。"
                    }
                }, modify = { revised ->
                    work { store.editConfirmed(profile, entry, revised); "新时间已保存，相关提醒已重新核对。" }
                }, respond = { id, snooze ->
                    work {
                        store.respondToReminder(profile, id, snooze)
                        if (snooze) "已设为十分钟后提醒。" else "已保存你的知晓回执。"
                    }
                }, removeEvidence = { deleteId = it })
            }
        }
        if (tab == "来源与提醒") {
            item { DailySourcesPanel(store, profile, busy, action = ::work, download = { save.launch("orchestra-private-inbox.json") }) }
            items(records.filter { it.processingStatus !in DailyStore.reviewable && it.entryId == null }, key = { it.id }) { record ->
                DailySourceCard(record, review = null, dismiss = { deleteId = record.id })
            }
        }
    }
    deleteId?.let { id ->
        AlertDialog(onDismissRequest = { deleteId = null }, title = { Text("删除这条来源？") }, text = { Text("该来源和证据会从本机清除。已确认的个人安排仍保留。") },
            confirmButton = { TextButton(onClick = { deleteId = null; work { store.deleteHistory(profile, id); "来源已删除。" } }) { Text("删除来源") } },
            dismissButton = { TextButton(onClick = { deleteId = null }) { Text("返回") } })
    }
}

private fun reminderLead(value: String): Long? = value.trim().takeIf(String::isNotBlank)?.let {
    requireNotNull(it.toLongOrNull()) { "请输入有效的提醒提前分钟数。" }.also { lead -> require(lead in 0..10_080) }
}

@Composable
private fun DailyDocumentReview(document: DailyDocument, busy: Boolean, dismiss: () -> Unit,
    save: (String, String, ScheduleImportConfig?) -> Unit) {
    val openAsSchedule = document.format in setOf("CSV", "XLSX", "ICS", "SCREEN_TABLE")
    var mode by remember(document) { mutableStateOf(if (openAsSchedule) "日程" else "文字") }
    var text by remember(document) { mutableStateOf(if (openAsSchedule) document.table?.toCsv() ?: document.text else document.text) }
    var series by remember(document) { mutableStateOf(document.name.substringBeforeLast('.')) }
    var firstMonday by remember(document) { mutableStateOf("") }
    var periodText by remember(document) { mutableStateOf("") }
    var error by remember(document) { mutableStateOf("") }
    Panel {
        SectionTitle(document.name)
        if (document.mustReviewLayout) Hint("请核对识别内容与原版。表头或行列错位时，可修改预览或改用 CSV 和 XLSX。")
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            FilterChip(mode == "文字", { mode = "文字"; text = document.text }, label = { Text("文字") })
            FilterChip(mode == "日程", { mode = "日程"; text = document.table?.toCsv() ?: document.text }, label = { Text("日程") })
        }
        OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), label = { Text("导入预览，可编辑") }, minLines = 4, maxLines = 9)
        if (mode == "日程") {
            OutlinedTextField(series, { series = it }, Modifier.fillMaxWidth(), label = { Text("日程来源名称") })
            if (document.format != "ICS") {
                Hint("有实际日期的表填写日期、开始和结束列。按周次导入课程时填写学期第一周的周一和学校节次时间。")
                OutlinedTextField(firstMonday, { firstMonday = it }, Modifier.fillMaxWidth(), label = { Text("学期第一周周一") }, placeholder = { Text("YYYY-MM-DD") })
                OutlinedTextField(periodText, { periodText = it }, Modifier.fillMaxWidth(), label = { Text("节次时间，每行一节") },
                    placeholder = { Text("节次=HH:mm-HH:mm") })
            }
        }
        if (error.isNotBlank()) Hint(error)
        Button(enabled = !busy && text.isNotBlank() && (mode == "文字" || series.isNotBlank()), onClick = {
            val result = runCatching {
                if (mode != "日程" || firstMonday.isBlank()) null else ScheduleImportConfig(LocalDate.parse(firstMonday.trim()),
                    periodText.lineSequence().filter(String::isNotBlank).associate { line ->
                        line.substringBefore('=').trim().toInt() to line.substringAfter('=').trim()
                    })
            }
            result.onSuccess { save(text, if (mode == "日程") series.trim() else "", it) }
                .onFailure { error = it.message ?: "请核对学期和节次。" }
        }) { Text("保存待核对内容") }
        TextButton(onClick = dismiss, enabled = !busy) { Text("关闭文件") }
    }
}

@Composable
private fun DailySourceCard(record: DailyIntake, review: (() -> Unit)?, dismiss: () -> Unit) {
    var expanded by rememberSaveable(record.id) { mutableStateOf(false) }
    val data = record.fields()
    Panel {
        SectionTitle(data.dailyText("title") ?: record.title.ifBlank { "待核对来源" })
        val time = record.receivedAt?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDateTime().toString().replace('T', ' ') }
        Hint(listOfNotNull(record.sourceApp, time, "版本 " + record.revision).joinToString(" · "))
        if (record.sourceStatus == "NOTIFICATION_REMOVED") Hint("原通知已从系统移除。")
        if (!record.contentAvailable) Hint("原文不可读或已过保留期。")
        if (record.processingStatus == "INSUFFICIENT_EVIDENCE") Hint("关键信息需要你补充。")
        val day = data.dailyText("deadline_at") ?: data.dailyText("day") ?: data.dailyText("starts_at")
        if (day != null) Text(day)
        if (data.optString("action") in setOf("CHANGE","CANCEL","RESCHEDULED")) Text("有变更待核对")
        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起来源" else "查看来源") }
        if (expanded) {
            if (record.body.isNotBlank()) Text(record.body)
            Hint(record.sourcePackage + " · 摘要 " + record.contentDigest.take(16))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (review != null) OutlinedButton(onClick = review) { Text("核对") }
            TextButton(onClick = dismiss) { Text(if (review == null) "删除来源" else "忽略") }
        }
    }
}

@Composable
private fun DailyReviewEditor(record: DailyIntake, entries: List<AssistantEntry>, records: List<DailyIntake>,
    busy: Boolean, approve: (IntakeReview) -> Unit) {
    val data = record.fields()
    val isSchedule = data.has("schedule_kind")
    val choices = entries.filter { it.type == if (isSchedule) "agenda" else "task" }.filter { it.status != "archived" }
    var title by rememberSaveable(record.id) { mutableStateOf(data.optString("title").takeUnless { it == "null" }.orEmpty()) }
    var deadline by rememberSaveable(record.id) { mutableStateOf(data.dailyText("deadline_at").orEmpty()) }
    var starts by rememberSaveable(record.id) { mutableStateOf(data.dailyText("starts_at").orEmpty()) }
    var ends by rememberSaveable(record.id) { mutableStateOf(data.dailyText("ends_at").orEmpty()) }
    var place by rememberSaveable(record.id) { mutableStateOf(data.optString("location")) }
    var materials by rememberSaveable(record.id) { mutableStateOf(data.optString("required_materials")) }
    var submission by rememberSaveable(record.id) { mutableStateOf(data.optString("submission_method")) }
    var reminder by rememberSaveable(record.id) { mutableStateOf("") }
    var target by rememberSaveable(record.id) { mutableStateOf<String?>(null) }
    var split by rememberSaveable(record.id) { mutableStateOf(false) }
    var pickTarget by remember(record.id) { mutableStateOf(false) }
    var error by remember(record.id) { mutableStateOf("") }
    val priorId = records.firstOrNull { it.id != record.id && it.candidateKey == record.candidateKey && it.entryId != null }?.entryId
    val nameMatches = choices.filter { DailyStore.taskKey(it.title) == record.candidateKey }
    val suggested = if (isSchedule) choices.firstOrNull { it.id == priorId } else nameMatches.singleOrNull()
    val selected = if (split) null else target?.let { id -> choices.firstOrNull { it.id == id } } ?: suggested
    val previous = selected?.let { entry -> records.filter { it.entryId == entry.id }.maxByOrNull(DailyIntake::updatedAt)?.fields() }
    val needsTarget = data.optString("action") in setOf("CHANGE", "CANCEL") && !split
    val ambiguous = !isSchedule && nameMatches.size > 1 && selected == null && !split
    Panel {
        OutlinedTextField(title, { title = it }, Modifier.fillMaxWidth(), label = { Text("事务名称") })
        if (isSchedule) {
            OutlinedTextField(starts, { starts = it }, Modifier.fillMaxWidth(), label = { Text("开始时间") })
            OutlinedTextField(ends, { ends = it }, Modifier.fillMaxWidth(), label = { Text("结束时间") })
        } else {
            OutlinedTextField(deadline, { deadline = it }, Modifier.fillMaxWidth(), label = { Text("准确截止时间（选填）") }, placeholder = { Text("YYYY-MM-DD HH:mm") })
            if (data.optString("deadline_precision") in setOf("DAY", "BEFORE_DAY", "WEEK")) Hint("来源只提供了日期或范围。填写准确时间后才能按截止时间提醒。")
        }
        OutlinedTextField(place, { place = it }, Modifier.fillMaxWidth(), label = { Text("地点（选填）") })
        OutlinedTextField(materials, { materials = it }, Modifier.fillMaxWidth(), label = { Text("材料或说明（选填）") })
        if (!isSchedule) OutlinedTextField(submission, { submission = it }, Modifier.fillMaxWidth(), label = { Text("提交方式（选填）") })
        OutlinedTextField(reminder, { reminder = it }, Modifier.fillMaxWidth(), label = { Text("提前提醒分钟（选填）") })
        if (choices.isNotEmpty()) {
            TextButton(onClick = { pickTarget = !pickTarget }) { Text(selected?.title ?: "关联已有事务或安排") }
            if (pickTarget) {
                FilterChip(target == null && !split, { target = null; split = false; pickTarget = false }, label = { Text("使用来源匹配建议") })
                if (data.optString("action") != "CANCEL") FilterChip(split, { split = true; target = null; pickTarget = false },
                    label = { Text("拆分为另一项事务") })
                val matching = choices.sortedByDescending { it in nameMatches || it.id == priorId }
                for (choice in matching.take(15)) FilterChip(selected?.id == choice.id,
                    { target = choice.id; split = false; pickTarget = false }, label = { Text(choice.title) })
            }
        }
        if (selected != null) {
            SectionTitle("要求变更对比")
            val fields = listOf(
                Triple("名称", selected.title, title),
                Triple(if (isSchedule) "开始时间" else "截止时间", selected.startAt.orEmpty(), if (isSchedule) starts else deadline),
                Triple("结束时间", selected.endAt.orEmpty(), ends),
                Triple("地点", previous?.dailyText("location").orEmpty(), place),
                Triple("材料", previous?.dailyText("required_materials").orEmpty(), materials),
                Triple("提交方式", previous?.dailyText("submission_method").orEmpty(), submission),
            ).filter { (_, before, after) -> after.isNotBlank() && before != after }
            if (data.optString("action") == "CANCEL") Text("状态将变为已取消。")
            for ((label, before, after) in fields) Text("$label · ${before.ifBlank { "未记录" }} → $after")
            if (fields.isEmpty() && data.optString("action") != "CANCEL") Hint("可将这条来源加入现有事务的证据。")
            if (entries.any { it.id == DailyStore.reminderId(selected.id) && it.status in setOf("active", "permission") }) {
                Hint("确认后将重新核对原有提醒。")
            }
        }
        if (ambiguous || needsTarget && selected == null) Hint("请先选择要关联的已有任务。")
        if (error.isNotBlank()) Hint(error)
        Button(enabled = title.isNotBlank() && !busy && !ambiguous && (!needsTarget || selected != null), onClick = {
            runCatching { IntakeReview(title, dailyTime(deadline), place, materials, reminderLead(reminder), selected?.id,
                dailyTime(starts), dailyTime(ends), split, selected, submission.takeIf(String::isNotBlank)) }
                .onSuccess(approve).onFailure { error = it.message ?: "请核对时间和提醒。" }
        }) { Text(if (selected != null) "确认并关联事务" else "确认事务") }
    }
}

@Composable
private fun DailyAgendaCard(entry: AssistantEntry, history: List<DailyIntake>, reminder: AssistantEntry?, busy: Boolean, expanded: Boolean,
    openObligation: (() -> Unit)?,
    action: (String) -> Unit, remind: (Long?) -> Unit, modify: (AssistantEntry) -> Unit,
    respond: (String, Boolean) -> Unit, removeEvidence: (String) -> Unit) {
    val context = LocalContext.current
    var open by rememberSaveable(entry.id, expanded) { mutableStateOf(expanded) }
    var lead by rememberSaveable(entry.id) { mutableStateOf("") }
    var editing by rememberSaveable(entry.id) { mutableStateOf(false) }
    var editStart by rememberSaveable(entry.id, entry.startAt) { mutableStateOf(entry.startAt.orEmpty()) }
    var editEnd by rememberSaveable(entry.id, entry.endAt) { mutableStateOf(entry.endAt.orEmpty()) }
    var editError by remember(entry.id) { mutableStateOf("") }
    val fields = history.maxByOrNull(DailyIntake::updatedAt)?.fields()
    val kind = when (fields?.optString("schedule_kind")) { "COURSE" -> "课程"; "SHIFT" -> "班次"; else -> if (entry.type == "task") "待办" else "安排" }
    val today = LocalDate.now()
    val due = entry.startAt?.let(OffsetDateTime::parse)
    val place = fields?.dailyText("location")
    Panel {
        SectionTitle(entry.title)
        val state = when {
            entry.status != "active" -> assistantEntryStatus(entry)
            entry.type == "task" && due != null && due.isBefore(OffsetDateTime.now()) -> "已逾期"
            due?.toLocalDate() == today -> "今天"
            else -> if (kind == "待办") "已确认待办" else "已确认安排"
        }
        Hint("$kind · $state")
        if (due != null) Text(formatTime(due) + (entry.endAt?.let { " 至 " + formatTime(OffsetDateTime.parse(it)) } ?: ""))
        else fields?.dailyText("day")?.let { Hint(it + " · 日期范围") }
        if (!place.isNullOrBlank()) Text(place)
        if (reminder != null) {
            val acknowledged = runCatching { org.json.JSONObject(reminder.details).has("user_acknowledged_at") }.getOrDefault(false)
            Hint("提醒 · " + assistantEntryStatus(reminder) + if (acknowledged) " · 本人已知晓" else "")
        }
        TextButton(onClick = { open = !open }) { Text(if (open) "收起详情" else "查看事务详情") }
        if (openObligation != null) TextButton(onClick = openObligation) { Text("打开履约视图") }
        if (open) {
            if (entry.details.isNotBlank()) Text(entry.details)
            if (entry.status == "active") {
                TextButton(enabled = !busy, onClick = { editing = !editing }) { Text(if (entry.type == "task") "修改截止时间" else "修改时段") }
                if (editing) {
                    OutlinedTextField(editStart, { editStart = it }, Modifier.fillMaxWidth(),
                        label = { Text(if (entry.type == "task") "截止时间" else "开始时间") },
                        placeholder = { Text("YYYY-MM-DD HH:mm") })
                    if (entry.type != "task") OutlinedTextField(editEnd, { editEnd = it }, Modifier.fillMaxWidth(), label = { Text("结束时间") })
                    if (editError.isNotBlank()) Hint(editError)
                    Button(enabled = !busy, onClick = {
                        runCatching {
                            val start = dailyTime(editStart)
                            val end = if (entry.type == "task") null else dailyTime(editEnd)
                            require(entry.type == "task" || start != null && end != null && end > start) { "时间段需要有明确的开始和结束。" }
                            entry.copy(startAt = start?.toString(), endAt = end?.toString())
                        }.onSuccess { modify(it); editing = false }.onFailure { editError = it.message ?: "请核对时间。" }
                    }) { Text("保存新时间") }
                }
                OutlinedTextField(lead, { lead = it }, Modifier.fillMaxWidth(), label = { Text("提前提醒分钟") })
                OutlinedButton(enabled = !busy && due != null && lead.toLongOrNull()?.let { it in 0L..10080L } == true,
                    onClick = { remind(lead.toLong()) }) { Text("设定提醒") }
                if (reminder?.status in setOf("active","permission")) TextButton(enabled = !busy, onClick = { remind(null) }) { Text("取消提醒") }
                if (reminder?.status == "system_accepted") {
                    TextButton(enabled = !busy, onClick = { respond(reminder.id, true) }) { Text("十分钟后再提醒") }
                    TextButton(enabled = !busy, onClick = { respond(reminder.id, false) }) { Text("本人已知晓") }
                }
                TextButton(enabled = !busy, onClick = { action("reported_done") }) { Text("报告已完成") }
                TextButton(enabled = !busy, onClick = { action("canceled") }) { Text("取消事务") }
            } else TextButton(enabled = !busy, onClick = { action("archived") }) { Text("归档") }
            if (!place.isNullOrBlank()) TextButton(onClick = {
                val url = Uri.parse("https://uri.amap.com/search").buildUpon().appendQueryParameter("keyword", place).build()
                context.startActivity(Intent(Intent.ACTION_VIEW, url))
            }) { Text("在地图中查看地点") }
            if (!place.isNullOrBlank() && entry.startAt != null && entry.type == "agenda" && entry.status != "canceled") {
                DailyDepartureCard(entry, place, kind)
            }
            for (evidence in history) DailySourceCard(evidence, null) { removeEvidence(evidence.id) }
        }
    }
}
