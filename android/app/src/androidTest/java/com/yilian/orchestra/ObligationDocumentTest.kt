package com.yilian.orchestra

import android.content.ContentValues
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.time.ZoneId
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ObligationDocumentTest {
    @Test fun importsWordBodyAndAttendanceTableFromAContentUri() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resolver = context.contentResolver
        val mime = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "履约附件-${UUID.randomUUID()}.docx")
            put(MediaStore.Downloads.MIME_TYPE, mime)
        }))
        try {
            val packageBytes = ByteArrayOutputStream()
            ZipOutputStream(packageBytes).use { zip ->
                fun part(name: String, contents: String) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(contents.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
                part("[Content_Types].xml", """
                    <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                      <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                      <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
                    </Types>
                """.trimIndent())
                part("_rels/.rels", """
                    <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                      <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
                    </Relationships>
                """.trimIndent())
                fun row(vararg values: String) = values.joinToString("", "<w:tr>", "</w:tr>") {
                    "<w:tc><w:p><w:r><w:t>$it</w:t></w:r></w:p></w:tc>"
                }
                part("word/document.xml", """
                    <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                      <w:body>
                        <w:p><w:r><w:t>请提交</w:t></w:r><w:r><w:t>测量实验报告</w:t></w:r></w:p>
                        <w:tbl>
                          ${row("编号", "班次", "日期", "开始", "结束", "地点")}
                          ${row("D1", "实验室值班", "2027-03-11", "22:00", "06:00", "东门")}
                        </w:tbl>
                        <w:p><w:r><w:t>签收单</w:t><w:tab/><w:t>校内交接</w:t></w:r></w:p>
                      </w:body>
                    </w:document>
                """.trimIndent())
            }
            checkNotNull(resolver.openOutputStream(uri)).use { it.write(packageBytes.toByteArray()) }
            val document = readDailyDocument(context, uri)
            assertEquals("DOCX", document.format)
            assertTrue(document.mustReviewLayout)
            assertEquals(listOf(
                "请提交测量实验报告",
                "编号 | 班次 | 日期 | 开始 | 结束 | 地点",
                "D1 | 实验室值班 | 2027-03-11 | 22:00 | 06:00 | 东门",
                "签收单\t校内交接",
            ), document.text.lines())
            val schedule = DailyScheduleImport.table(checkNotNull(document.table), ZoneId.of("Asia/Shanghai")).single()
            assertEquals("实验室值班", schedule.title)
            assertEquals("东门", schedule.location)
            assertEquals("2027-03-12T06:00+08:00", schedule.endsAt.toString())
        } finally {
            resolver.delete(uri, null, null)
        }
    }
}
