package com.yilian.orchestra

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Xml
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.time.LocalDate
import java.time.LocalTime
import java.util.zip.ZipInputStream
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser

internal data class DailyDocument(
    val name: String, val format: String, val text: String, val table: List<List<String>>? = null,
    val mustReviewLayout: Boolean = false,
)

internal fun dailyShareUris(intent: Intent): List<Uri> {
    val single = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
    val multiple = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
    val clip = intent.clipData?.let { data -> List(data.itemCount) { data.getItemAt(it).uri }.filterNotNull() }.orEmpty()
    return if (intent.action == Intent.ACTION_SEND_MULTIPLE) (multiple.orEmpty() + clip).distinct().take(12)
        else (listOfNotNull(single) + clip).distinct().take(1)
}

internal fun Context.dailyDocumentName(uri: Uri): String =
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }?.take(180) ?: "系统分享的文件"

internal suspend fun readDailyDocument(context: Context, uri: Uri): DailyDocument = withContext(Dispatchers.IO) {
    require(uri.scheme == "content") { "请通过 Android 文件选择器或系统分享提供文件。" }
    val name = context.dailyDocumentName(uri)
    val mime = context.contentResolver.getType(uri).orEmpty().lowercase()
    val ext = name.substringAfterLast('.', "").lowercase()
    val data = requireNotNull(context.contentResolver.openInputStream(uri)) { "无法读取此文件，请重新选择。" }
        .use { it.readLimited(12 * 1024 * 1024) }
    when {
        mime.startsWith("image/") || ext in setOf("png","jpg","jpeg","webp") -> {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            require(bounds.outWidth > 0 && bounds.outHeight > 0) { "图片内容无法读取。" }
            val options = BitmapFactory.Options().apply {
                while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize.coerceAtLeast(1) > 2800) {
                    inSampleSize = inSampleSize.coerceAtLeast(1) * 2
                }
            }
            val bitmap = checkNotNull(BitmapFactory.decodeByteArray(data, 0, data.size, options)) { "图片内容无法读取。" }
            try {
                val result = recognizeDailyLayout(bitmap)
                DailyDocument(name, "IMAGE", result.first, result.second, mustReviewLayout = true)
            } finally { bitmap.recycle() }
        }
        ext == "pdf" || mime == "application/pdf" -> DailyDocument(name, "PDF", extractPdf(context, data), mustReviewLayout = true)
        ext == "xlsx" || mime == "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> {
            val table = readWorkbook(data)
            DailyDocument(name, "XLSX", table.toCsv(), table)
        }
        ext == "ics" || mime == "text/calendar" -> DailyDocument(name, "ICS", utf8(data))
        ext == "csv" || mime in setOf("text/csv", "application/csv") -> DailyDocument(name, "CSV", utf8(data))
        ext == "json" || mime == "application/json" -> DailyDocument(name, "BACKUP", utf8(data))
        ext == "txt" || mime == "text/plain" -> DailyDocument(name, "TEXT", utf8(data))
        else -> error("支持 TXT、CSV、XLSX、PDF、ICS、万象序备份和常用图片。请核对文件类型。")
    }
}

internal fun List<List<String>>.toCsv() = joinToString("\n") { row ->
    row.joinToString(",") { '"' + it.replace("\"","\"\"") + '"' }
}

private fun InputStream.readLimited(limit: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        require(output.size() + count <= limit) { "文件或表格解压后超过本次导入大小限制。" }
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}

private fun utf8(bytes: ByteArray): String =
    Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")

private fun xml(bytes: ByteArray) = Xml.newPullParser().apply {
    setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
    setInput(bytes.inputStream(), "UTF-8")
}

private fun XmlPullParser.events(action: (XmlPullParser) -> Unit) {
    while (eventType != XmlPullParser.END_DOCUMENT) {
        require(eventType != XmlPullParser.DOCDECL) { "不支持具有文档类型声明的工作簿。" }
        action(this)
        next()
    }
}

