package com.example.voiceapp3.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectionMessagePolicyTest {
    @Test
    fun connectedPhoneHidesWaitingPanelEvenBeforeRenderSurfaceAttaches() {
        assertFalse(
            ProjectionMessagePolicy.shouldShowMessage(
                isConnected = true,
                isRendering = false,
            ),
        )
    }

    @Test
    fun activeRenderHidesWaitingPanelWhenPhoneIsNotConnected() {
        assertFalse(
            ProjectionMessagePolicy.shouldShowMessage(
                isConnected = false,
                isRendering = true,
            ),
        )
    }

    @Test
    fun waitingPanelRemainsForUnknownOrDisconnectedPhoneWithoutRendering() {
        // Unknown presence is intentionally treated as not confirmed connected.
        assertTrue(
            ProjectionMessagePolicy.shouldShowMessage(
                isConnected = false,
                isRendering = false,
            ),
        )
    }
}
