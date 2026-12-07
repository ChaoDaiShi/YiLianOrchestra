package com.yilian.orchestra

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private const val DRAFT_LIMIT = 1500
private const val GOAL_LIMIT = 160
private data class MirrorSuggestion(val label: String, val text: String)
private data class MirrorFeedbackSource(val responseId: String, val partition: String)
private data class MirrorResult(val suggestions: List<MirrorSuggestion>, val message: String?, val feedback: MirrorFeedbackSource?)

@Composable
internal fun SocialMirrorPane(sharedDraft: String?, consumeDraft: () -> Unit) {
    val context = LocalContext.current
    val settings = remember(context) { context.getSharedPreferences("socialmirror", Context.MODE_PRIVATE) }
    val sync = remember(context) { OrchestraSync.get(context) }
    val api = sync.remote
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(settings.getBoolean("enabled", false)) }
    var goal by remember { mutableStateOf(settings.getString("goal", "").orEmpty()) }
    var draft by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<MirrorResult?>(null) }
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }

    fun edit(text: String) {
        draft = text
        result = null
        notice = ""
    }

    fun copy(label: String, text: String) {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, text))
        notice = "已复制「$label」。"
    }

    fun requestSuggestions() {
        confirm = false
        busy = true
        result = null
        notice = ""
        val actor = sync.sessions.load()
        scope.launch {
            try {
                val response = api.socialMirrorSuggestions(draft, goal.trim(), actor)
                val suggestions = response.getJSONArray("suggestions")
                val rows = List(suggestions.length()) { index ->
                    val suggestion = suggestions.getJSONObject(index)
                    val label = if (suggestion.getString("style") == "clear_firm") "清晰坚定" else "协作沟通"
                    MirrorSuggestion(label, suggestion.getString("text"))
                }
                val feedback = if (response.optString("status") == "available" && rows.isNotEmpty()) {
                    MirrorFeedbackSource(UUID.randomUUID().toString(), microRipplePartition(BuildConfig.API_URL, actor?.userId))
                } else null
                result = MirrorResult(rows, if (response.isNull("message")) null else response.getString("message"), feedback)
            } catch (error: CancellationException) {
                throw error
            } catch (error: AccountAccessError) {
                notice = error.message.orEmpty()
            } catch (_: Exception) {
                notice = "暂时无法取得建议。你仍可编辑或复制原文。"
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(sharedDraft) {
        if (sharedDraft != null) {
            edit(sharedDraft)
            consumeDraft()
        }
    }

    LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Panel {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("启用言涟建议", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Switch(checked = enabled, enabled = !busy, onCheckedChange = {
                        enabled = it
                        settings.edit().putBoolean("enabled", it).apply()
                    })
                }
                OutlinedTextField(
                    goal, { input ->
                        goal = input.take(GOAL_LIMIT)
                        settings.edit().putString("goal", goal).apply()
                    }, Modifier.fillMaxWidth(),
                    label = { Text("希望改善什么") },
                    minLines = 2, enabled = !busy,
                )
                Hint("开关和改善目标保存在本机。每次生成建议前会单独确认。")
            }
        }
        item {
            Panel {
                SectionTitle("当前草稿")
                OutlinedTextField(
                    draft, ::edit, Modifier.fillMaxWidth(), label = { Text("原文") }, minLines = 4, enabled = !busy,
                    isError = draft.codePointCount(0, draft.length) > DRAFT_LIMIT,
                    supportingText = {
                        if (draft.codePointCount(0, draft.length) > DRAFT_LIMIT) Text("请将草稿缩短至 1500 字以内。")
                    },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SpeechDraftButton(enabled = !busy, recognized = { speech ->
                        edit(if (draft.isBlank()) speech else "$draft\n$speech")
                    }, failure = { notice = it })
                    TextButton(enabled = draft.isNotBlank(), onClick = { copy("原文", draft) }) { Text("复制原文") }
                }
                Button(
                    enabled = enabled && !busy && draft.isNotBlank() && goal.isNotBlank() &&
                        draft.codePointCount(0, draft.length) <= DRAFT_LIMIT,
                    onClick = { confirm = true },
                ) { Text(if (busy) "正在生成" else "生成建议") }
                if (notice.isNotBlank()) Hint(notice)
                result?.message?.let { Hint(it) }
            }
        }
        result?.suggestions?.forEach { suggestion ->
            item {
                Panel {
                    SectionTitle(suggestion.label)
                    SelectionContainer { Text(suggestion.text) }
                    TextButton(onClick = { copy(suggestion.label, suggestion.text) }) { Text("复制${suggestion.label}") }
                }
            }
        }
        if (enabled) result?.feedback?.let { feedback ->
            item { MicroRippleSocialFeedback(feedback.responseId, feedback.partition) }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("允许本次使用 DeepSeek") },
        text = { Text("将当前草稿和改善目标发送给 DeepSeek，以生成清晰坚定与协作沟通两种写法。") },
        confirmButton = { TextButton(onClick = ::requestSuggestions) { Text("允许并生成") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("返回") } },
    )
}
