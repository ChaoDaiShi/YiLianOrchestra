package com.yilian.orchestra

import java.time.OffsetDateTime
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivateTimeTest {
    private fun window(start: String, end: String) =
        TimeWindow(OffsetDateTime.parse(start), OffsetDateTime.parse(end))

    private val candidate = window("2026-12-05T12:00:00+08:00", "2026-12-05T13:00:00+08:00")

    @Test
    fun overlappingInstantsAreUnavailableAcrossTimeZones() {
        val busy = window("2026-12-05T04:30:00Z", "2026-12-05T06:00:00Z")
        assertFalse(isLocallyAvailable(candidate, busy))
    }

    @Test
    fun adjacentTimeSlotsAreAvailable() {
        val busy = window("2026-12-05T11:00:00+08:00", "2026-12-05T12:00:00+08:00")
        assertTrue(isLocallyAvailable(candidate, busy))
    }

    @Test
    fun emptyLocalWindowDoesNotConflict() {
        assertTrue(isLocallyAvailable(candidate, null))
    }
}
