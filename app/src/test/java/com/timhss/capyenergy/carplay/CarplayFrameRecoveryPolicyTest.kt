package com.timhss.capyenergy.carplay

import org.junit.Assert.assertEquals
import org.junit.Test

class CarplayFrameRecoveryPolicyTest {
    @Test
    fun onlyKnownLiveSessionWithReadyRenderMayRecover() {
        val policy = CarplayFrameRecoveryPolicy(firstFrameTimeoutMs = 100, frameStallTimeoutMs = 50)
        policy.onAttached(0)
        policy.onSessionChanged(connected = true, nowMs = 0)

        assertEquals(
            CarplayFrameRecoveryAction.NONE,
            policy.nextAction(nowMs = 200, lastFrameAtMs = 0, attached = true, renderReady = false),
        )

        policy.onSessionChanged(connected = false, nowMs = 201)
        assertEquals(
            CarplayFrameRecoveryAction.NONE,
            policy.nextAction(nowMs = 500, lastFrameAtMs = 0, attached = true, renderReady = true),
        )
    }

    @Test
    fun firstFrameTimeoutUsesSingleRefreshThenEscalatesToTakeoverAndRebind() {
        val policy = CarplayFrameRecoveryPolicy(
            firstFrameTimeoutMs = 100,
            frameStallTimeoutMs = 50,
            retryGraceMs = 20,
            rebindCooldownMs = 80,
        )
        policy.onAttached(0)
        policy.onSessionChanged(connected = true, nowMs = 0)

        assertEquals(
            CarplayFrameRecoveryAction.NONE,
            policy.nextAction(nowMs = 99, lastFrameAtMs = 0, attached = true, renderReady = true),
        )
        assertEquals(
            CarplayFrameRecoveryAction.REFRESH,
            policy.nextAction(nowMs = 100, lastFrameAtMs = 0, attached = true, renderReady = true),
        )
        assertEquals(
            CarplayFrameRecoveryAction.NONE,
            policy.nextAction(nowMs = 119, lastFrameAtMs = 0, attached = true, renderReady = true),
        )
        assertEquals(
            CarplayFrameRecoveryAction.TAKE_OVER,
            policy.nextAction(nowMs = 120, lastFrameAtMs = 0, attached = true, renderReady = true),
        )
        assertEquals(
            CarplayFrameRecoveryAction.NONE,
            policy.nextAction(nowMs = 199, lastFrameAtMs = 0, attached = true, renderReady = true),
        )
        assertEquals(
            CarplayFrameRecoveryAction.REBIND,
            policy.nextAction(nowMs = 200, lastFrameAtMs = 0, attached = true, renderReady = true),
        )
        assertEquals(
            CarplayFrameRecoveryAction.NONE,
            policy.nextAction(nowMs = 279, lastFrameAtMs = 0, attached = true, renderReady = true),
        )
    }

    @Test
    fun resumedFramesResetEscalationAndUseShorterStallTimeout() {
        val policy = CarplayFrameRecoveryPolicy(
            firstFrameTimeoutMs = 100,
            frameStallTimeoutMs = 50,
            retryGraceMs = 20,
            rebindCooldownMs = 80,
        )
        policy.onAttached(0)
        policy.onSessionChanged(connected = true, nowMs = 0)
        assertEquals(
            CarplayFrameRecoveryAction.REFRESH,
            policy.nextAction(nowMs = 100, lastFrameAtMs = 0, attached = true, renderReady = true),
        )

        assertEquals(
            CarplayFrameRecoveryAction.NONE,
            policy.nextAction(nowMs = 150, lastFrameAtMs = 150, attached = true, renderReady = true),
        )
        assertEquals(
            CarplayFrameRecoveryAction.NONE,
            policy.nextAction(nowMs = 199, lastFrameAtMs = 150, attached = true, renderReady = true),
        )
        assertEquals(
            CarplayFrameRecoveryAction.REFRESH,
            policy.nextAction(nowMs = 200, lastFrameAtMs = 150, attached = true, renderReady = true),
        )
    }

    @Test
    fun detachResetsRecoveryAndReattachStartsANewFirstFrameWindow() {
        val policy = CarplayFrameRecoveryPolicy(firstFrameTimeoutMs = 100, frameStallTimeoutMs = 50)
        policy.onAttached(0)
        policy.onSessionChanged(connected = true, nowMs = 0)
        assertEquals(
            CarplayFrameRecoveryAction.REFRESH,
            policy.nextAction(nowMs = 100, lastFrameAtMs = 0, attached = true, renderReady = true),
        )

        policy.onDetached()
        assertEquals(
            CarplayFrameRecoveryAction.NONE,
            policy.nextAction(nowMs = 1_000, lastFrameAtMs = 0, attached = false, renderReady = true),
        )
        policy.onAttached(1_000)
        assertEquals(
            CarplayFrameRecoveryAction.NONE,
            policy.nextAction(nowMs = 1_099, lastFrameAtMs = 0, attached = true, renderReady = true),
        )
        assertEquals(
            CarplayFrameRecoveryAction.REFRESH,
            policy.nextAction(nowMs = 1_100, lastFrameAtMs = 0, attached = true, renderReady = true),
        )
    }
}
