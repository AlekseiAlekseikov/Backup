package com.timhss.capyenergy.carplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarplayFrameMetricsTest {
    @Test
    fun textureFramesProduceOnlyOneBoundedWindowSummaryAndCountLongGaps() {
        val window = CarplayTextureFrameWindow(windowNanos = 200_000_000L)

        assertNull(window.onFrame(1_000_000_000L))
        assertNull(window.onFrame(1_016_000_000L))
        assertNull(window.onFrame(1_116_000_000L)) // 100 ms visible update gap
        val summary = window.onFrame(1_216_000_000L)

        requireNotNull(summary)
        assertEquals(4, summary.frames)
        assertEquals(3, summary.intervals)
        assertEquals(2, summary.gapsOver50Ms)
        assertEquals(2, summary.gapsOver100Ms)
        assertEquals(100_000_000L, summary.maxIntervalNanos)
        assertEquals(72_000_000L, summary.averageIntervalNanos)
        assertNull(window.onFrame(1_232_000_000L))
    }

    @Test
    fun textureFrameTelemetryEmitsWindowSummariesInsteadOfPerFrameEvents() {
        val window = CarplayTextureFrameWindow()
        var callbacks = 0
        val summaries = mutableListOf<CarplayTextureFrameWindowSummary>()

        repeat(601) { index ->
            callbacks += 1
            val frameNanos = 1_000_000_000L + index * 16_666_667L
            window.onFrame(frameNanos)?.let(summaries::add)
        }

        assertEquals(601, callbacks)
        assertEquals(2, summaries.size)
        assertTrue(summaries.size < callbacks)
        assertEquals(301, summaries.first().frames)
        assertEquals(301, summaries.last().frames)
    }

    @Test
    fun textureWindowResetDropsThePreviousSessionTimestamp() {
        val window = CarplayTextureFrameWindow(windowNanos = 10L)
        window.onFrame(100L)
        window.onFrame(105L)
        window.reset()

        assertNull(window.onFrame(1_000L))
        val summary = window.onFrame(1_010L)
        requireNotNull(summary)
        assertEquals(2, summary.frames)
        assertEquals(1, summary.intervals)
        assertEquals(10L, summary.maxIntervalNanos)
    }

    @Test
    fun geometryLatencyWindowBucketsQueueDelayAndIgnoredGeometryEvents() {
        val window = CarplayGeometryLatencyWindow(
            windowNanos = 100_000_000L,
            frameBudgetNanos = 20L,
        )

        assertNull(window.record(1_000_000_000L, 1_000_000_010L, 1_000_000_015L))
        assertNull(window.record(1_000_000_030L, 1_050_000_030L, 1_050_000_045L, applied = false))
        val summary = window.record(1_100_000_010L, 1_100_000_030L, 1_100_000_050L)

        requireNotNull(summary)
        assertEquals(3, summary.events)
        assertEquals(1, summary.ignoredEvents)
        assertEquals(2, summary.queueOverFrameBudget)
        assertEquals(1, summary.queueOver50Ms)
        assertEquals(0, summary.queueOver100Ms)
        assertEquals(50_000_000L, summary.maxQueueDelayNanos)
        assertEquals(16_666_676L, summary.averageQueueDelayNanos)
        assertEquals(20L, summary.maxProcessNanos)
        assertNull(window.record(1_100_000_030L, 1_100_000_040L, 1_100_000_040L))
    }

    @Test
    fun geometryLatencyWindowFlushesPartialLifecycleWindowAndResets() {
        val window = CarplayGeometryLatencyWindow(windowNanos = 5_000L)
        window.record(100L, 110L, 115L)
        window.record(200L, 220L, 230L, applied = false)

        val summary = window.flush(1_000L)
        requireNotNull(summary)
        assertEquals(2, summary.events)
        assertEquals(1, summary.ignoredEvents)
        assertEquals(20L, summary.maxQueueDelayNanos)
        assertNull(window.flush(1_100L))
    }

    @Test
    fun geometryLatencyWindowRejectsNegativeAndOutOfOrderTimes() {
        val window = CarplayGeometryLatencyWindow(windowNanos = 10L)
        assertNull(window.record(20L, 19L, 21L))
        assertNull(window.record(20L, 21L, 20L))
        assertNull(window.record(20L, 21L, 22L))
        val summary = window.record(25L, 31L, 33L)
        requireNotNull(summary)
        assertEquals(2, summary.events)
        assertEquals(6L, summary.maxQueueDelayNanos)
    }

    @Test
    fun uiFrameAccumulatorSeparatesLongFramesAndReportsStageMaxima() {
        val frameBudget = 16_666_667L
        val accumulator = CarplayUiFrameAccumulator(frameBudget)
        accumulator.record(
            frameNanos = 16_000_000L,
            inputNanos = 1_000_000L,
            layoutNanos = 2_000_000L,
            drawNanos = 3_000_000L,
            gpuNanos = 4_000_000L,
            listenerDrops = 0,
        )
        accumulator.record(
            frameNanos = 40_000_000L,
            inputNanos = 5_000_000L,
            layoutNanos = 7_000_000L,
            drawNanos = 8_000_000L,
            gpuNanos = 10_000_000L,
            listenerDrops = 2,
        )
        accumulator.record(
            frameNanos = 0L,
            inputNanos = 0L,
            layoutNanos = 0L,
            drawNanos = 0L,
            gpuNanos = 0L,
            listenerDrops = 50,
        )

        val summary = accumulator.snapshotAndReset()
        assertEquals(2, summary.frames)
        assertEquals(1, summary.longFrames)
        assertEquals(2, summary.listenerDroppedFrames)
        assertEquals(28_000_000L, summary.averageFrameNanos)
        assertEquals(40_000_000L, summary.maxFrameNanos)
        assertEquals(5_000_000L, summary.maxInputNanos)
        assertEquals(7_000_000L, summary.maxLayoutNanos)
        assertEquals(8_000_000L, summary.maxDrawNanos)
        assertEquals(10_000_000L, summary.maxGpuNanos)
        assertEquals(0, accumulator.snapshotAndReset().frames)
    }
}
