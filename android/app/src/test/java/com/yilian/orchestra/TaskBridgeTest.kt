package com.yilian.orchestra

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskBridgeTest {
    @Test fun acceptsBlendNamesWithoutPathsAndKeepsUnknownSize() {
        assertEquals(BlendClue("场景.BLEND", null), blendClue("场景.BLEND", null))
        assertEquals(BlendClue("场景.blend", 2048), blendClue("场景.blend", 2048))
        assertNull(blendClue("C:\\scenes\\scene.blend", null))
        assertNull(blendClue("scenes/scene.blend", null))
        assertNull(blendClue("scene.blend.zip", null))
    }

    @Test fun approvesOnlyAFrameFromBlendersSupportedRange() {
        assertEquals(0, taskBridgeFrame("0"))
        assertEquals(1048574, taskBridgeFrame("1048574"))
        assertNull(taskBridgeFrame("1048575"))
        assertNull(taskBridgeFrame(""))
        assertNull(taskBridgeFrame("-1"))
    }

    @Test fun theSelectedSourceMatchesTheTaskNameAndAnyKnownSize() {
        assertTrue(matchesBridgeSource(BlendClue("场景.BLEND", 2048), "场景.blend", 2048))
        assertTrue(matchesBridgeSource(BlendClue("场景.blend", null), "场景.blend", 2048))
        assertFalse(matchesBridgeSource(BlendClue("场景.blend", 1024), "场景.blend", 2048))
        assertFalse(matchesBridgeSource(BlendClue("另一场景.blend", 2048), "场景.blend", 2048))
    }

    @Test fun cancellationStopsAtAcknowledgementAndUnknownIsNotVerified() {
        assertTrue(BridgeStatus.DISPATCHED.canCancel)
        assertFalse(BridgeStatus.ACKNOWLEDGED.canCancel)
        assertFalse(BridgeStatus.UNKNOWN.canCancel)
        assertFalse(BridgeStatus.UNKNOWN.canDownload)
        assertTrue(BridgeStatus.VERIFIED.canDownload)
    }
}
