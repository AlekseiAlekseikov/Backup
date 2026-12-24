package com.example.voiceapp3.ui

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import com.example.voiceapp3.MainActivity
import com.example.voiceapp3.R
import com.example.voiceapp3.tools.CarplayAppTelemetry
import com.timhss.capyenergy.androidauto.AndroidAutoStatus
import com.timhss.capyenergy.androidauto.AndroidAutoSurfaceHost
import com.timhss.capyenergy.carplay.CarplayGeometryLatencyWindow
import com.timhss.capyenergy.carplay.CarplayGeometryWindowSummary
import com.timhss.capyenergy.carplay.CarplaySurfaceHost
import com.timhss.capyenergy.projection.ProjectionStack
import com.timhss.capyenergy.projection.ProjectionTouchController
import kotlin.math.roundToInt
import org.json.JSONObject

/**
 * Мост рендеринга CarPlay / Android Auto — адаптация трёх Flutter-мостов capy
 * (`CarplayBridge` + `AndroidAutoBridge` + `ProjectionTouchBridge`) на UiBridge
 * GeelyTools.
 *
 * Замена пар MethodChannel/EventChannel:
 *  - команды идут из JS событиями `projection.activate` / `projection.deactivate`
 *    / `projection.refresh` (эквиваленты методов activate/deactivate/refresh);
 *  - статусы уходят в WebView пушами `carplay.status` / `android_auto.status`
 *    (эквиваленты EventChannel `.../carplay/status` и `.../android_auto/status`,
 *    тело — CarplayStatus.toMap() / AndroidAutoStatus.toMap());
 *  - прямоугольник области видео приходит синхронным вызовом
 *    `GeelyNative.projectionFrame(stack, x, y, w, h)` из ShellGeometry;
 *    координаты заданы в физических пикселях `shellRoot`. Активный TextureView
 *    получает width/height/margins через FrameLayout.LayoutParams, поэтому
 *    следующий проход layout не сбрасывает его полноэкранную рамку.
 *
 * Гарантии, перенесённые из capy:
 *  - ровно один источник истины на протокол: Surface создаётся и владеется
 *    только здесь (через CarplaySurfaceHost / AndroidAutoSurfaceHost);
 *  - касания: TextureView стоит ПОВЕРХ WebView и перехватывает их —
 *    [ProjectionTouchListener] маппит и отправляет через
 *    [ProjectionTouchController]; буфер касаний синхронизируется из того же
 *    рендер-статуса, что ушёл в notifyMainSurfaceAttached;
 *  - CarPlay lifecycle gate меняется до super.onPause(), но render IPC и
 *    освобождение Surface сериализуются на CarplayHost без блокировки UI;
 *  - binding ≠ attach: bind/ensureBound не трогает render-синглтон OEM.
 */
