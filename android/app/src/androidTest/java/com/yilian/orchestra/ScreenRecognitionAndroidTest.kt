package com.yilian.orchestra

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenRecognitionAndroidTest {
    @Test fun recognizesSourceEvidenceAndSupportsReviewedTaskIntake() = runBlocking {
        val bitmap = Bitmap.createBitmap(1200, 380, Bitmap.Config.ARGB_8888)
        val taskText = "请提交会议纪要"
        val subject = "会议纪要"
        val review = try {
            Canvas(bitmap).apply {
                drawColor(Color.WHITE)
                val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 62f
                    typeface = Typeface.create("sans-serif", Typeface.BOLD)
                }
                drawText("Meeting notes", 48f, 92f, textPaint)
                drawText(taskText, 124f, 270f, textPaint)
            }
            withTimeout(30_000) { recognizeScreenReview(bitmap) }
        } finally {
            bitmap.recycle()
        }
        val diagnostic = "Synthetic OCR text=[${review.text}] lines=${review.lines} clues=${review.clues}"
        val headingLine = review.lines.firstOrNull { it.text.contains("Meeting notes", ignoreCase = true) }
        assertNotNull(diagnostic, headingLine)
        val taskLine = review.lines.firstOrNull { it.text.filterNot(Char::isWhitespace).contains(subject) }
        assertNotNull(diagnostic, taskLine)
        val headingBounds = checkNotNull(headingLine).bounds
        val originalEvidence = checkNotNull(taskLine)
        val taskBounds = originalEvidence.bounds
        assertTrue(diagnostic, taskBounds.top > headingBounds.bottom)
        assertTrue(diagnostic, taskBounds.left > headingBounds.left)
        assertTrue(diagnostic, taskBounds.right <= 1200)

        // An explicit user edit goes through the existing inbox parser. OCR evidence stays intact.
        val reviewedTask = PersonalTaskIngestion.extract(taskText, sourceTime = null)
        assertEquals("CREATE", reviewedTask.action)
        assertEquals(subject, reviewedTask.title)
        assertTrue(diagnostic, review.passages.any { it.contains(originalEvidence.text) })
    }
}
