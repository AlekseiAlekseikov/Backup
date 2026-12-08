package com.timhss.capyenergy.carplay

/** The OEM CarPlay renderer, reverse-engineered in rendering-decompile-findings.md. */
object CarplayContract {
    const val PACKAGE = "com.njda.carplay"
    const val EXFEATURE_ACTION = "carplay.exfeature.service"

    /** Fallback buffer geometry when the display cannot be measured. */
    const val DEFAULT_BUFFER_WIDTH = 1920
    const val DEFAULT_BUFFER_HEIGHT = 1080

    /**
     * Same-surface re-attach delays after a takeover, in ms.
     *
     * R3. The OEM CarplayActivity's `surfaceDestroyed` is asynchronous, so it
     * can tear down the shared EGL state (§10.3) a moment *after* we attached.
     * Re-attaching the same Surface rebuilds it and is a no-op when nothing
     * broke (§5.2).
     */
    val REFRESH_DELAYS_MS = longArrayOf(600L, 1_800L)

    /**
     * Periodic same-surface re-attach interval. Disabled by default: unlike the
     * two bounded takeover repairs, this repeats the OEM
     * `notifyMainSurfaceAttached` while playback is already running. Its
     * idempotency/frame impact is not proven on this head unit, and an
     * unobserved refresh is a plausible source of the reported freeze. Keep
     * the explicit user refresh as the recovery path.
     */
    const val HEARTBEAT_MS = 0L
}

/** Everything the attach decision depends on. No Android types — keep it that way. */
data class CarplayInputs(
    val dartActive: Boolean = false,
    val activityResumed: Boolean = false,
    val serviceConnected: Boolean = false,
    val surfaceReady: Boolean = false,
    val bufferWidth: Int = 0,
    val bufferHeight: Int = 0,
)

enum class CarplayAction {
    NONE,

    /** R2: `detach()` then `attach()`. The only way to become the host. */
    TAKE_OVER,

    /** R3: `attach()` alone, same Surface. Never preceded by a detach. */
    REFRESH,

    /** R4: `detach()` alone. Hands the renderer back to the OEM. */
    RELEASE,
}
