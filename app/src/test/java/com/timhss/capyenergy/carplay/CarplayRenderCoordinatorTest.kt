package com.timhss.capyenergy.carplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarplayRenderCoordinatorTest {
    @Test
    fun frameRecoveryForcesDetachThenAttachOnTheSameSerializedGateway() {
        val gateway = RecordingGateway()
        val coordinator = CarplayRenderCoordinator(gateway)
        makeReady(coordinator)
        assertTrue(coordinator.attached)
        assertEquals(1, coordinator.attachCount)

        gateway.calls.clear()
        coordinator.recoverTakeOver()

        assertEquals(listOf("detach", "attach:1920x1080"), gateway.calls)
        assertTrue(coordinator.attached)
        assertEquals(2, coordinator.attachCount)
        assertEquals(null, coordinator.lastError)
    }

    @Test
    fun recoveryDoesNotAttachWhenRenderGateIsClosed() {
        val gateway = RecordingGateway()
        val coordinator = CarplayRenderCoordinator(gateway)
        makeReady(coordinator)
        coordinator.setActivityResumed(false)
        gateway.calls.clear()

        coordinator.recoverTakeOver()

        assertEquals(emptyList<String>(), gateway.calls)
        assertFalse(coordinator.attached)
    }

    private fun makeReady(coordinator: CarplayRenderCoordinator) {
        coordinator.setDartActive(true)
        coordinator.setActivityResumed(true)
        coordinator.setServiceConnected(true)
        coordinator.setBufferSize(1920, 1080)
        coordinator.setSurfaceReady(true)
    }

    private class RecordingGateway : CarplayRenderGateway {
        val calls = mutableListOf<String>()

        override fun attach(width: Int, height: Int): Boolean {
            calls += "attach:${width}x$height"
            return true
        }

        override fun detach(): Boolean {
            calls += "detach"
            return true
        }
    }
}
