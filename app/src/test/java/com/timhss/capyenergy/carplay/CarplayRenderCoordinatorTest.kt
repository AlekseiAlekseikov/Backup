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
    fun reconnectAndScreenSurfaceEdgesDetachBeforeEachReattach() {
        val gateway = RecordingGateway()
        val coordinator = CarplayRenderCoordinator(gateway)
        makeReady(coordinator)
        assertEquals(listOf("detach", "attach:1920x1080"), gateway.calls)
        gateway.calls.clear()

        coordinator.setServiceConnected(true) // duplicate connected callback is idempotent
        coordinator.setActivityResumed(false) // background: detach
        coordinator.setServiceConnected(false)
        coordinator.setServiceConnected(true) // rebind while background: still detached
        coordinator.setActivityResumed(true) // foreground: attach
        coordinator.setSurfaceReady(false) // Surface destruction/recreation: detach first
        coordinator.setSurfaceReady(true)
        coordinator.setServiceConnected(false) // reconnect edge: detach
        coordinator.setServiceConnected(true)

        assertEquals(
            listOf(
                "detach", // background RELEASE
                "detach", "attach:1920x1080", // foreground TAKE_OVER
                "detach", // Surface release
                "detach", "attach:1920x1080", // Surface recreation TAKE_OVER
                "detach", // service disconnected
                "detach", "attach:1920x1080", // Binder reconnect TAKE_OVER
            ),
            gateway.calls,
        )
        assertTrue(coordinator.attached)
        assertEquals(4, coordinator.attachCount)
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
