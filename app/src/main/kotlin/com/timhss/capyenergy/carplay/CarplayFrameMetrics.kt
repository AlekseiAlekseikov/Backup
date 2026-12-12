package com.timhss.capyenergy.carplay

/**
 * Fixed-memory, allocation-free-per-frame summary of TextureView producer updates.
 *
 * The 50/100 ms buckets are deliberately absolute stall bands, not a claim about
 * the head unit's refresh rate. They help distinguish frequent updates from visible
 * gaps without writing one log line per TextureView callback.
 */
internal data class CarplayTextureFrameWindowSummary(
    val startNanos: Long,
    val endNanos: Long,
    val frames: Int,
    val intervals: Int,
    val gapsOver50Ms: Int,
    val gapsOver100Ms: Int,
    val totalIntervalNanos: Long,
    val maxIntervalNanos: Long,
) {
    val averageIntervalNanos: Long
        get() = if (intervals == 0) 0L else totalIntervalNanos / intervals
}

internal class CarplayTextureFrameWindow(
    private val windowNanos: Long = DEFAULT_WINDOW_NANOS,
    private val longGapNanos: Long = LONG_GAP_NANOS,
    private val severeGapNanos: Long = SEVERE_GAP_NANOS,
) {
    private var windowStartNanos = 0L
    private var previousFrameNanos = 0L
    private var frames = 0
    private var intervals = 0
    private var gapsOver50Ms = 0
    private var gapsOver100Ms = 0
    private var totalIntervalNanos = 0L
    private var maxIntervalNanos = 0L

    /** Returns one summary per elapsed window; ordinary frames never allocate or log. */
    fun onFrame(frameAtNanos: Long): CarplayTextureFrameWindowSummary? {
        if (frameAtNanos <= 0L) return null
        if (windowStartNanos == 0L || frameAtNanos < previousFrameNanos) {
            resetAt(frameAtNanos)
            return null
        }

        val interval = frameAtNanos - previousFrameNanos
        frames += 1
        if (interval > 0L) {
            intervals += 1
            totalIntervalNanos += interval
            if (interval > maxIntervalNanos) maxIntervalNanos = interval
            if (interval >= longGapNanos) gapsOver50Ms += 1
            if (interval >= severeGapNanos) gapsOver100Ms += 1
        }
        previousFrameNanos = frameAtNanos

        if (frameAtNanos - windowStartNanos < windowNanos) return null
        val summary = CarplayTextureFrameWindowSummary(
            startNanos = windowStartNanos,
            endNanos = frameAtNanos,
            frames = frames,
            intervals = intervals,
            gapsOver50Ms = gapsOver50Ms,
            gapsOver100Ms = gapsOver100Ms,
            totalIntervalNanos = totalIntervalNanos,
            maxIntervalNanos = maxIntervalNanos,
        )
        // Carry the boundary frame forward as the first sample of the next window.
        resetAt(frameAtNanos)
        return summary
    }

    fun reset() {
        windowStartNanos = 0L
        previousFrameNanos = 0L
        frames = 0
        intervals = 0
        gapsOver50Ms = 0
        gapsOver100Ms = 0
        totalIntervalNanos = 0L
        maxIntervalNanos = 0L
    }

    private fun resetAt(frameAtNanos: Long) {
        windowStartNanos = frameAtNanos
        previousFrameNanos = frameAtNanos
        frames = 1
        intervals = 0
        gapsOver50Ms = 0
        gapsOver100Ms = 0
        totalIntervalNanos = 0L
        maxIntervalNanos = 0L
    }

    companion object {
        const val DEFAULT_WINDOW_NANOS = 5_000_000_000L
        const val LONG_GAP_NANOS = 50_000_000L
        const val SEVERE_GAP_NANOS = 100_000_000L
    }
}

