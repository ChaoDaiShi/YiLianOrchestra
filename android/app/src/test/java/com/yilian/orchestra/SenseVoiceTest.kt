package com.yilian.orchestra

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class SenseVoiceTest {
    @Test
    fun convertsOnlyRecordedPcmToNormalizedSamples() {
        val pcm = shortArrayOf(Short.MIN_VALUE, -16384, 0, 16384, Short.MAX_VALUE, 42)
        val expected = floatArrayOf(-1f, -0.5f, 0f, 0.5f, 32767f / 32768f)
        assertArrayEquals(expected, toSenseVoiceSamples(pcm, 5), 0f)
    }
}
