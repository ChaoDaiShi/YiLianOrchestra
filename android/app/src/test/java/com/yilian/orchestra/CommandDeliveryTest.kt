package com.yilian.orchestra

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CommandDeliveryTest {
    @Test
    fun networkFailureLeavesTheCommandPending() = runBlocking {
        assertEquals(Delivery.Deferred, deliverPending<String> { throw IOException("offline") })
    }

    @Test
    fun anExpiredSessionIsReportedSeparatelyFromAnOfflineCommand() {
        assertThrows(SessionExpired::class.java) {
            runBlocking { deliverPending<String> { throw SessionExpired() } }
        }
    }

    @Test
    fun anUncertainServerOutcomeLeavesTheCommandPending() = runBlocking {
        assertEquals(Delivery.Deferred, deliverPending<String> { throw ApiException(503, "unavailable") })
    }

    @Test
    fun aRevokedTaskBridgeDeviceIsRejectedAndNotRetried() = runBlocking {
        assertEquals(Delivery.Rejected(404, "找不到可用的 Windows 设备"),
            deliverPending<String> { throw ApiException(404, "找不到可用的 Windows 设备") })
    }

    @Test
    fun staleRevisionRequiresUserReview() = runBlocking {
        assertEquals(Delivery.Rejected(409, "stale"), deliverPending<String> { throw ApiException(409, "stale") })
    }

    @Test
    fun acceptedResultIsAvailableForTheLocalTransaction() = runBlocking {
        assertEquals(Delivery.Applied("snapshot"), deliverPending { "snapshot" })
    }
}
