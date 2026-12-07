package com.yilian.orchestra

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenAssistTest {
    @Test fun recognizedTextAppendsToAnExistingDraft() {
        assertEquals("已有文字\n新的截图文字", appendScreenDraft("已有文字", "新的截图文字"))
        assertEquals("新的截图文字", appendScreenDraft("", "新的截图文字"))
        assertEquals("已有文字", appendScreenDraft("已有文字", " "))
    }

    @Test fun oversizedImagesKeepAspectRatioAndFitDecodeLimit() {
        assertEquals(1080 to 2400, screenDecodeSize(1080, 2400))
        val (width, height) = screenDecodeSize(2400, 12000)
        assertEquals(4096, height)
        assertTrue(width in 818..820)
    }
}
