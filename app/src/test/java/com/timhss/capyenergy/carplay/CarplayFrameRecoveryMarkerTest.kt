package com.timhss.capyenergy.carplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CarplayFrameRecoveryMarkerTest {
    @Test
    fun emitsOneEventForTheFirstFrameAfterRecoveryStarts() {
        val marker = CarplayFrameRecoveryMarker()
        marker.arm("same_surface_refresh", startedAtMs = 100, surfaceGeneration = 7)

        assertNull(marker.onFrame(frameAtMs = 99))
        val resumed = marker.onFrame(frameAtMs = 124)
        assertEquals("same_surface_refresh", resumed?.recovery)
        assertEquals(24L, resumed?.elapsedMs)
        assertEquals(7L, resumed?.surfaceGeneration)
        assertNull(marker.onFrame(frameAtMs = 125))
    }

    @Test
    fun latestEscalationReplacesAnOlderPendingRecovery() {
        val marker = CarplayFrameRecoveryMarker()
        marker.arm("same_surface_refresh", startedAtMs = 100, surfaceGeneration = 3)
        marker.arm("renderer_takeover", startedAtMs = 140, surfaceGeneration = 4)

        assertNull(marker.onFrame(frameAtMs = 139))
        val resumed = marker.onFrame(frameAtMs = 150)
        assertEquals("renderer_takeover", resumed?.recovery)
        assertEquals(10L, resumed?.elapsedMs)
        assertEquals(4L, resumed?.surfaceGeneration)
    }

    @Test
    fun clearDropsPendingRecoveryOnSessionLoss() {
        val marker = CarplayFrameRecoveryMarker()
        marker.arm("binder_rebind", startedAtMs = 100, surfaceGeneration = 2)
        marker.clear()

        assertNull(marker.onFrame(frameAtMs = 500))
    }
}
