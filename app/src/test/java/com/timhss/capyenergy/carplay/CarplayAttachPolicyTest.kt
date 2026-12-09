package com.timhss.capyenergy.carplay

import org.junit.Assert.assertEquals
import org.junit.Test

class CarplayAttachPolicyTest {
    private val renderReady = CarplayInputs(
        dartActive = true,
        activityResumed = true,
        serviceConnected = true,
        surfaceReady = true,
        bufferWidth = 1920,
        bufferHeight = 1080,
    )

    @Test
    fun renderReadyUnattachedRequestsTakeOver() {
        assertEquals(
            CarplayAction.TAKE_OVER,
            CarplayAttachPolicy.decide(renderReady, attached = false, refreshRequested = false),
        )
    }

    @Test
    fun attachedReadyRefreshRequestStaysRefresh() {
        assertEquals(
            CarplayAction.REFRESH,
            CarplayAttachPolicy.decide(renderReady, attached = true, refreshRequested = true),
        )
    }

    @Test
    fun lostRenderGateReleasesAnAttachedRenderer() {
        assertEquals(
            CarplayAction.RELEASE,
            CarplayAttachPolicy.decide(
                renderReady.copy(surfaceReady = false),
                attached = true,
                refreshRequested = false,
            ),
        )
    }

    @Test
    fun inactiveUnattachedRendererRemainsNone() {
        assertEquals(
            CarplayAction.NONE,
            CarplayAttachPolicy.decide(CarplayInputs(), attached = false, refreshRequested = false),
        )
    }

    @Test
    fun decisionLogIncludesTheSelectedActionAndReason() {
        var message: String? = null
        CarplayAttachPolicy.decisionLogger = { message = it }
        try {
            CarplayAttachPolicy.decide(renderReady, attached = false, refreshRequested = false)
        } finally {
            CarplayAttachPolicy.decisionLogger = null
        }
        assertEquals(
            "CARPLAY_ATTACH decision=TAKE_OVER reason=render_ready_not_attached",
            message,
        )
    }
}
