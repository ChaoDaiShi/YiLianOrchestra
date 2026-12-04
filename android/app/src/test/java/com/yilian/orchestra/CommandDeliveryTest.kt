package com.yilian.orchestra

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class CommandDeliveryTest {
    @Test
    fun networkFailureLeavesTheCommandPending() = runBlocking {
        assertEquals(Delivery.Deferred, deliverPending<String> { throw IOException("offline") })
    }

    @Test
    fun anUncertainServerOutcomeLeavesTheCommandPending() = runBlocking {
        assertEquals(Delivery.Deferred, deliverPending<String> { throw ApiException(503, "unavailable") })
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