private fun readWorkbook(data: ByteArray): List<List<String>> {
    val entries = mutableMapOf<String, ByteArray>()
    ZipInputStream(data.inputStream()).use { zip ->
        var files = 0
        var totalBytes = 0
        while (true) {
            val part = zip.nextEntry ?: break
            require(++files <= 256) { "工作簿包含过多部件。" }
            val bytes = zip.readLimited(12 * 1024 * 1024 - totalBytes)
            totalBytes += bytes.size
            if (part.name in setOf("xl/workbook.xml", "xl/_rels/workbook.xml.rels", "xl/sharedStrings.xml") ||
                part.name.matches(Regex("xl/worksheets/[^/]+\\.xml"))) entries[part.name] = bytes
        }
    }
    val workbook = requireNotNull(entries["xl/workbook.xml"]) { "文件不是可读取的 XLSX 工作簿。" }
    val rels = requireNotNull(entries["xl/_rels/workbook.xml.rels"])
    var sheetId: String? = null
    var origin = LocalDate.of(1899, 12, 30)
    xml(workbook).events { p ->
        if (p.eventType == XmlPullParser.START_TAG && p.name == "sheet" && sheetId == null) {
            sheetId = p.getAttributeValue("http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id")
        }
        if (p.eventType == XmlPullParser.START_TAG && p.name == "workbookPr" && p.getAttributeValue(null,"date1904") in setOf("1","true"))
            origin = LocalDate.of(1904, 1, 1)
    }
    var target: String? = null
    xml(rels).events { p ->
        if (p.eventType == XmlPullParser.START_TAG && p.name == "Relationship" && p.getAttributeValue(null,"Id") == sheetId)
            target = p.getAttributeValue(null, "Target")
    }
    val path = checkNotNull(target) { "找不到首个工作表。" }.let { if (it.startsWith('/')) it.removePrefix("/") else "xl/$it" }
    val sheet = requireNotNull(entries[path]) { "工作表不可读取。" }
    val strings = mutableListOf<String>()
    entries["xl/sharedStrings.xml"]?.let { bytes ->
        val text = StringBuilder()
        xml(bytes).events { p ->
            if (p.eventType == XmlPullParser.START_TAG && p.name == "si") text.clear()
            if (p.eventType == XmlPullParser.START_TAG && p.name == "t") text.append(p.nextText())
            if (p.eventType == XmlPullParser.END_TAG && p.name == "si") strings += text.toString()
        }
    }
    val rows = mutableListOf<List<String>>()
    val cells = mutableListOf<String>()
    var index = 0
    var type: String? = null
    var value = ""
    xml(sheet).events { p ->
        when (p.eventType) {
            XmlPullParser.START_TAG -> when (p.name) {
                "row" -> cells.clear()
                "c" -> {
                    val letters = p.getAttributeValue(null,"r")?.takeWhile(Char::isLetter).orEmpty()
                    index = if (letters.isEmpty()) cells.size else letters.fold(0) { col, ch -> col * 26 + (ch - 'A' + 1) } - 1
                    require(index in 0..127) { "仅支持 128 列以内的工作表。" }
                    type = p.getAttributeValue(null,"t")
                    value = ""
                }
                "v", "t" -> value += p.nextText()
            }
            XmlPullParser.END_TAG -> when (p.name) {
                "c" -> {
                    while (cells.size <= index) cells += ""
                    val number = if (type == null || type == "n") value.toDoubleOrNull() else null
                    val column = rows.firstOrNull()?.getOrNull(index).orEmpty()
                    cells[index] = when {
                        type == "s" -> strings.getOrNull(value.toIntOrNull() ?: -1) ?: error("工作簿共享字符串缺失。")
                        number != null && number in 1.0..100_000.0 && column in setOf("日期","上课日期","开始日期","结束日期") ->
                            origin.plusDays(number.toLong()).toString()
                        number != null && number in 0.0..<1.0 && column in setOf("开始","结束","开始时间","结束时间") ->
                            LocalTime.ofSecondOfDay((number * 86400).roundToLong().coerceAtMost(86399)).toString()
                        else -> value
                    }
                }
                "row" -> if (cells.any(String::isNotBlank)) {
                    require(rows.size < 401) { "最多读取 400 行安排。" }
                    rows += cells.toList()
                }
            }
        }
    }
    require(rows.isNotEmpty()) { "第一张工作表没有可读取内容。" }
    return rows
}

private suspend fun extractPdf(context: Context, data: ByteArray): String {
    val file = File.createTempFile("daily-", ".pdf", context.cacheDir)
    try {
        file.writeBytes(data)
        val handle = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = try { PdfRenderer(handle) } catch (error: Exception) { handle.close(); throw error }
        renderer.use { pdf ->
            require(pdf.pageCount in 1..12) { "请分段导入，每份 PDF 最多 12 页。" }
            val pages = mutableListOf<String>()
            repeat(pdf.pageCount) { index ->
                pdf.openPage(index).use { page ->
                    val text = if (Build.VERSION.SDK_INT >= 35) page.textContents.joinToString("\n") { it.text } else ""
                    if (text.isNotBlank()) pages += text else {
                        val width = (page.width * 2).coerceIn(1,1600)
                        val height = (page.height.toLong() * width / page.width).coerceIn(1,2400).toInt()
                        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        try {
                            bitmap.eraseColor(android.graphics.Color.WHITE)
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            pages += recognizeDailyLayout(bitmap).first
                        } finally { bitmap.recycle() }
                    }
                }
            }
            return pages.joinToString("\n\n")
        }
    } finally { file.delete() }
}
