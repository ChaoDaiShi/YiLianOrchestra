package com.yilian.orchestra

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.Text as MlText
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

internal data class ScreenImageSelection(val uri: Uri?, val id: String = UUID.randomUUID().toString())

@Suppress("DEPRECATION")
internal fun screenImageFromShare(intent: Intent): ScreenImageSelection {
    val stream = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
    else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
    val uri = stream ?: intent.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
    return ScreenImageSelection(uri?.takeIf { it.scheme == "content" })
}

internal fun appendScreenDraft(current: String, scanned: String): String = when {
    scanned.isBlank() -> current
    current.isBlank() -> scanned
    else -> "$current\n$scanned"
}

internal fun screenDecodeSize(width: Int, height: Int): Pair<Int, Int> {
    require(width > 0 && height > 0)
    val ratio = minOf(1.0, 4096.0 / maxOf(width, height), sqrt(12_000_000.0 / width / height))
    return (width * ratio).toInt().coerceAtLeast(1) to (height * ratio).toInt().coerceAtLeast(1)
}

internal suspend fun loadScreenPreview(context: Context, uri: Uri): Bitmap = withContext(Dispatchers.IO) {
    if (Build.VERSION.SDK_INT >= 28) {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val (width, height) = screenDecodeSize(info.size.width, info.size.height)
            decoder.setTargetSize(width, height)
        }
    } else loadLegacyScreenPreview(context, uri)
}

private fun loadLegacyScreenPreview(context: Context, uri: Uri): Bitmap {
    val resolver = context.contentResolver
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("系统无法解码此图片。")
    val (width, height) = screenDecodeSize(bounds.outWidth, bounds.outHeight)
    val options = BitmapFactory.Options().apply { inSampleSize = 1 }
    while (bounds.outWidth / options.inSampleSize > width || bounds.outHeight / options.inSampleSize > height) {
        options.inSampleSize *= 2
    }
    val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        ?: throw IOException("系统无法解码此图片。")
    val orientation = try {
        resolver.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }
    } catch (_: IOException) {
        null
    }
    val transform = Matrix().apply {
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> setScale(1f, -1f)
            ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(270f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { setRotate(90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { setRotate(270f); postScale(-1f, 1f) }
        }
    }
    return if (transform.isIdentity) bitmap
    else Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, transform, true)
}

internal suspend fun recognizeScreenText(bitmap: Bitmap): String = recognizeText(bitmap).text

internal suspend fun recognizeDailyLayout(bitmap: Bitmap): Pair<String, List<List<String>>> {
    val recognized = recognizeText(bitmap)
    val positioned = recognized.textBlocks.flatMap { block ->
        block.lines.mapNotNull { line -> line.boundingBox?.let { rect -> line.text to rect } }
    }.sortedBy { it.second.centerY() }
    val rows = mutableListOf<MutableList<Pair<String, android.graphics.Rect>>>()
    for (line in positioned) {
        val anchor = rows.lastOrNull()?.firstOrNull()?.second
        if (anchor != null && kotlin.math.abs(anchor.centerY() - line.second.centerY()) <= minOf(anchor.height(), line.second.height()) / 2) {
            rows.last() += line
        } else rows += mutableListOf(line)
    }
    return recognized.text to rows.map { row -> row.sortedBy { it.second.left }.map { it.first } }
}

private suspend fun recognizeText(bitmap: Bitmap): MlText = suspendCancellableCoroutine { continuation ->
    val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    try {
        recognizer.process(InputImage.fromBitmap(bitmap, 0)).addOnCompleteListener { task ->
            recognizer.close()
            if (!continuation.isActive) return@addOnCompleteListener
            if (task.isSuccessful) continuation.resume(task.result)
            else continuation.resumeWithException(task.exception ?: IOException("本机文字识别未完成。"))
        }
    } catch (error: Exception) {
        recognizer.close()
        continuation.resumeWithException(error)
    }
}