/** Aggregate for Android Window.FrameMetrics; kept Android-free for JVM tests. */
internal data class CarplayUiFrameWindowSummary(
    val frames: Int,
    val longFrames: Int,
    val listenerDroppedFrames: Int,
    val totalFrameNanos: Long,
    val maxFrameNanos: Long,
    val maxInputNanos: Long,
    val maxLayoutNanos: Long,
    val maxDrawNanos: Long,
    val maxGpuNanos: Long,
) {
    val averageFrameNanos: Long
        get() = if (frames == 0) 0L else totalFrameNanos / frames
}

internal data class CarplayGeometryWindowSummary(
    val startNanos: Long,
    val endNanos: Long,
    val events: Int,
    val ignoredEvents: Int,
    val queueOverFrameBudget: Int,
    val queueOver50Ms: Int,
    val queueOver100Ms: Int,
    val totalQueueDelayNanos: Long,
    val maxQueueDelayNanos: Long,
    val maxProcessNanos: Long,
) {
    val averageQueueDelayNanos: Long
        get() = if (events == 0) 0L else totalQueueDelayNanos / events
}

/** Five-second, fixed-memory timing window for projection-geometry dispatch. */
internal class CarplayGeometryLatencyWindow(
    private val windowNanos: Long = DEFAULT_WINDOW_NANOS,
    private val frameBudgetNanos: Long = DEFAULT_FRAME_BUDGET_NANOS,
) {
    init {
        require(windowNanos > 0L) { "windowNanos must be positive" }
        require(frameBudgetNanos > 0L) { "frameBudgetNanos must be positive" }
    }

    private var windowStartNanos = 0L
    private var events = 0
    private var ignoredEvents = 0
    private var queueOverFrameBudget = 0
    private var queueOver50Ms = 0
    private var queueOver100Ms = 0
    private var totalQueueDelayNanos = 0L
    private var maxQueueDelayNanos = 0L
    private var maxProcessNanos = 0L

    /** Adds one already-dispatched event; returns a summary only when the window expires. */
    fun record(
        enqueuedAtNanos: Long,
        dispatchedAtNanos: Long,
        processedAtNanos: Long,
        applied: Boolean = true,
    ): CarplayGeometryWindowSummary? {
        if (enqueuedAtNanos <= 0L || dispatchedAtNanos < enqueuedAtNanos || processedAtNanos < dispatchedAtNanos) {
            return null
        }
        if (windowStartNanos == 0L || dispatchedAtNanos < windowStartNanos) {
            resetAt(dispatchedAtNanos)
        }
        val queueDelay = dispatchedAtNanos - enqueuedAtNanos
        val processDuration = processedAtNanos - dispatchedAtNanos
        events += 1
        if (!applied) ignoredEvents += 1
        totalQueueDelayNanos += queueDelay
        if (queueDelay > maxQueueDelayNanos) maxQueueDelayNanos = queueDelay
        if (processDuration > maxProcessNanos) maxProcessNanos = processDuration
        if (queueDelay >= frameBudgetNanos) queueOverFrameBudget += 1
        if (queueDelay >= LONG_DELAY_50_MS_NANOS) queueOver50Ms += 1
        if (queueDelay >= LONG_DELAY_100_MS_NANOS) queueOver100Ms += 1
        if (dispatchedAtNanos - windowStartNanos < windowNanos) return null

        val summary = CarplayGeometryWindowSummary(
            startNanos = windowStartNanos,
            endNanos = dispatchedAtNanos,
            events = events,
            ignoredEvents = ignoredEvents,
            queueOverFrameBudget = queueOverFrameBudget,
            queueOver50Ms = queueOver50Ms,
            queueOver100Ms = queueOver100Ms,
            totalQueueDelayNanos = totalQueueDelayNanos,
            maxQueueDelayNanos = maxQueueDelayNanos,
            maxProcessNanos = maxProcessNanos,
        )
        resetAt(dispatchedAtNanos)
        return summary
    }

    /** Flushes a partial lifecycle window without waiting for its five-second boundary. */
    fun flush(endNanos: Long): CarplayGeometryWindowSummary? {
        if (windowStartNanos == 0L || events == 0 || endNanos < windowStartNanos) return null
        val summary = CarplayGeometryWindowSummary(
            startNanos = windowStartNanos,
            endNanos = endNanos,
            events = events,
            ignoredEvents = ignoredEvents,
            queueOverFrameBudget = queueOverFrameBudget,
            queueOver50Ms = queueOver50Ms,
            queueOver100Ms = queueOver100Ms,
            totalQueueDelayNanos = totalQueueDelayNanos,
            maxQueueDelayNanos = maxQueueDelayNanos,
            maxProcessNanos = maxProcessNanos,
        )
        reset()
        return summary
    }

    fun reset() {
        windowStartNanos = 0L
        events = 0
        ignoredEvents = 0
        queueOverFrameBudget = 0
        queueOver50Ms = 0
        queueOver100Ms = 0
        totalQueueDelayNanos = 0L
        maxQueueDelayNanos = 0L
        maxProcessNanos = 0L
    }

    private fun resetAt(startNanos: Long) {
        windowStartNanos = startNanos
        events = 0
        ignoredEvents = 0
        queueOverFrameBudget = 0
        queueOver50Ms = 0
        queueOver100Ms = 0
        totalQueueDelayNanos = 0L
        maxQueueDelayNanos = 0L
        maxProcessNanos = 0L
    }

    companion object {
        const val DEFAULT_WINDOW_NANOS = 5_000_000_000L
        const val DEFAULT_FRAME_BUDGET_NANOS = 16_666_667L
        const val LONG_DELAY_50_MS_NANOS = 50_000_000L
        const val LONG_DELAY_100_MS_NANOS = 100_000_000L
    }
}

