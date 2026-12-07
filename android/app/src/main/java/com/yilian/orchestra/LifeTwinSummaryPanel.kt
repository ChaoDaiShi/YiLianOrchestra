package com.yilian.orchestra

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import java.time.Instant
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private data class SummaryDomain(val domain: LifeDomain, val maturity: LifeMaturity, val count: Int) {
    fun encode() = JSONObject()
        .put("domain", domain.code)
        .put("maturity", when (maturity) {
            LifeMaturity.EARLY_OBSERVATION -> "initial_observation"
            LifeMaturity.EARLY_BASELINE -> "initial_baseline"
            LifeMaturity.VERIFIED_ROUTINE -> "verified_routine"
            LifeMaturity.NO_EVIDENCE -> error("无证据的维度没有摘要")
        })
        .put("sample_count", count)
}

private data class CompanionSummary(val at: Instant, val domains: List<SummaryDomain>) {
    fun encode() = JSONObject().put("schema_version", 1).put("generated_at", at.toString())
        .put("domains", JSONArray(domains.map(SummaryDomain::encode))).toString()

    companion object {
        fun decode(plaintext: String): CompanionSummary {
            val root = JSONObject(plaintext)
            require(root.getInt("schema_version") == 1)
            val rows = root.getJSONArray("domains")
            require(rows.length() in 1..LifeDomain.entries.size)
            val decoded = (0 until rows.length()).map { index ->
                val row = rows.getJSONObject(index)
                val domain = LifeDomain.entries.single { it.code == row.getString("domain") }
                val maturity = when (row.getString("maturity")) {
                    "initial_observation" -> LifeMaturity.EARLY_OBSERVATION
                    "initial_baseline" -> LifeMaturity.EARLY_BASELINE
                    "verified_routine" -> LifeMaturity.VERIFIED_ROUTINE
                    else -> error("未知的维度成熟度")
                }
                SummaryDomain(domain, maturity, row.getInt("sample_count").also { require(it > 0) })
            }
            require(decoded.distinctBy(SummaryDomain::domain).size == decoded.size)
            return CompanionSummary(Instant.parse(root.getString("generated_at")), decoded)
        }
    }
}

@Composable
internal fun LifeTwinSummaryPanel(snapshot: LifeSnapshot, session: Session?, baselines: List<RoutineBaseline> = emptyList()) {
    if (session?.isAccount != true) return
    val context = LocalContext.current
    val remote = remember(context) { OrchestraSync.get(context).remote }
    val coroutine = rememberCoroutineScope()
    var version by remember(session.userId) { mutableStateOf<PersonalModelSnapshot?>(null) }
    var companion by remember(session.userId) { mutableStateOf<CompanionSummary?>(null) }
    var selected by remember(session.userId) { mutableStateOf(setOf<LifeDomain>()) }
    var password by remember(session.userId) { mutableStateOf("") }
    var busy by remember(session.userId) { mutableStateOf(false) }
    var message by remember(session.userId) { mutableStateOf("") }
    var deleting by remember(session.userId) { mutableStateOf(false) }
    val activeSync = version
    val domains = remember(snapshot.events, baselines) {
        val byDomain = baselines.groupBy(RoutineBaseline::domain)
        snapshot.events.filter { it.evidenceKind != LifeEvidence.PLANNED && it.weight > 0 }
            .groupingBy(LifeEvent::domain).eachCount().entries.sortedBy { it.key.code }.map { (domain, count) ->
            val maturity = byDomain[domain].orEmpty().maxOfOrNull { it.maturity } ?: LifeMaturity.EARLY_OBSERVATION
            SummaryDomain(domain, maturity, count)
        }
    }
    val chosen = domains.filter { it.domain in selected }

    fun perform(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = ""
        coroutine.launch {
            try {
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (error: ApiException) {
                if (error.status == 409) {
                    version = null
                    companion = null
                    message = "另一设备已更新摘要，请重新读取云端版本。"
                } else message = "暂时无法访问云端摘要。"
            } catch (_: AEADBadTagException) {
                message = "无法解密，请核对同步口令。"
            } catch (_: Exception) {
                message = "摘要无法读取或同步。"
            } finally {
                busy = false
            }
        }
    }

    Panel {
        SectionTitle("跨端加密摘要")
        Hint("可选择同步维度、成熟度与证据条数。另一设备可用同一口令查看。")
        OutlinedButton(enabled = !busy, onClick = { perform {
            version = remote.lifeTwinSummary(session)
            companion = null
        } }) { Text("读取云端摘要版本") }
        if (activeSync != null) {
            Hint(if (activeSync.envelope == null) "云端当前没有摘要" else "云端版本 ${activeSync.revision}")
            OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(), enabled = !busy,
                singleLine = true, label = { Text("摘要口令") }, visualTransformation = PasswordVisualTransformation())
            for (row in domains) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(row.domain in selected, { checked ->
                        selected = if (checked) selected + row.domain else selected - row.domain
                    }, enabled = !busy)
                    Text("${row.domain.label} · ${row.maturity.label} · ${row.count} 条")
                }
            }
            Button(enabled = !busy && chosen.isNotEmpty() && password.isNotEmpty(), onClick = { perform {
                val data = CompanionSummary(Instant.now(), chosen)
                val envelope = withContext(Dispatchers.Default) {
                    sealPersonalModel(data.encode(), password, context = LIFE_TWIN_SUMMARY_AAD)
                }
                version = remote.updateLifeTwinSummary(session, activeSync.revision, envelope)
                companion = null
                password = ""
                message = "已同步 ${chosen.size} 个已选维度的密文摘要。"
            } }) { Text(if (activeSync.envelope == null) "加密同步所选维度" else "加密替换云端摘要") }
            activeSync.envelope?.let { existing ->
                OutlinedButton(enabled = !busy && password.isNotEmpty(), onClick = { perform {
                    companion = withContext(Dispatchers.Default) {
                        CompanionSummary.decode(openPersonalModel(existing, password, LIFE_TWIN_SUMMARY_AAD))
                    }
                    password = ""
                } }) { Text("在当前设备查看云端摘要") }
                TextButton(enabled = !busy, onClick = { deleting = true }) { Text("删除云端摘要") }
            }
        }
        companion?.let { cloud ->
            Hint("云端摘要 · ${cloud.at}")
            for (row in cloud.domains) Text("${row.domain.label} · ${row.maturity.label} · ${row.count} 条")
        }
        if (message.isNotEmpty()) Hint(message)
    }
    if (deleting && activeSync != null) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text("删除云端生活孪生摘要？") },
        confirmButton = { TextButton(onClick = {
            deleting = false
            perform {
                version = remote.updateLifeTwinSummary(session, activeSync.revision, null)
                companion = null
                password = ""
                message = "云端摘要已删除。"
            }
        }) { Text("确认删除") } },
        dismissButton = { TextButton(onClick = { deleting = false }) { Text("取消") } },
    )
}
