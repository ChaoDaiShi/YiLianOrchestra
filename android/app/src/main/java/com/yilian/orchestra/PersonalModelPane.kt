package com.yilian.orchestra

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.time.Duration
import java.time.LocalDate
import java.time.ZonedDateTime
import java.util.UUID
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private data class PersonalModelReview(val revision: Long, val cloud: PersonalModel?, val updatedAt: String?)

@Composable
internal fun PersonalModelPane(session: Session?) {
    if (session?.isAccount != true) {
        Column(Modifier.fillMaxSize()) {
            Panel { Hint("请登录正式账号后打开个人模型。") }
        }
        return
    }
    val context = LocalContext.current
    val sync = remember(context) { OrchestraSync.get(context) }
    val profile = sync.profile(session)
    key(profile) {
        val store = remember { PersonalModelStore(context, profile) }
        AccountPersonalModelPane(session, store, sync.remote)
    }
}

@Composable
private fun AccountPersonalModelPane(session: Session, store: PersonalModelStore, api: GoalApi) {
    var local by remember { mutableStateOf(store.load()) }
    var expirations by remember { mutableStateOf(store.memoryExpirations()) }
    var today by remember { mutableStateOf(LocalDate.now()) }
    var edit by remember { mutableStateOf<PersonalRecord?>(null) }
    var editing by remember { mutableStateOf(false) }
    var passphrase by remember { mutableStateOf("") }
    var review by remember { mutableStateOf<PersonalModelReview?>(null) }
    var useCloudCinema by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        while (true) {
            val now = ZonedDateTime.now()
            today = now.toLocalDate()
            val midnight = today.plusDays(1).atStartOfDay(now.zone)
            delay(Duration.between(now, midnight).toMillis().coerceAtLeast(1))
        }
    }

    fun save(updated: PersonalModel) {
        store.save(updated)
        local = updated
        expirations = store.memoryExpirations()
    }

    fun perform(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = ""
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.status == 409) {
                    review = null
                    message = "云端版本已更新。请重新读取并核对后同步，本机内容仍已保留。"
                } else message = error.detail.ifBlank { "暂时无法同步个人模型。" }
            } catch (_: AEADBadTagException) {
                review = null
                message = "无法解密云端副本，请确认口令与另一端相同。"
            } catch (error: AccountAccessError) {
                message = error.message.orEmpty()
            } catch (_: Exception) {
                message = "当前无法读取或同步个人模型，本机内容仍已保留。"
            } finally {
                busy = false
            }
        }
    }

    fun upload(snapshot: PersonalModelReview, chosen: PersonalModel) = perform {
        val password = passphrase
        val envelope = withContext(Dispatchers.Default) { sealPersonalModel(chosen.encode().toString(), password) }
        api.syncPersonalModel(session, snapshot.revision, envelope)
        save(chosen)
        review = null
        passphrase = ""
        message = "已同步加密副本。"
    }

    LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Panel {
                SectionTitle("加密同步")
                Hint("${session.displayName} · 口令需与其他设备相同，服务只接收加密副本。")
                OutlinedTextField(passphrase, {
                    passphrase = it
                    review = null
                }, Modifier.fillMaxWidth(), singleLine = true, enabled = !busy,
                    label = { Text("同步口令") }, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                Button(enabled = !busy && passphrase.isNotEmpty(), onClick = {
                    review = null
                    perform {
                        val password = passphrase
                        val snapshot = api.personalModelSnapshot(session)
                        val cloud = snapshot.envelope?.let { envelope ->
                            withContext(Dispatchers.Default) {
                                PersonalModel.decode(JSONObject(openPersonalModel(envelope, password)))
                            }
                        }
                        useCloudCinema = false
                        review = PersonalModelReview(snapshot.revision, cloud, snapshot.updatedAt)
                    }
                }) { Text("读取并核对云端") }
                if (message.isNotBlank()) Hint(message)
            }
        }
        review?.let { checked ->
            item {
                Panel {
                    SectionTitle("核对同步内容")
                    if (checked.cloud == null) {
                        Hint("当前没有云端副本。可将本机的 ${local.records.size} 条记录和影院偏好加密同步。")
                        Button(enabled = !busy, onClick = { upload(checked, local) }) { Text("加密同步本机内容") }
                    } else {
                        val cloud = checked.cloud
                        val localById = local.records.associateBy(PersonalRecord::id)
                        val cloudOnly = cloud.records.count { it.id !in localById }
                        val differing = cloud.records.count { it.id in localById && localById[it.id] != it }
                        Hint("本机 ${local.records.size} 条 · 云端 ${cloud.records.size} 条 · 云端版本 ${checked.revision}")
                        Hint("云端独有 $cloudOnly 条 · 同编号内容有差异 $differing 条")
                        checked.updatedAt?.let { Hint("云端更新于 $it") }
                        Hint("合并会保留同编号的本机记录，加入云端独有记录。")
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = useCloudCinema, onCheckedChange = { useCloudCinema = it }, enabled = !busy)
                            Text("合并时采用云端影院偏好")
                        }
                        Hint("云端影院偏好 · ${if (cloud.cinema.enabled) "已启用" else "未启用"} · " +
                            "${cloud.cinema.budget.ifBlank { "无预算" }} · ${cloud.cinema.preference?.label ?: "未选择"}")
                        Button(enabled = !busy, onClick = { upload(checked, local.merge(cloud, useCloudCinema)) }) {
                            Text("合并并加密同步")
                        }
                        OutlinedButton(enabled = !busy, onClick = {
                            save(cloud)
                            review = null
                            passphrase = ""
                            message = "已用核对过的云端副本替换本机内容。"
                        }) { Text("用云端副本替换本机") }
                        OutlinedButton(enabled = !busy, onClick = { upload(checked, local) }) { Text("用本机内容覆盖云端副本") }
                    }
                    TextButton(enabled = !busy, onClick = { review = null; passphrase = "" }) { Text("结束核对") }
                }
            }
            val cloud = checked.cloud
            if (cloud != null) {
                items(cloud.records, key = { "cloud/${it.id}" }) { record ->
                    Panel {
                        Hint("云端 · ${record.kind.label}${if (record.active) "" else " · 已暂停"}")
                        Text(record.content)
                        record.target?.let { Hint(it.label) }
                        if (record.keywords.isNotEmpty()) Hint(record.keywords.joinToString("、"))
                    }
                }
            }
        }
        item { PersonalCinemaEditor(local.cinema, !busy) { save(local.copy(cinema = it)) } }
        item { PersonalMemorySearchPane(local.records, expirations, today, store) }
        item { PersonalEvidencePane(local.records, store) }
        item {
            Panel {
                SectionTitle("本机记录")
                Button(enabled = !busy, onClick = { edit = null; editing = true }) { Text("新增记录") }
                if (local.records.isEmpty()) Hint("暂无记录")
            }
        }
        items(local.records, key = { "local/${it.id}" }) { record ->
            Panel {
                Hint(record.kind.label + if (record.active) "" else " · 已暂停")
                Text(record.content)
                record.target?.let { Hint(it.label) }
                if (record.keywords.isNotEmpty()) Hint(record.keywords.joinToString("、"))
                expirations[record.id]?.let { date -> Hint(if (date < today) "已过期 · $date" else "本机有效至 $date") }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled = !busy, onClick = { edit = record; editing = true }) { Text("编辑") }
                    TextButton(enabled = !busy, onClick = {
                        save(local.copy(records = local.records.map { if (it.id == record.id) it.copy(active = !it.active) else it }))
                    }) { Text(if (record.active) "暂停" else "启用") }
                }
            }
        }
    }
    if (editing) PersonalRecordEditor(edit, edit?.id?.let(expirations::get), { editing = false }, { updated, expiresOn ->
        val records = if (edit == null) listOf(updated) + local.records
        else local.records.map { if (it.id == updated.id) updated else it }
        store.setMemoryExpiry(updated.id, expiresOn)
        save(local.copy(records = records))
        editing = false
    }, {
        save(local.copy(records = local.records.filterNot { it.id == edit?.id }))
        editing = false
    })
}

