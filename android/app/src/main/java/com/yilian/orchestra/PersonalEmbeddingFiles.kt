package com.yilian.orchestra

import android.content.Context
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val REVISION = "107c7649c7f78abd1686ac8de53ae347161b6e4f"
private const val DOWNLOAD = "https://raw.githubusercontent.com/EL-CL/Chinese-character-embeddings/$REVISION/" +
    "train2_glove_300d_window5_ZH_%E5%AD%97_44Btokens_100ep_vectors.txt"
private const val SHA256 = "0791af9fe480274997b7ff266b38b05186e837930cf23b4a075a0244fd757612"
private const val BYTES = 52_619_936L
private const val DIMENSIONS = 300

internal class PersonalEmbeddingFiles(context: Context) {
    private val directory = File(context.filesDir, "personal-embedding")
    private val weights = File(directory, "glove-zh-$REVISION.txt")

    fun isInstalled(): Boolean = weights.isFile && weights.length() == BYTES

    suspend fun download() = withContext(Dispatchers.IO) {
        if (isInstalled()) return@withContext
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建本机模型目录。")
        val pending = File.createTempFile("glove-", ".download", directory)
        try {
            val connection = URI.create(DOWNLOAD).toURL().openConnection() as HttpsURLConnection
            try {
                connection.connectTimeout = 15_000
                connection.readTimeout = 30_000
                if (connection.responseCode != 200) throw IOException("模型下载失败（${connection.responseCode}）。")
                val digest = MessageDigest.getInstance("SHA-256")
                connection.inputStream.use { input ->
                    pending.outputStream().buffered().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var size = 0L
                        while (true) {
                            ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            size += read
                            if (size > BYTES) throw IOException("模型文件大小与发布记录不一致。")
                            digest.update(buffer, 0, read)
                            output.write(buffer, 0, read)
                        }
                    }
                }
                val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                if (pending.length() != BYTES || actual != SHA256) throw IOException("模型文件校验失败。")
            } finally {
                connection.disconnect()
            }
            if (!pending.renameTo(weights)) throw IOException("无法保存本机模型。")
        } finally {
            pending.delete()
        }
    }

    suspend fun load(): ChineseGlove = withContext(Dispatchers.IO) {
        weights.bufferedReader(Charsets.UTF_8).use { ChineseGlove.read(it, PERSONAL_EMBEDDING_VERSION, DIMENSIONS) }
    }
}
