package com.timhss.capyenergy.carplay

/**
 * One-shot correlation between an automatic frame-recovery action and the next
 * TextureView update callback. Kept Android-free so its edge-triggered behavior
 * can be unit tested without generating a log line for every video frame.
 */
class CarplayFrameRecoveryMarker {
    private data class Pending(
        val recovery: String,
        val startedAtMs: Long,
        val surfaceGeneration: Long,
    )

    private var pending: Pending? = null

    @Synchronized
    fun arm(recovery: String, startedAtMs: Long, surfaceGeneration: Long) {
        pending = Pending(recovery, startedAtMs, surfaceGeneration)
    }

    /** Returns an event only for the first frame observed at/after the action. */
    @Synchronized
    fun onFrame(frameAtMs: Long): CarplayFrameResumeEvent? {
        val current = pending ?: return null
        if (frameAtMs < current.startedAtMs) return null
        pending = null
        return CarplayFrameResumeEvent(
            recovery = current.recovery,
            startedAtMs = current.startedAtMs,
            surfaceGeneration = current.surfaceGeneration,
            frameAtMs = frameAtMs,
        )
    }

    @Synchronized
    fun clear() {
        pending = null
    }
}

data class CarplayFrameResumeEvent(
    val recovery: String,
    val startedAtMs: Long,
    val surfaceGeneration: Long,
    val frameAtMs: Long,
) {
    val elapsedMs: Long
        get() = (frameAtMs - startedAtMs).coerceAtLeast(0L)
}