@Composable
private fun PersonalCinemaEditor(settings: PersonalCinema, enabled: Boolean, save: (PersonalCinema) -> Unit) {
    var draft by remember(settings) { mutableStateOf(settings) }
    val validBudget = draft.budget.isBlank() || cinemaAmount(draft.budget) != null
    Panel {
        SectionTitle("影院偏好")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("允许使用影院偏好", Modifier.weight(1f))
            Switch(checked = draft.enabled, onCheckedChange = { draft = draft.copy(enabled = it) }, enabled = enabled)
        }
        OutlinedTextField(draft.budget, { draft = draft.copy(budget = it) }, Modifier.fillMaxWidth(), enabled = enabled,
            label = { Text("预算（元，选填）") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            singleLine = true, isError = !validBudget)
        PersonalChoice("排序方式", draft.preference, listOf(null) + PersonalCinemaWeight.entries, enabled,
            { it?.label ?: "未选择" }) { draft = draft.copy(preference = it) }
        OutlinedButton(enabled = enabled && validBudget && draft != settings, onClick = {
            save(draft.copy(budget = draft.budget.trim()))
        }) { Text("保存影院偏好") }
    }
}

@Composable
private fun PersonalRecordEditor(
    original: PersonalRecord?,
    expiresOn: LocalDate?,
    close: () -> Unit,
    save: (PersonalRecord, LocalDate?) -> Unit,
    remove: () -> Unit,
) {
    var kind by remember(original) { mutableStateOf(original?.kind ?: PersonalRecordKind.Goal) }
    var content by remember(original) { mutableStateOf(original?.content.orEmpty()) }
    var target by remember(original) { mutableStateOf(original?.target) }
    var words by remember(original) { mutableStateOf(original?.keywords?.joinToString("、").orEmpty()) }
    var expiryText by remember(original, expiresOn) { mutableStateOf(expiresOn?.toString().orEmpty()) }
    val expiry = if (expiryText.isBlank()) null else runCatching { LocalDate.parse(expiryText.trim()) }.getOrNull()
    val validExpiry = expiryText.isBlank() || expiry != null
    val keywords = words.split(Regex("[，,、；;\\s]+")).map(String::trim).filter(String::isNotEmpty).distinct()
    val valid = content.isNotBlank() && (kind != PersonalRecordKind.Rule || target != null) &&
        (kind != PersonalRecordKind.Memory || keywords.isNotEmpty() && validExpiry)
    AlertDialog(
        onDismissRequest = close,
        title = { Text(if (original == null) "新增记录" else "编辑记录") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PersonalChoice("类型", kind, PersonalRecordKind.entries, true, PersonalRecordKind::label) { kind = it }
                OutlinedTextField(content, { content = it }, Modifier.fillMaxWidth(), label = { Text("内容") }, minLines = 2)
                if (kind.allowsTarget) {
                    PersonalChoice("适用功能", target, listOf(null) + PersonalTarget.entries, true,
                        { it?.label ?: "未指定" }) { target = it }
                }
                if (kind == PersonalRecordKind.Memory) {
                    OutlinedTextField(words, { words = it }, Modifier.fillMaxWidth(), label = { Text("关键词") })
                    OutlinedTextField(expiryText, { expiryText = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("本机有效至 YYYY-MM-DD（选填）") }, isError = !validExpiry)
                }
                if (original != null) TextButton(onClick = remove) {
                    Text("删除本机记录", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = {
                save(PersonalRecord(original?.id ?: UUID.randomUUID().toString(), kind, content.trim(),
                    target.takeIf { kind.allowsTarget }, keywords.takeIf { kind == PersonalRecordKind.Memory }.orEmpty(),
                    original?.active ?: true), expiry.takeIf { kind == PersonalRecordKind.Memory })
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = close) { Text("取消") } },
    )
}

@Composable
private fun <T> PersonalChoice(label: String, selected: T, items: List<T>, enabled: Boolean, display: (T) -> String, choose: (T) -> Unit) {
    var opened by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(enabled = enabled, onClick = { opened = true }) { Text("$label · ${display(selected)}") }
        DropdownMenu(expanded = opened, onDismissRequest = { opened = false }) {
            for (item in items) DropdownMenuItem(text = { Text(display(item)) }, onClick = {
                choose(item)
                opened = false
            })
        }
    }
}
