package com.yilian.orchestra

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PersonalMemorySearchPane(records: List<PersonalRecord>, expirations: Map<String, LocalDate>, today: LocalDate,
    store: PersonalModelStore) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val files = remember { PersonalEmbeddingFiles(context) }
    val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf("") }
    var request by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf<List<PersonalMemoryHit>>(emptyList()) }
    var embedding by remember { mutableStateOf<ChineseGlove?>(null) }
    var index by remember { mutableStateOf<PersonalMemoryIndex?>(null) }
    var installed by remember { mutableStateOf(files.isInstalled()) }
    var semantic by remember { mutableStateOf(store.semanticSearchEnabled()) }
    var confirmDownload by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf(false) }
    var indexing by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }

    LaunchedEffect(records, expirations, today, semantic, installed) {
        indexing = true
        index = null
        try {
            val model = if (semantic && installed) {
                try {
                    embedding ?: files.load().also { embedding = it }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    notice = "无法读取本机向量模型，仍可搜索关键词。"
                    null
                }
            } else {
                embedding = null
                null
            }
            index = withContext(Dispatchers.Default) { PersonalMemoryIndex(records, expirations, today, model) }
        } finally {
            indexing = false
        }
    }

    LaunchedEffect(request, index) {
        val current = index
        hits = if (request.isBlank() || current == null) emptyList()
        else withContext(Dispatchers.Default) { current.search(request) }
    }

    Panel {
        SectionTitle("本机记忆检索")
        OutlinedTextField(input, { input = it; request = "" }, Modifier.fillMaxWidth(),
            label = { Text("关键词或想找的内容") }, singleLine = true)
        Button(enabled = input.isNotBlank() && !indexing, onClick = { request = input.trim() }) { Text("查找记忆") }
        if (installed) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("语义匹配", Modifier.weight(1f))
                Switch(checked = semantic, onCheckedChange = {
                    semantic = it
                    store.setSemanticSearchEnabled(it)
                })
            }
            Hint("模型版本 · $PERSONAL_EMBEDDING_VERSION")
        } else {
            OutlinedButton(enabled = !downloading, onClick = { confirmDownload = true }) {
                Text(if (downloading) "正在下载中文模型" else "下载语义模型（约 53 MB）")
            }
        }
        if (notice.isNotBlank()) Hint(notice)
        if (indexing) Hint("正在更新本机索引。")
        if (request.isNotBlank() && !indexing) {
            val byId = records.associateBy(PersonalRecord::id)
            val visibleHits = hits.filter { hit ->
                val latest = byId[hit.record.id]
                latest != null && latest == hit.record && availablePersonalMemory(latest, expirations[latest.id], today)
            }
            if (visibleHits.isEmpty()) Hint("暂无匹配的有效记忆。")
            for (hit in visibleHits) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(hit.record.content)
                if (hit.terms.isNotEmpty()) Hint("词项匹配 · ${hit.terms.take(6).joinToString("、")}")
                if (hit.cosine != null) Hint("语义余弦 · ${String.format(Locale.ROOT, "%.2f", hit.cosine)}")
            }
        }
    }

    if (confirmDownload) AlertDialog(
        onDismissRequest = { confirmDownload = false },
        title = { Text("下载中文语义模型") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("从 GitHub 下载约 53 MB 的 EL-CL 中文 GloVe 权重和词表。许可为 MIT。检索与向量计算均在本机处理。")
                TextButton(onClick = {
                    uriHandler.openUri("https://github.com/EL-CL/Chinese-character-embeddings/tree/107c7649c7f78abd1686ac8de53ae347161b6e4f")
                }) { Text("查看模型来源") }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                confirmDownload = false
                downloading = true
                notice = ""
                scope.launch {
                    try {
                        files.download()
                        installed = true
                        semantic = true
                        store.setSemanticSearchEnabled(true)
                        notice = "已校验并安装模型。"
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        notice = error.message ?: "模型下载失败。"
                    } finally {
                        downloading = false
                    }
                }
            }) { Text("同意并下载") }
        },
        dismissButton = { TextButton(onClick = { confirmDownload = false }) { Text("取消") } },
    )
}

@Composable
internal fun PersonalEvidencePane(records: List<PersonalRecord>, store: PersonalModelStore) {
    var enabled by remember { mutableStateOf(store.evidenceSuggestionsEnabled()) }
    var context by remember { mutableStateOf("") }
    var reviewed by remember { mutableStateOf("") }
    val suggestions = remember(enabled, records, reviewed) {
        if (enabled && reviewed.isNotBlank()) personalEvidenceSuggestions(reviewed, records) else emptyList()
    }
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { SectionTitle("下一步候选") }
            Switch(checked = enabled, onCheckedChange = {
                enabled = it
                store.setEvidenceSuggestionsEnabled(it)
                if (!it) {
                    reviewed = ""
                    context = ""
                }
            })
        }
        if (enabled) {
            OutlinedTextField(context, { context = it; reviewed = "" }, Modifier.fillMaxWidth(),
                label = { Text("当前情境") })
            Button(enabled = context.isNotBlank(), onClick = { reviewed = context.trim() }) { Text("查看候选") }
            if (reviewed.isNotBlank() && suggestions.isEmpty()) Hint("没有与当前情境匹配的启用目标。")
            for (suggestion in suggestions) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(suggestion.target.label)
                for (evidence in suggestion.evidence) {
                    Hint("${evidence.record.kind.label} · ${evidence.record.content}")
                    Hint("情境词项 · ${evidence.terms.take(6).joinToString("、")}")
                }
            }
        }
    }
}
