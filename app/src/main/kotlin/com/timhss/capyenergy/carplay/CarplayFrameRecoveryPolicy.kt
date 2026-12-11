package com.timhss.capyenergy.carplay

/**
 * Recovery decisions for a render surface that is attached but stops receiving
 * frames. A recovery is only allowed while the phone session is known connected
 * and every normal render gate is still open; this deliberately avoids the old
 * blind periodic same-surface re-attach.
 *
 * Pure JVM state machine so the thresholds and escalation order can be tested
 * without an Android head unit.
 */
class CarplayFrameRecoveryPolicy(
    private val firstFrameTimeoutMs: Long = FIRST_FRAME_TIMEOUT_MS,
    private val frameStallTimeoutMs: Long = FRAME_STALL_TIMEOUT_MS,
    private val retryGraceMs: Long = RETRY_GRACE_MS,
    private val rebindCooldownMs: Long = REBIND_COOLDOWN_MS,
) {
    private var attachedAtMs: Long? = null
    private var sessionConnectedAtMs: Long? = null
    private var sessionConnected: Boolean = false
    private var lastObservedFrameAtMs: Long = 0L
    private var recoveryStage: Int = 0
    private var lastRecoveryAtMs: Long? = null

    fun onAttached(nowMs: Long) {
        attachedAtMs = nowMs
        if (sessionConnected) sessionConnectedAtMs = nowMs
        recoveryStage = 0
        lastRecoveryAtMs = null
        lastObservedFrameAtMs = 0L
    }

    fun onDetached() {
        attachedAtMs = null
        sessionConnectedAtMs = null
        lastObservedFrameAtMs = 0L
        recoveryStage = 0
        lastRecoveryAtMs = null
    }

    fun onSessionChanged(connected: Boolean, nowMs: Long) {
        if (sessionConnected == connected) return
        sessionConnected = connected
        if (connected) {
            sessionConnectedAtMs = nowMs
            recoveryStage = 0
            lastRecoveryAtMs = null
            lastObservedFrameAtMs = 0L
        } else {
            sessionConnectedAtMs = null
            recoveryStage = 0
            lastRecoveryAtMs = null
            lastObservedFrameAtMs = 0L
        }
    }

    /**
     * Returns at most one recovery step per grace interval. A fresh frame resets
     * escalation, so a transient startup stall never leaves the host in a
     * permanent reconnect loop.
     */
    fun nextAction(
        nowMs: Long,
        lastFrameAtMs: Long,
        attached: Boolean,
        renderReady: Boolean,
    ): CarplayFrameRecoveryAction {
        if (lastFrameAtMs > lastObservedFrameAtMs) {
            lastObservedFrameAtMs = lastFrameAtMs
            recoveryStage = 0
            lastRecoveryAtMs = null
        }
        if (!attached || !renderReady || !sessionConnected) {
            return CarplayFrameRecoveryAction.NONE
        }

        val sessionStart = sessionConnectedAtMs ?: return CarplayFrameRecoveryAction.NONE
        val attachStart = attachedAtMs ?: return CarplayFrameRecoveryAction.NONE
        val lastFrameIsCurrent = lastObservedFrameAtMs > 0L &&
            lastObservedFrameAtMs >= maxOf(sessionStart, attachStart)
        val baselineMs = if (lastFrameIsCurrent) {
            lastObservedFrameAtMs
        } else {
            maxOf(sessionStart, attachStart)
        }
        val timeoutMs = if (lastFrameIsCurrent) frameStallTimeoutMs else firstFrameTimeoutMs
        val stalledForMs = nowMs - baselineMs
        if (stalledForMs < timeoutMs) return CarplayFrameRecoveryAction.NONE

        val previousRecoveryAt = lastRecoveryAtMs
        val cooldown = if (recoveryStage >= 2) rebindCooldownMs else retryGraceMs
        if (previousRecoveryAt != null && nowMs - previousRecoveryAt < cooldown) {
            return CarplayFrameRecoveryAction.NONE
        }

        val action = when (recoveryStage) {
            0 -> CarplayFrameRecoveryAction.REFRESH
            1 -> CarplayFrameRecoveryAction.TAKE_OVER
            else -> CarplayFrameRecoveryAction.REBIND
        }
        recoveryStage = (recoveryStage + 1).coerceAtMost(2)
        lastRecoveryAtMs = nowMs
        return action
    }

    companion object {
        const val FIRST_FRAME_TIMEOUT_MS = 15_000L
        const val FRAME_STALL_TIMEOUT_MS = 5_000L
        const val RETRY_GRACE_MS = 4_000L
        const val REBIND_COOLDOWN_MS = 30_000L
    }
}

enum class CarplayFrameRecoveryAction {
    NONE,
    REFRESH,
    TAKE_OVER,
    REBIND,
}