internal class CarplayUiFrameAccumulator(private val frameBudgetNanos: Long) {
    init {
        require(frameBudgetNanos > 0L) { "frameBudgetNanos must be positive" }
    }

    private var frames = 0
    private var longFrames = 0
    private var listenerDroppedFrames = 0
    private var totalFrameNanos = 0L
    private var maxFrameNanos = 0L
    private var maxInputNanos = 0L
    private var maxLayoutNanos = 0L
    private var maxDrawNanos = 0L
    private var maxGpuNanos = 0L

    /** Records one completed app-window frame; no per-frame object is created. */
    fun record(
        frameNanos: Long,
        inputNanos: Long,
        layoutNanos: Long,
        drawNanos: Long,
        gpuNanos: Long,
        listenerDrops: Int,
    ) {
        if (frameNanos <= 0L) return
        frames += 1
        totalFrameNanos += frameNanos
        if (frameNanos > frameBudgetNanos * 2L) longFrames += 1
        if (frameNanos > maxFrameNanos) maxFrameNanos = frameNanos
        if (inputNanos > maxInputNanos) maxInputNanos = inputNanos
        if (layoutNanos > maxLayoutNanos) maxLayoutNanos = layoutNanos
        if (drawNanos > maxDrawNanos) maxDrawNanos = drawNanos
        if (gpuNanos > maxGpuNanos) maxGpuNanos = gpuNanos
        listenerDroppedFrames += listenerDrops.coerceAtLeast(0)
    }

    fun snapshotAndReset(): CarplayUiFrameWindowSummary {
        val snapshot = CarplayUiFrameWindowSummary(
            frames = frames,
            longFrames = longFrames,
            listenerDroppedFrames = listenerDroppedFrames,
            totalFrameNanos = totalFrameNanos,
            maxFrameNanos = maxFrameNanos,
            maxInputNanos = maxInputNanos,
            maxLayoutNanos = maxLayoutNanos,
            maxDrawNanos = maxDrawNanos,
            maxGpuNanos = maxGpuNanos,
        )
        reset()
        return snapshot
    }

    fun reset() {
        frames = 0
        longFrames = 0
        listenerDroppedFrames = 0
        totalFrameNanos = 0L
        maxFrameNanos = 0L
        maxInputNanos = 0L
        maxLayoutNanos = 0L
        maxDrawNanos = 0L
        maxGpuNanos = 0L
    }
}
