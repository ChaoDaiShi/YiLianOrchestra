package com.yilian.orchestra

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class SpeechPhase { READY, DOWNLOADING, RECORDING, TRANSCRIBING }

@Composable
internal fun SpeechDraftButton(enabled: Boolean, recognized: (String) -> Unit, failure: (String) -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val speech = remember(context) { SenseVoice(File(context.noBackupFilesDir, "sensevoice/2024-07-17-int8")) }
    val scope = rememberCoroutineScope()
    val onRecognized by rememberUpdatedState(recognized)
    var visible by remember { mutableStateOf(false) }
    var installed by remember { mutableStateOf(speech.isInstalled()) }
    var phase by remember { mutableStateOf(SpeechPhase.READY) }
    var progress by remember { mutableIntStateOf(0) }
    var problem by remember { mutableStateOf("") }
    var operation by remember { mutableStateOf<Job?>(null) }
    var stop by remember { mutableStateOf<AtomicBoolean?>(null) }

    fun dismiss() {
        stop?.set(true)
        operation?.cancel()
        visible = false
    }

    fun download() {
        progress = 0
        problem = ""
        phase = SpeechPhase.DOWNLOADING
        operation = scope.launch {
            try {
                speech.install { percent -> withContext(Dispatchers.Main) { progress = percent } }
                installed = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                problem = "无法安装 SenseVoice 模型。请检查网络和存储空间后重试。"
            } finally {
                phase = SpeechPhase.READY
                operation = null
            }
        }
    }

    fun startRecording() {
        problem = ""
        val finish = AtomicBoolean()
        stop = finish
        phase = SpeechPhase.RECORDING
        operation = scope.launch {
            try {
                val samples = recordSenseVoice(finish)
                if (samples.isEmpty()) {
                    problem = "没有录到语音，请重新录音。"
                    return@launch
                }
                phase = SpeechPhase.TRANSCRIBING
                val result = speech.transcribe(samples)
                if (result.isBlank()) {
                    problem = "没有识别到文字，请重新录音。"
                } else {
                    visible = false
                    onRecognized(result)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: LinkageError) {
                problem = "此设备无法启动 SenseVoice，可选择系统语音。"
            } catch (error: Exception) {
                problem = if (phase == SpeechPhase.RECORDING) "无法录音，请检查麦克风权限或占用状态。"
                    else "SenseVoice 无法完成这段语音的转写，请重试。"
            } finally {
                stop = null
                phase = SpeechPhase.READY
                operation = null
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (visible && granted) startRecording()
        else if (visible) problem = "允许麦克风权限后才能使用端侧语音。"
    }
    val system = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { outcome ->
        if (outcome.resultCode == Activity.RESULT_OK) {
            val text = outcome.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!text.isNullOrBlank()) onRecognized(text) else failure("没有识别到内容，可再试一次或手动输入。")
        }
    }

    fun systemSpeech() {
        visible = false
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "识别结果将填入草稿")
        try {
            system.launch(intent)
        } catch (_: ActivityNotFoundException) {
            failure("设备没有可用的语音识别服务。")
        }
    }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && phase == SpeechPhase.RECORDING) dismiss()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            stop?.set(true)
            operation?.cancel()
        }
    }

    TextButton(enabled = enabled && operation == null, onClick = {
        installed = speech.isInstalled()
        problem = ""
        visible = true
    }) { Text("语音") }

    if (visible) AlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text("SenseVoice 端侧语音") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (phase) {
                    SpeechPhase.READY -> Text(if (installed) "开始录音后，识别结果会填入草稿。"
                        else "首次使用需下载约 239 MB 的模型。下载后可离线识别。")
                    SpeechPhase.DOWNLOADING -> {
                        Text("正在下载模型 $progress%")
                        LinearProgressIndicator(progress = { progress / 100f })
                    }
                    SpeechPhase.RECORDING -> Text("正在录音，最长 $SenseVoiceRecordingSeconds 秒。")
                    SpeechPhase.TRANSCRIBING -> Text("正在设备上转写。")
                }
                if (problem.isNotEmpty()) Text(problem, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            when (phase) {
                SpeechPhase.READY -> if (installed) {
                    TextButton(onClick = {
                        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                            startRecording()
                        } else permission.launch(Manifest.permission.RECORD_AUDIO)
                    }) { Text("开始录音") }
                } else TextButton(onClick = ::download) { Text("下载模型") }
                SpeechPhase.RECORDING -> TextButton(onClick = { stop?.set(true) }) { Text("完成录音") }
                SpeechPhase.DOWNLOADING, SpeechPhase.TRANSCRIBING -> Unit
            }
        },
        dismissButton = {
            Row {
                if (phase == SpeechPhase.READY) TextButton(onClick = ::systemSpeech) { Text("系统语音") }
                TextButton(onClick = ::dismiss) { Text(if (phase == SpeechPhase.READY) "关闭" else "取消") }
            }
        },
    )
}
