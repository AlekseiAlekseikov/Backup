package com.timhss.capyenergy.carplay

import org.junit.Assert.assertEquals
import org.junit.Test

class CarplayContractTest {
    @Test
    fun activePlaybackHasNoBlindPeriodicReattachButKeepsBoundedAndHealthGatedRecovery() {
        assertEquals(listOf(600L, 1_800L), CarplayContract.REFRESH_DELAYS_MS.toList())
        assertEquals(0L, CarplayContract.HEARTBEAT_MS)
        assertEquals(5_000L, CarplayContract.CONNECT_TIMEOUT_MS)
        assertEquals(5_000L, CarplayContract.RPC_TIMEOUT_MS)
        assertEquals(2_000L, CarplayContract.FRAME_WATCHDOG_INTERVAL_MS)
        assertEquals(listOf(1_000L, 2_000L, 5_000L, 10_000L, 30_000L), CarplayContract.RECONNECT_DELAYS_MS.toList())
    }
}
