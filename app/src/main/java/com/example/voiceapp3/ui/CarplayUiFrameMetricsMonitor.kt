package com.example.voiceapp3.ui

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.Window
import com.timhss.capyenergy.carplay.CarplayUiFrameAccumulator
import com.timhss.capyenergy.carplay.CarplayUiFrameWindowSummary
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Samples Activity-window FrameMetrics only while CarPlay is visible/resumed.
 * The listener runs on its own HandlerThread; it never logs or does work on the
 * UI thread. Results are aggregated into five-second windows, never per-frame.
 */
internal class CarplayUiFrameMetricsMonitor(
    private val window: Window,
    private val onWindow: (
        sessionId: Long,
        startNanos: Long,
        endNanos: Long,
        summary: CarplayUiFrameWindowSummary,
        frameBudgetNanos: Long,
    ) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val metricsThread = HandlerThread("CarPlayFrameMetrics").apply { start() }
    private val metricsHandler = Handler(metricsThread.looper)
    private val disposed = AtomicBoolean(false)
    private val activeSessionId = AtomicLong(0L)
    private var listenerRegistered = false // Main looper only.
    private var registeredSessionId = 0L // Main looper only.
    private var windowStartNanos = 0L // Metrics looper only.
    private val frameBudgetNanos = displayFrameBudgetNanos(window)
    private val accumulator = CarplayUiFrameAccumulator(frameBudgetNanos)

    private val listener = Window.OnFrameMetricsAvailableListener { _, metrics, droppedSinceLast ->
        val sessionId = activeSessionId.get()
        if (sessionId <= 0L) return@OnFrameMetricsAvailableListener
        val nowNanos = SystemClock.elapsedRealtimeNanos()
        if (windowStartNanos == 0L) windowStartNanos = nowNanos
        accumulator.record(
            frameNanos = metrics.getMetric(FrameMetrics.TOTAL_DURATION),
            inputNanos = metrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION),
            layoutNanos = metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION),
            drawNanos = metrics.getMetric(FrameMetrics.DRAW_DURATION),
            gpuNanos = metrics.getMetric(FrameMetrics.GPU_DURATION),
            listenerDrops = droppedSinceLast,
        )
        if (nowNanos - windowStartNanos >= WINDOW_NANOS) {
            emitWindow(sessionId, nowNanos)
        }
    }

    /** Starts or retags sampling; safe to call from any thread. */
    fun start(sessionId: Long) {
        if (sessionId <= 0L || disposed.get()) return
        val startOnMain = Runnable {
            if (disposed.get() || (listenerRegistered && registeredSessionId == sessionId)) return@Runnable
            if (listenerRegistered) {
                window.removeOnFrameMetricsAvailableListener(listener)
                listenerRegistered = false
            }
            // Queue the session boundary before registering the listener again;
            // already-delivered metrics stay in the old window, new ones start fresh.
            metricsHandler.post {
                val previous = activeSessionId.getAndSet(sessionId)
                if (previous > 0L && previous != sessionId) emitWindow(previous, SystemClock.elapsedRealtimeNanos())
                accumulator.reset()
                windowStartNanos = SystemClock.elapsedRealtimeNanos()
            }
            window.addOnFrameMetricsAvailableListener(listener, metricsHandler)
            listenerRegistered = true
            registeredSessionId = sessionId
        }
        if (Looper.myLooper() == Looper.getMainLooper()) startOnMain.run() else mainHandler.post(startOnMain)
    }

    /** Stops sampling this session and flushes one partial aggregate off-main. */
    fun stop(sessionId: Long) {
        if (sessionId <= 0L || disposed.get()) return
        val stopOnMain = Runnable {
            if (disposed.get() || !listenerRegistered || registeredSessionId != sessionId) return@Runnable
            window.removeOnFrameMetricsAvailableListener(listener)
            listenerRegistered = false
            registeredSessionId = 0L
            metricsHandler.post {
                val active = activeSessionId.getAndSet(0L)
                if (active > 0L) emitWindow(active, SystemClock.elapsedRealtimeNanos())
                accumulator.reset()
                windowStartNanos = 0L
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) stopOnMain.run() else mainHandler.post(stopOnMain)
    }

    /** Removes the listener and retires the metrics thread when the Activity is destroyed. */
    fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        val disposeOnMain = Runnable {
            if (listenerRegistered) {
                window.removeOnFrameMetricsAvailableListener(listener)
                listenerRegistered = false
                registeredSessionId = 0L
            }
            metricsHandler.post {
                val active = activeSessionId.getAndSet(0L)
                if (active > 0L) emitWindow(active, SystemClock.elapsedRealtimeNanos())
                accumulator.reset()
                windowStartNanos = 0L
                metricsThread.quitSafely()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) disposeOnMain.run() else mainHandler.post(disposeOnMain)
    }

    private fun emitWindow(sessionId: Long, nowNanos: Long) {
        val startedAt = windowStartNanos.takeIf { it > 0L } ?: nowNanos
        val summary = accumulator.snapshotAndReset()
        if (summary.frames > 0) {
            onWindow(sessionId, startedAt, nowNanos, summary, frameBudgetNanos)
        }
        windowStartNanos = nowNanos
    }

    private fun displayFrameBudgetNanos(window: Window): Long {
        val refreshRate = runCatching {
            window.decorView.display?.refreshRate?.takeIf { it.isFinite() && it > 1f }
        }.getOrNull() ?: DEFAULT_REFRESH_RATE_HZ
        return (1_000_000_000.0 / refreshRate.coerceIn(1f, 240f)).toLong().coerceAtLeast(1L)
    }

    companion object {
        const val WINDOW_NANOS = 5_000_000_000L
        const val DEFAULT_REFRESH_RATE_HZ = 60f
    }
}
