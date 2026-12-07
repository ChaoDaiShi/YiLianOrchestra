package com.yilian.orchestra

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val SampleRate = 16_000
internal const val SenseVoiceRecordingSeconds = 30

internal fun toSenseVoiceSamples(pcm: ShortArray, length: Int): FloatArray =
    FloatArray(length) { index -> pcm[index] / 32768f }

@SuppressLint("MissingPermission")
internal suspend fun recordSenseVoice(stop: AtomicBoolean): FloatArray = withContext(Dispatchers.IO) {
    val channel = AudioFormat.CHANNEL_IN_MONO
    val format = AudioFormat.ENCODING_PCM_16BIT
    val minimum = AudioRecord.getMinBufferSize(SampleRate, channel, format)
    check(minimum > 0) { "设备无法以 16 kHz 录音。" }
    val pcm = ShortArray(SampleRate * SenseVoiceRecordingSeconds)
    val chunk = SampleRate / 10
    val input = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SampleRate, channel, format,
        maxOf(minimum, chunk * Short.SIZE_BYTES))
    var length = 0
    try {
        check(input.state == AudioRecord.STATE_INITIALIZED) { "无法打开麦克风。" }
        input.startRecording()
        check(input.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "麦克风未开始录音。" }
        while (!stop.get() && length < pcm.size) {
            currentCoroutineContext().ensureActive()
            val count = input.read(pcm, length, minOf(chunk, pcm.size - length), AudioRecord.READ_BLOCKING)
            check(count >= 0) { "麦克风读取失败。" }
            length += count
        }
    } finally {
        try {
            if (input.recordingState == AudioRecord.RECORDSTATE_RECORDING) input.stop()
        } finally {
            input.release()
        }
    }
    toSenseVoiceSamples(pcm, length)
}

internal class SenseVoice(private val directory: File) {
    fun isInstalled(): Boolean = files.all { part -> File(directory, part.name).length() == part.size }

    suspend fun install(progress: suspend (Int) -> Unit) = withContext(Dispatchers.IO) {
        installation.withLock {
            directory.mkdirs()
            val total = files.sumOf { it.size }
            var saved = 0L
            var previous = -1
            suspend fun report(bytes: Long) {
                val percent = (bytes * 100 / total).toInt()
                if (percent != previous) {
                    previous = percent
                    progress(percent)
                }
            }
            for (part in files) {
                val target = File(directory, part.name)
                if (target.length() != part.size) {
                    download(part, target) { count -> report(saved + count) }
                }
                saved += part.size
                report(saved)
            }
        }
    }

    suspend fun transcribe(samples: FloatArray): String = withContext(Dispatchers.Default) {
        val recognizer = OfflineRecognizer(config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SampleRate),
            modelConfig = OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = File(directory, "model.int8.onnx").path,
                    language = "auto",
                    useInverseTextNormalization = true,
                ),
                tokens = File(directory, "tokens.txt").path,
                numThreads = 2,
                provider = "cpu",
            ),
        ))
        try {
            val stream = recognizer.createStream()
            try {
                stream.acceptWaveform(samples, SampleRate)
                recognizer.decode(stream)
                recognizer.getResult(stream).text.trim()
            } finally {
                stream.release()
            }
        } finally {
            recognizer.release()
        }
    }

    private suspend fun download(part: ModelPart, target: File, progress: suspend (Long) -> Unit) {
        val partial = File.createTempFile(part.name, ".download", directory)
        val connection = URL(Source + part.name).openConnection() as HttpURLConnection
        connection.connectTimeout = 20_000
        connection.readTimeout = 30_000
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            connection.inputStream.use { source ->
                partial.outputStream().buffered().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = source.read(buffer)
                        if (count < 0) break
                        written += count
                        check(written <= part.size) { "模型文件大小不符，请重新下载。" }
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        progress(written)
                    }
                }
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            check(written == part.size && sha == part.sha256) { "模型校验失败，请重新下载。" }
            Files.move(partial.toPath(), target.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            connection.disconnect()
            partial.delete()
        }
    }

    private data class ModelPart(val name: String, val size: Long, val sha256: String)

    private companion object {
        val installation = Mutex()
        const val Source = "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/" +
            "resolve/2365baeacb507f821a0c8120fcee3d484dba7a07/"
        val files = listOf(
            ModelPart("tokens.txt", 315_894, "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"),
            ModelPart("model.int8.onnx", 239_233_841, "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"),
        )
    }
}
