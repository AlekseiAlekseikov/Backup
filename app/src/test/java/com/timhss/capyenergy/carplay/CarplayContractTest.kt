package com.timhss.capyenergy.carplay

import org.junit.Assert.assertEquals
import org.junit.Test

class CarplayContractTest {
    @Test
    fun activePlaybackHasNoBlindPeriodicReattachButKeepsBoundedStartupRepairs() {
        assertEquals(listOf(600L, 1_800L), CarplayContract.REFRESH_DELAYS_MS.toList())
        assertEquals(0L, CarplayContract.HEARTBEAT_MS)
    }
}