class ProjectionRenderBridge(
    activity: MainActivity,
    private val push: (name: String, json: String) -> Unit,
) {
    private val appContext = activity.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private val carplayView: TextureView =
        activity.findViewById(R.id.carplaySurface)
    private val aautoView: TextureView =
        activity.findViewById(R.id.aautoSurface)

    /** Какой стек сейчас активен на вкладке (null — никакого). */
    @Volatile
    private var activeStack: ProjectionStack? = null

    @Volatile
    private var carplaySessionId = 0L

    @Volatile
    private var activityResumed = false

    private val carplayGeometryLatencyWindow = CarplayGeometryLatencyWindow()
    private var carplayGeometryWindowSessionId = 0L // Main looper only.

    private val carplayFrameMetricsDelegate = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        CarplayUiFrameMetricsMonitor(activity.window) { sessionId, startNanos, endNanos, summary, budgetNanos ->
            val averageMs = summary.averageFrameNanos / 1_000_000.0
            val maxMs = summary.maxFrameNanos / 1_000_000.0
            val budgetMs = budgetNanos / 1_000_000.0
            CarplayAppTelemetry.i(
                TAG,
                "CARPLAY_UI_FRAME_WINDOW session_id=$sessionId start_ms=${startNanos / 1_000_000.0} " +
                    "end_ms=${endNanos / 1_000_000.0} elapsed_ms=${(endNanos - startNanos) / 1_000_000.0} " +
                    "frames=${summary.frames} long_frames=${summary.longFrames} " +
                    "listener_dropped=${summary.listenerDroppedFrames} avg_frame_ms=$averageMs " +
                    "max_frame_ms=$maxMs frame_budget_ms=$budgetMs long_threshold_ms=${budgetMs * 2.0} " +
                    "input_max_ms=${summary.maxInputNanos / 1_000_000.0} " +
                    "layout_max_ms=${summary.maxLayoutNanos / 1_000_000.0} " +
                    "draw_max_ms=${summary.maxDrawNanos / 1_000_000.0} " +
                    "gpu_max_ms=${summary.maxGpuNanos / 1_000_000.0} " +
                    "timestamp_ms=${SystemClock.elapsedRealtime()} thread=${Thread.currentThread().name}",
            )
        }
    }

    private val carplayFrameMetrics: CarplayUiFrameMetricsMonitor
        get() = carplayFrameMetricsDelegate.value

    private val carplayHost: CarplaySurfaceHost
    private val aautoHost: AndroidAutoSurfaceHost
    private val touchController: ProjectionTouchController
    private val carplayTouch: ProjectionTouchListener
    private val aautoTouch: ProjectionTouchListener

    init {
        touchController = ProjectionTouchController(appContext) { /* статус касаний логируется контроллером */ }
        carplayTouch = ProjectionTouchListener(ProjectionStack.CARPLAY, touchController) {
            activeStack == ProjectionStack.CARPLAY
        }
        aautoTouch = ProjectionTouchListener(ProjectionStack.ANDROID_AUTO, touchController) {
            activeStack == ProjectionStack.ANDROID_AUTO
        }
        carplayHost = CarplaySurfaceHost(appContext) { status ->
            publish("carplay.status", status.toMap())
            syncTouchBuffer(ProjectionStack.CARPLAY, status.bufferWidth, status.bufferHeight)
        }
        aautoHost = AndroidAutoSurfaceHost(appContext) { status ->
            publish("android_auto.status", status.toMap())
            syncTouchBuffer(ProjectionStack.ANDROID_AUTO, status.bufferWidth, status.bufferHeight)
        }

        carplayView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(
                st: android.graphics.SurfaceTexture,
                width: Int,
                height: Int,
            ) = carplayHost.onSurfaceTextureAvailable(st)

            override fun onSurfaceTextureSizeChanged(
                st: android.graphics.SurfaceTexture,
                width: Int,
                height: Int,
            ) = Unit // размер буфера задаёт хост, не размер View

            override fun onSurfaceTextureDestroyed(st: android.graphics.SurfaceTexture): Boolean =
                carplayHost.onSurfaceTextureDestroyed(st)

            override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) {
                carplayHost.onSurfaceFrame(st)
            }
        }
        aautoView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(
                st: android.graphics.SurfaceTexture,
                width: Int,
                height: Int,
            ) = aautoHost.onSurfaceTextureAvailable(st)

            override fun onSurfaceTextureSizeChanged(
                st: android.graphics.SurfaceTexture,
                width: Int,
                height: Int,
            ) = Unit

            override fun onSurfaceTextureDestroyed(st: android.graphics.SurfaceTexture): Boolean {
                aautoHost.onSurfaceTextureDestroyed()
                return true
            }

            override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) = Unit
        }
        carplayView.setOnTouchListener(carplayTouch)
        aautoView.setOnTouchListener(aautoTouch)
        carplayView.visibility = View.GONE
        aautoView.visibility = View.GONE
    }

    // --- Команды из JS (вызывается из UiBridge; поток JS-моста) ---

    /**
     * Вкладка протокола стала активной. Показываем оверлей (SurfaceTexture
     * появится после layout), поднимаем binding сессии касаний — как
     * `ProjectionTouchSurface._sync` при enabled=true, — и просим рендер.
     */
    fun activate(stack: ProjectionStack) {
        val previousStack = activeStack
        activeStack = stack
        touchController.bind(stack)
        val requestAtNs = SystemClock.elapsedRealtimeNanos()
        mainHandler.post {
            viewFor(stack).visibility = View.VISIBLE
            if (stack == ProjectionStack.CARPLAY) {
                CarplayAppTelemetry.i(
                    TAG,
                    "CARPLAY_TRANSITION event=overlay_visible session_id=$carplaySessionId " +
                        "elapsed_ms=${(SystemClock.elapsedRealtimeNanos() - requestAtNs) / 1_000_000.0} " +
                        "timestamp_ms=${SystemClock.elapsedRealtime()} thread=${Thread.currentThread().name}",
                )
            }
        }
        if (previousStack == ProjectionStack.CARPLAY && stack != ProjectionStack.CARPLAY) {
            stopCarplayFrameMetrics(carplaySessionId)
            finishCarplayGeometryWindow("stack_switch")
        }
        when (stack) {
            ProjectionStack.CARPLAY -> {
                val previousCarplaySessionId = carplaySessionId
                val sessionId = carplayHost.activate(width = null, height = null) { callbackSessionId, status ->
                    CarplayAppTelemetry.i(
                        TAG,
                        "CARPLAY_TRANSITION event=activate_callback session_id=$callbackSessionId " +
                            "elapsed_ms=${(SystemClock.elapsedRealtimeNanos() - requestAtNs) / 1_000_000.0} " +
                            "attached=${status.attached} bound=${status.bound} " +
                            "timestamp_ms=${SystemClock.elapsedRealtime()} thread=${Thread.currentThread().name}",
                    )
                }
                carplaySessionId = sessionId
                if (previousCarplaySessionId != sessionId) finishCarplayGeometryWindow("new_session")
                CarplayAppTelemetry.i(
                    TAG,
                    "CARPLAY_TRANSITION event=bridge_activate session_id=$sessionId " +
                        "previous_stack=${previousStack?.wireName ?: "none"} " +
                        "timestamp_ms=${SystemClock.elapsedRealtime()} thread=${Thread.currentThread().name}",
                )
                if (activityResumed) startCarplayFrameMetrics(sessionId)
            }

            ProjectionStack.ANDROID_AUTO -> {
                aautoHost.activate(width = null, height = null) { }
                aautoHost.ensureBound { }
            }
        }
    }

    private fun finishCarplayGeometryWindow(reason: String) {
        val finish = Runnable {
            val sessionId = carplayGeometryWindowSessionId
            val summary = carplayGeometryLatencyWindow.flush(SystemClock.elapsedRealtimeNanos())
            if (sessionId > 0L && summary != null) logCarplayGeometryWindow(sessionId, summary, reason)
            carplayGeometryLatencyWindow.reset()
            carplayGeometryWindowSessionId = 0L
        }
        if (Looper.myLooper() == Looper.getMainLooper()) finish.run() else mainHandler.post(finish)
    }

    private fun startCarplayFrameMetrics(sessionId: Long) {
        mainHandler.post {
            if (activityResumed && activeStack == ProjectionStack.CARPLAY && carplaySessionId == sessionId) {
                carplayFrameMetrics.start(sessionId)
            }
        }
    }

    private fun stopCarplayFrameMetrics(sessionId: Long) {
        if (sessionId <= 0L) return
        val stop = Runnable {
            if (carplayFrameMetricsDelegate.isInitialized()) carplayFrameMetrics.stop(sessionId)
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) stop.run()
        else mainHandler.post(stop)
    }

    /**
     * Вкладка ушла (переключение, отключение телефона, выключение тумблера;
     * Activity pause handled separately before super.onPause()).
     *
     * Touch events are lifted first. CarPlay's OEM detach and Surface retirement
     * are then serialized on its host thread; neither waits on Binder from the
     * platform thread. The view is hidden independently on the main looper.
     */
    fun deactivate(stack: ProjectionStack) {
        if (activeStack == stack) activeStack = null
        if (stack == ProjectionStack.CARPLAY) {
            stopCarplayFrameMetrics(carplaySessionId)
            finishCarplayGeometryWindow("deactivate")
        }
        touchController.unbind(stack) // поднимает зависшие пальцы, затем unbind
        mainHandler.post { viewFor(stack).visibility = View.GONE }
        when (stack) {
            ProjectionStack.CARPLAY -> carplayHost.deactivate { }
            ProjectionStack.ANDROID_AUTO -> aautoHost.deactivate { }
        }
    }

    /** Ручной Reconnect (R3: same-surface re-attach, без detach перед ним). */
    fun refresh(stack: ProjectionStack) {
        when (stack) {
            ProjectionStack.CARPLAY -> carplayHost.requestRefresh { }
            ProjectionStack.ANDROID_AUTO -> aautoHost.requestRefresh { }
        }
    }

    /**
     * Прямоугольник видео-области в физических пикселях окна. Нулевой размер —
     * спрятать оверлей.
     */
    fun frame(stackName: String, x: Float, y: Float, w: Float, h: Float) {
        val stack = stackFromWire(stackName) ?: return
        val measureCarplay = stack == ProjectionStack.CARPLAY
        val enqueuedAtNanos = if (measureCarplay) SystemClock.elapsedRealtimeNanos() else 0L
        val sessionId = if (measureCarplay) carplaySessionId else 0L
        mainHandler.post {
            val dispatchedAtNanos = if (measureCarplay) SystemClock.elapsedRealtimeNanos() else 0L
            val view = viewFor(stack)
            var applied = false
            if (stack == activeStack) {
                if (!x.isFinite() || !y.isFinite() || !w.isFinite() || !h.isFinite() ||
                    w <= 0f || h <= 0f
                ) {
                    view.visibility = View.GONE
                } else {
                    val left = x.roundToInt()
                    val top = y.roundToInt()
                    val right = (x + w).roundToInt()
                    val bottom = (y + h).roundToInt()
                    val width = (right - left).coerceAtLeast(0)
                    val height = (bottom - top).coerceAtLeast(0)
                    if (width == 0 || height == 0) {
                        view.visibility = View.GONE
                    } else {
                        val lp = view.layoutParams as? FrameLayout.LayoutParams
                            ?: FrameLayout.LayoutParams(width, height)
                        lp.width = width
                        lp.height = height
                        lp.gravity = Gravity.TOP or Gravity.LEFT
                        lp.leftMargin = left
                        lp.topMargin = top
                        view.layoutParams = lp
                        view.visibility = View.VISIBLE
                        applied = true
                    }
                }
            }
            val processedAtNanos = if (measureCarplay) SystemClock.elapsedRealtimeNanos() else 0L
            if (measureCarplay && sessionId > 0L) {
                recordCarplayGeometryLatency(
                    sessionId = sessionId,
                    enqueuedAtNanos = enqueuedAtNanos,
                    dispatchedAtNanos = dispatchedAtNanos,
                    processedAtNanos = processedAtNanos,
                    applied = applied,
                )
            }
        }
    }

    /** Main looper; only emits one bounded summary per five-second window. */
    private fun recordCarplayGeometryLatency(
        sessionId: Long,
        enqueuedAtNanos: Long,
        dispatchedAtNanos: Long,
        processedAtNanos: Long,
        applied: Boolean,
    ) {
        if (carplayGeometryWindowSessionId != sessionId) {
            carplayGeometryLatencyWindow.reset()
            carplayGeometryWindowSessionId = sessionId
        }
        val summary = carplayGeometryLatencyWindow.record(
            enqueuedAtNanos = enqueuedAtNanos,
            dispatchedAtNanos = dispatchedAtNanos,
            processedAtNanos = processedAtNanos,
            applied = applied,
        ) ?: return
        logCarplayGeometryWindow(sessionId, summary, "five_second_window")
    }

    private fun logCarplayGeometryWindow(
        sessionId: Long,
        summary: CarplayGeometryWindowSummary,
        reason: String,
    ) {
        CarplayAppTelemetry.i(
            TAG,
            "CARPLAY_GEOMETRY_WINDOW session_id=$sessionId reason=$reason " +
                "start_ms=${summary.startNanos / 1_000_000.0} end_ms=${summary.endNanos / 1_000_000.0} " +
                "events=${summary.events} ignored=${summary.ignoredEvents} " +
                "queue_avg_ms=${summary.averageQueueDelayNanos / 1_000_000.0} " +
                "queue_max_ms=${summary.maxQueueDelayNanos / 1_000_000.0} " +
                "queue_ge_frame_budget=${summary.queueOverFrameBudget} queue_ge_50ms=${summary.queueOver50Ms} " +
                "queue_ge_100ms=${summary.queueOver100Ms} " +
                "process_max_ms=${summary.maxProcessNanos / 1_000_000.0} " +
                "frame_budget_ms=${CarplayGeometryLatencyWindow.DEFAULT_FRAME_BUDGET_NANOS / 1_000_000.0} " +
                "timestamp_ms=${SystemClock.elapsedRealtime()} thread=${Thread.currentThread().name}",
        )
    }

    /**
     * Повторная публикация обоих статусов — после перезагрузки страницы UI
     * (state WebView сброшен, хосты в Kotlin живы). Как onListen EventChannel
     * в capy, который всегда начинает с текущего снимка.
     */
    fun publishStatuses() {
        // Как getStatus в capy: не только читаем, но и поднимаем binding —
        // иначе bound навсегда false за циклической зависимостью «activate
        // биндит, а activate доступен только с открытой вкладкой».
        carplayHost.ensureBound { }
        aautoHost.ensureBound { }
        publish("carplay.status", carplayHost.status().toMap())
        publish("android_auto.status", aautoHost.status().toMap())
    }

    // --- Жизненный цикл активности (как в MainActivity capy) ---

    fun onActivityResumed() {
        activityResumed = true
        val sessionId = carplaySessionId
        CarplayAppTelemetry.i(
            TAG,
            "CARPLAY_LIFECYCLE state=bridge_resumed session_id=$sessionId " +
                "timestamp_ms=${SystemClock.elapsedRealtime()} thread=${Thread.currentThread().name}",
        )
        carplayHost.onActivityResumed()
        aautoHost.onActivityResumed()
        if (activeStack == ProjectionStack.CARPLAY && sessionId > 0L) startCarplayFrameMetrics(sessionId)
    }

    /** Routes the independent OEM phone-session signal to CarPlay's frame watchdog. */
    fun onCarplaySessionPresence(json: String) {
        val state = runCatching { JSONObject(json).optString("carplay", "unknown") }.getOrNull()
        carplayHost.onSessionStateChanged(
            when (state) {
                "connected" -> true
                "disconnected" -> false
                else -> null
            },
        )
    }

    /**
     * Called before super.onPause(). CarPlay's requested gate flips immediately,
     * while its potentially blocking OEM detach is serialized on CarplayHost;
     * this avoids holding the Activity lifecycle behind a remote EGL call.
     * Android Auto retains its existing synchronous lifecycle path. Active touch
     * gestures are released through ProjectionTouch's worker thread.
     */
    fun onActivityPausedSynchronously() {
        activityResumed = false
        CarplayAppTelemetry.i(
            TAG,
            "CARPLAY_LIFECYCLE state=bridge_paused session_id=$carplaySessionId " +
                "timestamp_ms=${SystemClock.elapsedRealtime()} thread=${Thread.currentThread().name}",
        )
        stopCarplayFrameMetrics(carplaySessionId)
        finishCarplayGeometryWindow("activity_paused")
        carplayHost.onActivityPaused()
        aautoHost.onActivityPaused()
        touchController.releaseGestures()
        carplayTouch.reset()
        aautoTouch.reset()
    }

    /** Эквивалент cleanUpFlutterEngine: dispose мостов. */
    fun dispose() {
        activeStack = null
        activityResumed = false
        finishCarplayGeometryWindow("dispose")
        if (carplayFrameMetricsDelegate.isInitialized()) carplayFrameMetrics.dispose()
        carplayHost.dispose()
        aautoHost.dispose()
        touchController.dispose()
        mainHandler.post {
            carplayView.visibility = View.GONE
            aautoView.visibility = View.GONE
        }
    }

    // --- Внутреннее ---

    private fun viewFor(stack: ProjectionStack): TextureView = when (stack) {
        ProjectionStack.CARPLAY -> carplayView
        ProjectionStack.ANDROID_AUTO -> aautoView
    }

    /**
     * Буфер касаний = геометрия, переданная в notifyMainSurfaceAttached
     * (гарантия capy: «the geometry the caller maps into must be the geometry
     * that was passed to notifyMainSurfaceAttached»).
     */
    private fun syncTouchBuffer(stack: ProjectionStack, width: Int, height: Int) {
        touchController.setBufferSize(stack, width, height)
        when (stack) {
            ProjectionStack.CARPLAY -> {
                carplayTouch.bufferWidth = width
                carplayTouch.bufferHeight = height
            }

            ProjectionStack.ANDROID_AUTO -> {
                aautoTouch.bufferWidth = width
                aautoTouch.bufferHeight = height
            }
        }
    }

    private fun publish(name: String, map: Map<String, Any?>) {
        runCatching { push(name, JSONObject(map).toString()) }
            .onFailure { error ->
                if (name == "carplay.status") {
                    CarplayAppTelemetry.w(TAG, "CARPLAY_ERROR code=STATUS_PUSH_FAILED phase=webview_push name=$name", error)
                } else {
                    Log.w(TAG, "publish $name failed", error)
                }
            }
    }

    companion object {
        private const val TAG = "ProjectionRender"

        fun stackFromWire(name: String): ProjectionStack? = when (name) {
            "carplay" -> ProjectionStack.CARPLAY
            "androidAuto" -> ProjectionStack.ANDROID_AUTO
            else -> null
        }
    }
}
