package com.timhss.capyenergy.carplay

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import com.njda.carplay.exfeature.IExFeatureManager
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * Android glue: OEM binder, Surface lifetime, lifecycle and render recovery.
 *
 * All coordinator/service state is serialized on [hostThread]. OEM AIDL calls
 * remain synchronous (the vendor service's generated Stub expects a reply), but
 * they are never made while holding the platform/surface lock and never run on
 * the main looper. This is important: a slow `eglSetupContext` or detach must
 * not make Activity callbacks wait behind the renderer.
 *
 * Surface objects are handed off between the platform and host threads under a
 * short [surfaceLock]; that lock is never held while doing IPC. When a TextureView
 * is destroyed, the listener retains its SurfaceTexture (returns `false`) and
 * both it and the Surface are released on the main looper only after queued detach.
 */
class CarplaySurfaceHost(
    private val context: Context,
    private val onStatus: (CarplayStatus) -> Unit,
) {
    private val hostThread = HandlerThread("CarplayHost")
    private val hostHandler: Handler
    private val mainHandler = Handler(Looper.getMainLooper())
    private val surfaceLock = Any()
    private val pendingSurfaceReleases = ConcurrentLinkedQueue<Surface>()
    private val pendingSurfaceTextureReleases = ConcurrentLinkedQueue<SurfaceTexture>()
    // Guarded by surfaceLock; TextureView ownership must outlive asynchronous OEM detach.
    private val ownedSurfaceTextures = Collections.newSetFromMap(
        IdentityHashMap<SurfaceTexture, Boolean>(),
    )
    private val queuedSurfaceTextureReleases = Collections.newSetFromMap(
        IdentityHashMap<SurfaceTexture, Boolean>(),
    )
    private val surfaceGeneration = AtomicLong(0L)
    private val lifecycleSequence = AtomicLong(0L)
    private val rpcSequence = AtomicLong(0L)

    @Volatile
    private var surface: Surface? = null

    @Volatile
    private var surfaceTexture: SurfaceTexture? = null

    @Volatile
    private var requestedDartActive = false

    @Volatile
    private var requestedActivityResumed = false

    @Volatile
    private var requestedSurfaceAvailable = false

    @Volatile
    private var lastFrameAtMs = 0L

    @Volatile
    private var disposed = false

    @Volatile
    private var latestStatus: CarplayStatus? = null

    private var available: Boolean = serviceAvailable()
    private var service: IExFeatureManager? = null
    private var bindingActive = false
    private var bindingWanted = false
    private var bindingStartedAtMs = 0L
    private var serviceGeneration = 0L
    private var reconnectAttempt = 0
    private var serviceDisconnectedAtMs = 0L
    private var hostError: String? = null
    @Volatile
    private var desiredWidth = 0

    @Volatile
    private var desiredHeight = 0
    private var lastReportedAttached = false
    private var attachedSinceMs = 0L
    private var sessionConnectedAtMs = 0L
    private var sessionConnected: Boolean? = null
    private var preserveFrameRecoveryState = false
    private val frameRecoveryPolicy = CarplayFrameRecoveryPolicy()
    private val frameRecoveryMarker = CarplayFrameRecoveryMarker()

    @Volatile
    private var activeRpc: RpcWatch? = null

    private val coordinator: CarplayRenderCoordinator

    private inner class RpcWatch(
        val id: Long,
        val phase: String,
        val startedAtMs: Long,
    ) {
        @Volatile
        var timedOut: Boolean = false

        val timeoutTask = Runnable {
            if (activeRpc === this) {
                timedOut = true
                val elapsed = SystemClock.elapsedRealtime() - startedAtMs
                Log.w(
                    TAG,
                    "CARPLAY_TIMEOUT phase=$phase call_id=$id elapsed_ms=$elapsed " +
                        "threshold_ms=${CarplayContract.RPC_TIMEOUT_MS} action=host_thread_isolated",
                )
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            runOnHost {
                if (!bindingWanted || !bindingActive) {
                    Log.i(TAG, "CARPLAY_CONNECT state=ignored reason=stale_connected_callback")
                    unbindServiceOnly("stale_connected_callback")
                    return@runOnHost
                }
                val manager = IExFeatureManager.Stub.asInterface(binder)
                if (manager == null) {
                    service = null
                    recordError("NULL_BINDER", "connect")
                    unbindServiceOnly("null_binder")
                    scheduleReconnect("null_binder")
                    return@runOnHost
                }
                hostHandler.removeCallbacks(bindTimeoutTask)
                hostHandler.removeCallbacks(disconnectedTimeoutTask)
                val bindElapsedMs = connectionElapsedMs()
                service = manager
                bindingActive = true
                bindingStartedAtMs = 0L
                serviceGeneration += 1
                reconnectAttempt = 0
                serviceDisconnectedAtMs = 0L
                if (hostError?.let(CONNECTION_ERRORS::contains) == true) hostError = null
                Log.i(
                    TAG,
                    "CARPLAY_CONNECT state=connected generation=$serviceGeneration " +
                        "reason=binder_connected elapsed_ms=$bindElapsedMs",
                )
                coordinator.setServiceConnected(true)
                publishStatus()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // Android normally keeps this binding and reconnects it after the
            // process restarts. Keep the fast path, with a timeout fallback if
            // the framework never delivers the second callback.
            runOnHost {
                if (!bindingWanted || !bindingActive) {
                    Log.i(TAG, "CARPLAY_DISCONNECT reason=stale_callback state=ignored")
                    return@runOnHost
                }
                val hadService = service != null
                service = null
                serviceDisconnectedAtMs = SystemClock.elapsedRealtime()
                if (hadService) {
                    Log.w(TAG, "CARPLAY_DISCONNECT reason=binder_disconnected generation=$serviceGeneration")
                }
                recordError("SERVICE_DISCONNECTED", "connection")
                coordinator.setServiceConnected(false)
                publishStatus()
                hostHandler.removeCallbacks(disconnectedTimeoutTask)
                hostHandler.postDelayed(disconnectedTimeoutTask, CarplayContract.RECONNECT_TIMEOUT_MS)
            }
        }

        override fun onBindingDied(name: ComponentName?) {
            runOnHost {
                if (!bindingWanted || !bindingActive) {
                    Log.i(TAG, "CARPLAY_DISCONNECT reason=stale_binding_died_callback state=ignored")
                    return@runOnHost
                }
                service = null
                coordinator.setServiceConnected(false)
                recordError("BINDING_DIED", "connection")
                unbindServiceOnly("binding_died")
                scheduleReconnect("binding_died")
                publishStatus()
            }
        }

        override fun onNullBinding(name: ComponentName?) {
            runOnHost {
                if (!bindingWanted || !bindingActive) {
                    Log.i(TAG, "CARPLAY_DISCONNECT reason=stale_null_binding_callback state=ignored")
                    return@runOnHost
                }
                service = null
                coordinator.setServiceConnected(false)
                recordError("NULL_BINDING", "connection")
                unbindServiceOnly("null_binding")
                scheduleReconnect("null_binding")
                publishStatus()
            }
        }
    }

    private val repairTask = Runnable {
        if (disposed || !coordinator.attached) return@Runnable
        Log.i(TAG, "CARPLAY_ATTACH phase=startup_repair state=begin timestamp_ms=${SystemClock.elapsedRealtime()}")
        coordinator.refresh()
    }

    private val heartbeatTask = object : Runnable {
        override fun run() {
            if (disposed || !coordinator.attached) return
            coordinator.refresh()
            if (CarplayContract.HEARTBEAT_MS > 0L) {
                hostHandler.postDelayed(this, CarplayContract.HEARTBEAT_MS)
            }
        }
    }

    private val bindTimeoutTask = Runnable {
        if (disposed || !bindingWanted || !bindingActive || service != null) return@Runnable
        val elapsed = connectionElapsedMs()
        Log.e(TAG, "CARPLAY_TIMEOUT phase=connect elapsed_ms=$elapsed threshold_ms=${CarplayContract.CONNECT_TIMEOUT_MS}")
        recordError("BIND_TIMEOUT", "connect")
        coordinator.setServiceConnected(false)
        unbindServiceOnly("bind_timeout")
        scheduleReconnect("bind_timeout")
        publishStatus()
    }

    private val disconnectedTimeoutTask = Runnable {
        if (disposed || !bindingWanted || service != null || !bindingActive) return@Runnable
        val elapsed = SystemClock.elapsedRealtime() - serviceDisconnectedAtMs
        Log.e(
            TAG,
            "CARPLAY_TIMEOUT phase=reconnect elapsed_ms=$elapsed " +
                "threshold_ms=${CarplayContract.RECONNECT_TIMEOUT_MS}",
        )
        coordinator.setServiceConnected(false)
        unbindServiceOnly("reconnect_timeout")
        scheduleReconnect("reconnect_timeout")
        publishStatus()
    }

    private val reconnectTask = Runnable {
        if (!disposed && bindingWanted && service == null && !bindingActive) {
            bindOnHost("retry")
        }
    }

    private val frameWatchdogTask = Runnable {
        runFrameWatchdog()
    }

    init {
        CarplayAttachPolicy.decisionLogger = { message -> Log.i(TAG, message) }
        Log.i(
            TAG,
            "CARPLAY_HEARTBEAT state=${if (CarplayContract.HEARTBEAT_MS > 0L) "enabled" else "disabled"} " +
                "interval_ms=${CarplayContract.HEARTBEAT_MS}; recovery=frame_stall_gated",
        )
        hostThread.start()
        hostHandler = Handler(hostThread.looper)
        coordinator = CarplayRenderCoordinator(
            gateway = BinderRenderGateway(),
            onChanged = { onCoordinatorChanged() },
        )
        latestStatus = buildStatus()
    }

    // --- Public API ---

    fun activate(width: Int?, height: Int?, onComplete: (CarplayStatus) -> Unit) {
        requestedDartActive = true
        hostHandler.post {
            if (!disposed) {
                bindingWanted = true
                available = serviceAvailable()
                val (w, h) = resolveGeometry(width, height)
                desiredWidth = w
                desiredHeight = h
                if (surface == null || bufferWidth() != w || bufferHeight() != h) {
                    coordinator.setSurfaceReady(false)
                    releasePendingSurfacesOnMain()
                    configureTexture(w, h)
                }
                bindOnHost("activate")
                coordinator.setDartActive(true)
                publishStatus()
            }
            onComplete(buildStatus())
        }
    }

    /** Establishes the binder connection without creating or attaching a Surface. */
    fun ensureBound(onComplete: (CarplayStatus) -> Unit) {
        hostHandler.post {
            if (!disposed) {
                bindingWanted = true
                available = serviceAvailable()
                bindOnHost("ensure_bound")
            }
            onComplete(buildStatus())
        }
    }

    fun deactivate(onComplete: (CarplayStatus) -> Unit) {
        requestedDartActive = false
        frameRecoveryMarker.clear()
        hostHandler.post {
            if (!disposed) {
                coordinator.setDartActive(false)
                releaseTextureAfterDetach(clearTexture = false)
                bindingWanted = false
                cancelReconnect()
                coordinator.setServiceConnected(false)
                unbindServiceOnly("tab_deactivated")
                publishStatus()
            }
            onComplete(buildStatus())
        }
    }

    fun requestRefresh(onComplete: (CarplayStatus) -> Unit) {
        hostHandler.post {
            if (!disposed) {
                Log.i(TAG, "CARPLAY_ATTACH phase=manual_refresh state=requested timestamp_ms=${SystemClock.elapsedRealtime()}")
                coordinator.refresh()
            }
            onComplete(buildStatus())
        }
    }

    /**
     * The requested lifecycle gate is changed immediately on the caller thread,
     * so a not-yet-started attach is canceled. The coordinator and any required
     * detach run on CarplayHost, never on the UI thread.
     */
    fun onActivityResumed() {
        lifecycleSequence.incrementAndGet()
        requestedActivityResumed = true
        Log.i(TAG, "CARPLAY_LIFECYCLE state=activity_resumed timestamp_ms=${SystemClock.elapsedRealtime()}")
        hostHandler.post {
            if (!disposed) coordinator.setActivityResumed(true)
        }
    }

    fun onActivityPaused() {
        val sequence = lifecycleSequence.incrementAndGet()
        requestedActivityResumed = false
        val requestedAt = SystemClock.elapsedRealtime()
        Log.i(TAG, "CARPLAY_LIFECYCLE state=activity_paused detach=queued timestamp_ms=$requestedAt")
        hostHandler.postAtFrontOfQueue {
            if (!disposed) {
                coordinator.setActivityResumed(false)
                Log.i(
                    TAG,
                    "CARPLAY_LIFECYCLE state=activity_paused detach=reconciled " +
                        "queue_delay_ms=${SystemClock.elapsedRealtime() - requestedAt}",
                )
            }
        }
        mainHandler.postDelayed({
            if (lifecycleSequence.get() == sequence && !requestedActivityResumed && latestStatus?.attached == true) {
                Log.w(
                    TAG,
                    "CARPLAY_TIMEOUT phase=pause_detach elapsed_ms=${SystemClock.elapsedRealtime() - requestedAt} " +
                        "action=host_thread_isolated",
                )
            }
        }, CarplayContract.PAUSE_RECONCILE_TIMEOUT_MS)
    }

    /** Snapshot is lock-free; it never waits behind an OEM Binder transaction. */
    fun status(): CarplayStatus = latestStatus ?: buildStatus()

    /**
     * Main looper callback. Return false while this host owns the texture: the
     * TextureView must not release its consumer before the queued OEM detach.
     * Once detached, the retained Surface and SurfaceTexture are released on
     * the main looper. A stale callback never invalidates a newer surface.
     *
     * @return false when this host will release the texture after detach; true
     *         when the callback refers to a texture this host no longer owns.
     */
    fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        var currentTexture = false
        var retainedByHost = false
        var oldSurface: Surface? = null
        var generation = surfaceGeneration.get()
        synchronized(surfaceLock) {
            if (surfaceTexture === st) {
                currentTexture = true
                retainedByHost = true
                requestedSurfaceAvailable = false
                surfaceTexture = null
                oldSurface = surface
                surface = null
                if (oldSurface != null) pendingSurfaceReleases.add(oldSurface)
                queueSurfaceTextureReleaseLocked(st)
                generation = surfaceGeneration.incrementAndGet()
            } else {
                // A replacement callback may already have queued this texture
                // for release. Keep returning false until that release occurs.
                retainedByHost = ownedSurfaceTextures.contains(st)
            }
        }
        if (!retainedByHost) {
            Log.i(
                TAG,
                "CARPLAY_SURFACE state=stale_destroy_ignored generation=$generation " +
                    "timestamp_ms=${SystemClock.elapsedRealtime()}",
            )
            return true
        }
        Log.i(
            TAG,
            "CARPLAY_SURFACE state=${if (currentTexture) "destroy_requested" else "destroy_already_queued"} " +
                "generation=$generation had_surface=${oldSurface != null} " +
                "timestamp_ms=${SystemClock.elapsedRealtime()}",
        )
        if (currentTexture) {
            frameRecoveryMarker.clear()
            hostHandler.postAtFrontOfQueue {
                if (!disposed) {
                    coordinator.setSurfaceReady(false)
                    releasePendingSurfacesOnMain()
                    publishStatus()
                }
            }
        }
        return false
    }

    /**
     * Non-blocking hidden-tab release. Kept as a separate operation from
     * deactivation so callers can request it without touching the OEM binder.
     */
    fun requestSurfaceRelease() {
        requestedSurfaceAvailable = false
        frameRecoveryMarker.clear()
        val oldSurface: Surface?
        val generation: Long
        synchronized(surfaceLock) {
            oldSurface = surface
            surface = null
            if (oldSurface != null) pendingSurfaceReleases.add(oldSurface)
            generation = surfaceGeneration.incrementAndGet()
        }
        Log.i(
            TAG,
            "CARPLAY_SURFACE state=release_requested generation=$generation " +
                "had_surface=${oldSurface != null} timestamp_ms=${SystemClock.elapsedRealtime()}",
        )
        hostHandler.postAtFrontOfQueue {
            if (!disposed) {
                coordinator.setSurfaceReady(false)
                releasePendingSurfacesOnMain()
                publishStatus()
            }
        }
    }

    /** Main looper: the current SurfaceTexture has a new producer frame. */
    fun onSurfaceFrame(st: SurfaceTexture) {
        if (disposed || surfaceTexture !== st) return
        val frameAtMs = SystemClock.elapsedRealtime()
        lastFrameAtMs = frameAtMs
        val resumed = frameRecoveryMarker.onFrame(frameAtMs) ?: return
        Log.i(
            TAG,
            "CARPLAY_SURFACE state=frame_resumed recovery=${resumed.recovery} " +
                "elapsed_ms=${resumed.elapsedMs} recovery_surface_generation=${resumed.surfaceGeneration} " +
                "observed_surface_generation=${surfaceGeneration.get()} source=texture_updated",
        )
    }

    /** The session signal comes from the OEM's read-only `isConnected()` probe. */
    fun onSessionStateChanged(connected: Boolean?) {
        hostHandler.post {
            if (disposed || sessionConnected == connected) return@post
            val previous = sessionConnected
            sessionConnected = connected
            val now = SystemClock.elapsedRealtime()
            sessionConnectedAtMs = if (connected == true) now else 0L
            Log.i(
                TAG,
                "CARPLAY_SESSION state=${connected?.let { if (it) "connected" else "disconnected" } ?: "unknown"} " +
                    "previous=${previous?.let { if (it) "connected" else "disconnected" } ?: "unknown"} " +
                    "source=presence_monitor timestamp_ms=$now",
            )
            if (previous == true && connected != true) {
                Log.i(TAG, "CARPLAY_DISCONNECT reason=session_${if (connected == false) "disconnected" else "unknown"}")
            }
            frameRecoveryPolicy.onSessionChanged(connected == true, now)
            if (connected != true) frameRecoveryMarker.clear()
            if (connected == true && coordinator.attached && CarplayAttachPolicy.shouldRender(coordinator.inputs)) {
                Log.i(TAG, "CARPLAY_SESSION state=connected action=single_refresh reason=session_resumed")
                armFrameRecoveryMarker("session_resume_refresh")
                coordinator.refresh()
            }
            if (connected == true) scheduleFrameWatchdog() else hostHandler.removeCallbacks(frameWatchdogTask)
        }
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        requestedDartActive = false
        requestedActivityResumed = false
        requestedSurfaceAvailable = false
        frameRecoveryMarker.clear()
        hostHandler.postAtFrontOfQueue {
            cancelRepairs()
            cancelReconnect()
            coordinator.setDartActive(false)
            coordinator.setSurfaceReady(false)
            service = null
            coordinator.setServiceConnected(false)
            hostError = null
            unbindServiceOnly("dispose")
            mainHandler.post { releasePlatformTexture() }
            hostHandler.removeCallbacksAndMessages(null)
            hostThread.quitSafely()
        }
    }

    // --- TextureView / Surface handoff ---

    /** Main thread only. */
    fun onSurfaceTextureAvailable(st: SurfaceTexture) {
        if (disposed) return
        val width: Int
        val height: Int
        val replaced: Boolean
        val generation: Long
        synchronized(surfaceLock) {
            replaced = surfaceTexture != null && surfaceTexture !== st
            if (replaced) {
                surface?.let { pendingSurfaceReleases.add(it) }
                surfaceTexture?.let(::queueSurfaceTextureReleaseLocked)
                surface = null
            }
            surfaceTexture = st
            ownedSurfaceTextures.add(st)
            width = desiredWidth.takeIf { it > 0 } ?: bufferWidth()
            height = desiredHeight.takeIf { it > 0 } ?: bufferHeight()
            if (width > 0 && height > 0) st.setDefaultBufferSize(width, height)
            if (surface == null || replaced) surface = Surface(st)
            requestedSurfaceAvailable = surface?.isValid == true
            generation = surfaceGeneration.incrementAndGet()
        }
        Log.i(
            TAG,
            "CARPLAY_SURFACE state=available generation=$generation buffer=${width}x$height " +
                "timestamp_ms=${SystemClock.elapsedRealtime()}",
        )
        hostHandler.post {
            if (disposed) return@post
            if (replaced) {
                coordinator.setSurfaceReady(false)
                releasePendingSurfacesOnMain()
            }
            if (width > 0 && height > 0) markSurfaceReady(width, height)
            else publishStatus()
        }
    }

    /**
     * Synchronous only for short Surface bookkeeping; it never calls OEM IPC.
     * The host thread performs the reconcile and release in order.
     */
    private fun configureTexture(width: Int, height: Int) {
        mainHandler.post { configurePlatformTexture(width, height) }
    }

    /** Main looper. */
    private fun configurePlatformTexture(width: Int, height: Int) {
        if (disposed || width <= 0 || height <= 0) return
        val generation: Long
        var created = false
        synchronized(surfaceLock) {
            if (desiredWidth != width || desiredHeight != height) return
            if (surface != null && bufferWidth() == width && bufferHeight() == height) return
            surface?.let { pendingSurfaceReleases.add(it) }
            surface = null
            val st = surfaceTexture
            if (st != null) {
                st.setDefaultBufferSize(width, height)
                surface = Surface(st)
                requestedSurfaceAvailable = surface?.isValid == true
                created = true
            } else {
                requestedSurfaceAvailable = false
            }
            setBufferSize(width, height)
            generation = surfaceGeneration.incrementAndGet()
        }
        Log.i(
            TAG,
            "CARPLAY_SURFACE state=configured generation=$generation width=$width height=$height " +
                "surface_created=$created timestamp_ms=${SystemClock.elapsedRealtime()}",
        )
        // activate() detached before posting this platform operation.
        releasePendingSurfacesOnMain()
        hostHandler.post {
            if (disposed || generation != surfaceGeneration.get()) return@post
            markSurfaceReady(width, height)
        }
    }

    /** Host thread. */
    private fun markSurfaceReady(width: Int, height: Int) {
        if (disposed || surface == null || bufferWidth() != width || bufferHeight() != height) {
            Log.i(
                TAG,
                "CARPLAY_SURFACE state=ready_skipped width=$width height=$height " +
                    "reason=${if (surface == null) "surface_missing" else "geometry_changed"}",
            )
            return
        }
        coordinator.setBufferSize(width, height)
        Log.i(
            TAG,
            "CARPLAY_SURFACE state=ready generation=${surfaceGeneration.get()} width=$width height=$height " +
                "timestamp_ms=${SystemClock.elapsedRealtime()}",
        )
        coordinator.setSurfaceReady(true)
        publishStatus()
    }

    /** Host thread. The remote detach has completed before we retire the Surface. */
    private fun releaseTextureAfterDetach(clearTexture: Boolean) {
        coordinator.setSurfaceReady(false)
        val oldSurface: Surface?
        synchronized(surfaceLock) {
            oldSurface = surface
            surface = null
            if (oldSurface != null) pendingSurfaceReleases.add(oldSurface)
            if (clearTexture) {
                surfaceTexture?.let(::queueSurfaceTextureReleaseLocked)
                surfaceTexture = null
            }
            requestedSurfaceAvailable = false
            surfaceGeneration.incrementAndGet()
        }
        if (oldSurface != null) {
            Log.i(TAG, "CARPLAY_SURFACE state=retire_after_detach generation=${surfaceGeneration.get()}")
        }
        releasePendingSurfacesOnMain()
    }

    /** Main looper; called after the last detach during dispose. */
    private fun releasePlatformTexture() {
        val toRelease = ArrayList<Surface>()
        val texturesToRelease = ArrayList<SurfaceTexture>()
        synchronized(surfaceLock) {
            surface?.let { toRelease.add(it) }
            surface = null
            surfaceTexture?.let(::queueSurfaceTextureReleaseLocked)
            surfaceTexture = null
            requestedSurfaceAvailable = false
            setBufferSize(0, 0)
            while (true) {
                val pending = pendingSurfaceReleases.poll() ?: break
                toRelease.add(pending)
            }
            while (true) {
                val pending = pendingSurfaceTextureReleases.poll() ?: break
                texturesToRelease.add(pending)
            }
            surfaceGeneration.incrementAndGet()
        }
        toRelease.forEach { runCatching { it.release() } }
        texturesToRelease.forEach { texture ->
            runCatching { texture.release() }
            synchronized(surfaceLock) {
                queuedSurfaceTextureReleases.remove(texture)
                ownedSurfaceTextures.remove(texture)
            }
        }
        if (toRelease.isNotEmpty() || texturesToRelease.isNotEmpty()) {
            Log.i(
                TAG,
                "CARPLAY_SURFACE state=platform_released surfaces=${toRelease.size} " +
                    "textures=${texturesToRelease.size} timestamp_ms=${SystemClock.elapsedRealtime()}",
            )
        }
    }

    /** Call only after the corresponding remote detach has completed. */
    private fun releasePendingSurfacesOnMain() {
        val toRelease = ArrayList<Surface>()
        val texturesToRelease = ArrayList<SurfaceTexture>()
        while (true) {
            val pending = pendingSurfaceReleases.poll() ?: break
            toRelease.add(pending)
        }
        while (true) {
            val pending = pendingSurfaceTextureReleases.poll() ?: break
            texturesToRelease.add(pending)
        }
        if (toRelease.isEmpty() && texturesToRelease.isEmpty()) return
        val release = Runnable {
            toRelease.forEach { runCatching { it.release() } }
            var releasedTextures = 0
            texturesToRelease.forEach { texture ->
                // A destroyed texture can be offered again before this main-loop
                // task runs. In that case keep it alive and cancel its retirement.
                val stillCurrent = synchronized(surfaceLock) {
                    val current = surfaceTexture === texture
                    if (current) queuedSurfaceTextureReleases.remove(texture)
                    current
                }
                if (!stillCurrent) {
                    runCatching { texture.release() }
                    releasedTextures += 1
                    synchronized(surfaceLock) {
                        queuedSurfaceTextureReleases.remove(texture)
                        ownedSurfaceTextures.remove(texture)
                    }
                }
            }
            Log.i(
                TAG,
                "CARPLAY_SURFACE state=retired surfaces=${toRelease.size} textures=$releasedTextures " +
                    "timestamp_ms=${SystemClock.elapsedRealtime()}",
            )
        }
        if (Looper.myLooper() == Looper.getMainLooper()) release.run() else mainHandler.post { release.run() }
    }

    /** Must be called while holding [surfaceLock]. */
    private fun queueSurfaceTextureReleaseLocked(texture: SurfaceTexture) {
        ownedSurfaceTextures.add(texture)
        if (queuedSurfaceTextureReleases.add(texture)) {
            pendingSurfaceTextureReleases.add(texture)
        }
    }

    // --- Binding / reconnect ---

    private fun exfeatureIntent() =
        Intent(CarplayContract.EXFEATURE_ACTION).setPackage(CarplayContract.PACKAGE)

    private fun serviceAvailable(): Boolean = runCatching {
        context.packageManager.queryIntentServices(exfeatureIntent(), 0).isNotEmpty()
    }.onFailure { Log.w(TAG, "CARPLAY_ERROR code=SERVICE_QUERY_FAILED phase=connect", it) }
        .getOrDefault(false)

    private fun bindOnHost(reason: String) {
        if (disposed || !bindingWanted || bindingActive || service != null) return
        available = serviceAvailable()
        val startedAt = SystemClock.elapsedRealtime()
        val result = runCatching {
            context.bindService(exfeatureIntent(), serviceConnection, Context.BIND_AUTO_CREATE)
        }
        val accepted = result.getOrDefault(false)
        bindingActive = accepted
        if (accepted) {
            bindingStartedAtMs = startedAt
            hostHandler.removeCallbacks(bindTimeoutTask)
            hostHandler.postDelayed(bindTimeoutTask, CarplayContract.CONNECT_TIMEOUT_MS)
            Log.i(
                TAG,
                "CARPLAY_CONNECT state=binding_requested reason=$reason attempt=${reconnectAttempt + 1} " +
                    "timestamp_ms=$startedAt timeout_ms=${CarplayContract.CONNECT_TIMEOUT_MS}",
            )
        } else {
            runCatching { context.unbindService(serviceConnection) }
            val throwable = result.exceptionOrNull()
            if (throwable != null) recordError("BIND_EXCEPTION", "connect", throwable)
            else recordError("BIND_FAILED", "connect")
            scheduleReconnect(if (throwable != null) "bind_exception" else "bind_failed")
        }
    }

    private fun unbindServiceOnly(reason: String) {
        hostHandler.removeCallbacks(bindTimeoutTask)
        hostHandler.removeCallbacks(disconnectedTimeoutTask)
        if (!bindingActive) {
            service = null
            return
        }
        bindingActive = false
        service = null
        Log.i(TAG, "CARPLAY_DISCONNECT reason=$reason state=unbinding timestamp_ms=${SystemClock.elapsedRealtime()}")
        runCatching { context.unbindService(serviceConnection) }
            .onFailure { Log.w(TAG, "CARPLAY_ERROR code=UNBIND_FAILED phase=disconnect reason=$reason", it) }
    }

    private fun scheduleReconnect(reason: String) {
        if (disposed || !bindingWanted) return
        val index = reconnectAttempt.coerceAtMost(CarplayContract.RECONNECT_DELAYS_MS.lastIndex)
        val delayMs = CarplayContract.RECONNECT_DELAYS_MS[index]
        reconnectAttempt += 1
        hostHandler.removeCallbacks(reconnectTask)
        Log.i(
            TAG,
            "CARPLAY_CONNECT state=reconnect_scheduled reason=$reason attempt=$reconnectAttempt delay_ms=$delayMs",
        )
        hostHandler.postDelayed(reconnectTask, delayMs)
    }

    private fun cancelReconnect() {
        hostHandler.removeCallbacks(reconnectTask)
        hostHandler.removeCallbacks(bindTimeoutTask)
        hostHandler.removeCallbacks(disconnectedTimeoutTask)
        reconnectAttempt = 0
    }

    private fun connectionElapsedMs(): Long = when {
        bindingStartedAtMs > 0L -> SystemClock.elapsedRealtime() - bindingStartedAtMs
        serviceDisconnectedAtMs > 0L -> SystemClock.elapsedRealtime() - serviceDisconnectedAtMs
        else -> 0L
    }

    // --- Geometry ---

    private fun resolveGeometry(width: Int?, height: Int?): Pair<Int, Int> {
        val overrideInvalid = (width != null && width <= 0) || (height != null && height <= 0)
        if (overrideInvalid) {
            recordError("INVALID_BUFFER_SIZE", "surface")
        } else if (hostError == "INVALID_BUFFER_SIZE") {
            hostError = null
        }
        if (width != null && width > 0 && height != null && height > 0) return width to height
        return defaultBufferSize()
    }

    private fun defaultBufferSize(): Pair<Int, Int> {
        val measured = runCatching {
            val metrics = DisplayMetrics()
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }.getOrElse {
            recordError("DISPLAY_QUERY_FAILED", "surface", it)
            0 to 0
        }
        return if (measured.first > 0 && measured.second > 0) measured
        else CarplayContract.DEFAULT_BUFFER_WIDTH to CarplayContract.DEFAULT_BUFFER_HEIGHT
    }

    // --- Connection / frame recovery ---

    private fun runFrameWatchdog() {
        if (disposed || !coordinator.attached || sessionConnected != true) return
        val now = SystemClock.elapsedRealtime()
        val renderReady = CarplayAttachPolicy.shouldRender(coordinator.inputs)
        val action = frameRecoveryPolicy.nextAction(
            nowMs = now,
            lastFrameAtMs = lastFrameAtMs,
            attached = coordinator.attached,
            renderReady = renderReady,
        )
        if (action != CarplayFrameRecoveryAction.NONE) {
            val frameAt = lastFrameAtMs
            val sessionAttachStart = maxOf(attachedSinceMs, sessionConnectedAtMs)
            val base = if (frameAt > sessionAttachStart) frameAt else sessionAttachStart
            val stalledFor = (now - base).coerceAtLeast(0L)
            Log.w(
                TAG,
                "CARPLAY_TIMEOUT phase=frame_stall stalled_ms=$stalledFor recovery=${action.name.lowercase()} " +
                    "session=connected surface_generation=${surfaceGeneration.get()}",
            )
            when (action) {
                CarplayFrameRecoveryAction.NONE -> Unit
                CarplayFrameRecoveryAction.REFRESH -> {
                    Log.i(TAG, "CARPLAY_ATTACH phase=frame_recovery action=same_surface_refresh")
                    armFrameRecoveryMarker("same_surface_refresh")
                    coordinator.refresh()
                }
                CarplayFrameRecoveryAction.TAKE_OVER -> {
                    Log.i(TAG, "CARPLAY_ATTACH phase=frame_recovery action=renderer_takeover")
                    armFrameRecoveryMarker("renderer_takeover")
                    preserveFrameRecoveryState = true
                    coordinator.recoverTakeOver()
                    preserveFrameRecoveryState = false
                    if (!coordinator.attached) frameRecoveryPolicy.onDetached()
                }
                CarplayFrameRecoveryAction.REBIND -> {
                    armFrameRecoveryMarker("binder_rebind")
                    recordError("FRAME_STALL", "frame_recovery")
                    restartBindingForFrameStall()
                }
            }
        }
        scheduleFrameWatchdog()
    }

    private fun armFrameRecoveryMarker(recovery: String) {
        frameRecoveryMarker.arm(
            recovery = recovery,
            startedAtMs = SystemClock.elapsedRealtime(),
            surfaceGeneration = surfaceGeneration.get(),
        )
    }

    private fun scheduleFrameWatchdog() {
        hostHandler.removeCallbacks(frameWatchdogTask)
        if (!disposed && coordinator.attached && sessionConnected == true) {
            hostHandler.postDelayed(frameWatchdogTask, CarplayContract.FRAME_WATCHDOG_INTERVAL_MS)
        }
    }

    private fun restartBindingForFrameStall() {
        if (!bindingWanted) return
        Log.w(TAG, "CARPLAY_CONNECT reason=frame_stall action=unbind_rebind generation=$serviceGeneration")
        service = null // avoid another blocking call to the renderer already proven stale
        coordinator.setServiceConnected(false)
        unbindServiceOnly("frame_stall")
        scheduleReconnect("frame_stall")
        publishStatus()
    }

    private fun onCoordinatorChanged() {
        val attached = coordinator.attached
        val now = SystemClock.elapsedRealtime()
        if (attached && hostError?.let(RENDER_ERRORS::contains) == true) hostError = null
        if (attached && !lastReportedAttached) {
            attachedSinceMs = now
            if (!preserveFrameRecoveryState) frameRecoveryPolicy.onAttached(now)
            scheduleRepairs()
            scheduleFrameWatchdog()
        } else if (!attached && lastReportedAttached) {
            cancelRepairs()
            if (!preserveFrameRecoveryState) frameRecoveryPolicy.onDetached()
        }
        lastReportedAttached = attached
        val renderError = coordinator.lastError
        if (renderError != null && hostError == null) recordError(renderError, "render")
        publishStatus()
        Log.i(
            TAG,
            "CARPLAY_ATTACH result=${if (attached) "attached" else "detached"} " +
                "attach_count=${coordinator.attachCount} session=${sessionConnected?.let { if (it) "connected" else "disconnected" } ?: "unknown"} " +
                "surface_generation=${surfaceGeneration.get()} error=${hostError ?: coordinator.lastError ?: "none"}",
        )
    }

    private fun scheduleRepairs() {
        cancelRepairs()
        for (delay in CarplayContract.REFRESH_DELAYS_MS) {
            hostHandler.postDelayed(repairTask, delay)
        }
        if (CarplayContract.HEARTBEAT_MS > 0L) {
            hostHandler.postDelayed(heartbeatTask, CarplayContract.HEARTBEAT_MS)
        }
    }

    private fun cancelRepairs() {
        hostHandler.removeCallbacks(repairTask)
        hostHandler.removeCallbacks(heartbeatTask)
        hostHandler.removeCallbacks(frameWatchdogTask)
    }

    // --- Status / logging ---

    private fun buildStatus(): CarplayStatus = CarplayStatus(
        available = available,
        bound = service != null,
        attached = coordinator.attached,
        activityResumed = coordinator.inputs.activityResumed,
        dartActive = coordinator.inputs.dartActive,
        textureId = if (surface != null) 1L else null,
        bufferWidth = bufferWidth(),
        bufferHeight = bufferHeight(),
        attachCount = coordinator.attachCount,
        lastError = hostError ?: coordinator.lastError,
    )

    private fun publishStatus() {
        val snapshot = buildStatus()
        latestStatus = snapshot
        runCatching { onStatus(snapshot) }
            .onFailure { Log.w(TAG, "CARPLAY_ERROR code=STATUS_PUBLISH_FAILED phase=status", it) }
    }

    private fun recordError(code: String, phase: String, throwable: Throwable? = null) {
        hostError = code
        if (throwable == null) {
            Log.e(TAG, "CARPLAY_ERROR code=$code phase=$phase timestamp_ms=${SystemClock.elapsedRealtime()}")
        } else {
            Log.e(TAG, "CARPLAY_ERROR code=$code phase=$phase exception=${throwable.javaClass.simpleName}", throwable)
        }
    }

    private fun runOnHost(block: () -> Unit) {
        hostHandler.post {
            if (!disposed) block()
        }
    }

    private fun beginRpc(phase: String): RpcWatch {
        val watch = RpcWatch(
            id = rpcSequence.incrementAndGet(),
            phase = phase,
            startedAtMs = SystemClock.elapsedRealtime(),
        )
        activeRpc = watch
        Log.i(TAG, "${rpcMarker(phase)} phase=rpc_start call_id=${watch.id} generation=$serviceGeneration")
        mainHandler.postDelayed(watch.timeoutTask, CarplayContract.RPC_TIMEOUT_MS)
        return watch
    }

    private fun endRpc(watch: RpcWatch, result: String) {
        mainHandler.removeCallbacks(watch.timeoutTask)
        if (activeRpc === watch) activeRpc = null
        val elapsed = SystemClock.elapsedRealtime() - watch.startedAtMs
        val timedOut = watch.timedOut || elapsed >= CarplayContract.RPC_TIMEOUT_MS
        Log.i(
            TAG,
            "${rpcMarker(watch.phase)} phase=rpc_end call_id=${watch.id} result=$result " +
                "duration_ms=$elapsed timed_out=$timedOut generation=$serviceGeneration",
        )
        if (timedOut && !watch.timedOut) {
            Log.w(
                TAG,
                "CARPLAY_TIMEOUT phase=${watch.phase} call_id=${watch.id} elapsed_ms=$elapsed " +
                    "threshold_ms=${CarplayContract.RPC_TIMEOUT_MS}",
            )
        }
    }

    private fun rpcMarker(phase: String): String =
        if (phase == "detach") "CARPLAY_DISCONNECT" else "CARPLAY_ATTACH"

    private fun onRemoteFailure(phase: String, throwable: Throwable) {
        recordError("REMOTE_EXCEPTION", phase, throwable)
        val failedGeneration = serviceGeneration
        hostHandler.post {
            if (disposed || failedGeneration != serviceGeneration) return@post
            Log.w(TAG, "CARPLAY_DISCONNECT reason=remote_failure phase=$phase generation=$failedGeneration")
            service = null
            coordinator.setServiceConnected(false)
            unbindServiceOnly("remote_failure")
            scheduleReconnect("remote_failure")
            publishStatus()
        }
    }

    // --- Small helpers for platform-owned fields ---

    private fun bufferWidth(): Int = synchronized(surfaceLock) { _bufferWidth }
    private fun bufferHeight(): Int = synchronized(surfaceLock) { _bufferHeight }

    private var _bufferWidth = 0
    private var _bufferHeight = 0

    private fun setBufferSize(width: Int, height: Int) {
        _bufferWidth = width
        _bufferHeight = height
    }

    /** The host-thread gateway is the only place allowed to call render AIDL. */
    private inner class BinderRenderGateway : CarplayRenderGateway {
        override fun attach(width: Int, height: Int): Boolean {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                recordError("MAIN_THREAD_RPC_REJECTED", "attach")
                return false
            }
            val manager = service
            val target = synchronized(surfaceLock) { surface }
            if (manager == null) {
                recordError("SERVICE_NOT_CONNECTED", "attach")
                return false
            }
            if (!requestedDartActive || !requestedActivityResumed || !requestedSurfaceAvailable) {
                Log.i(TAG, "CARPLAY_ATTACH result=skipped reason=lifecycle_gate_changed")
                return false
            }
            if (target == null || !target.isValid || width <= 0 || height <= 0) {
                recordError("SURFACE_INVALID", "attach")
                return false
            }
            val watch = beginRpc("attach")
            return try {
                manager.notifyMainSurfaceAttached(target, width, height)
                endRpc(watch, "sent")
                true
            } catch (t: Throwable) {
                endRpc(watch, "exception")
                onRemoteFailure("attach", t)
                false
            }
        }

        override fun detach(): Boolean {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                recordError("MAIN_THREAD_RPC_REJECTED", "detach")
                return false
            }
            val manager = service
            if (manager == null) {
                Log.i(TAG, "CARPLAY_DISCONNECT phase=detach result=skipped reason=service_unavailable")
                return false
            }
            val watch = beginRpc("detach")
            return try {
                manager.notifyMainSurfaceDetached()
                endRpc(watch, "sent")
                true
            } catch (t: Throwable) {
                endRpc(watch, "exception")
                onRemoteFailure("detach", t)
                false
            }
        }
    }

    private companion object {
        const val TAG = "CarplaySurfaceHost"
        val CONNECTION_ERRORS = setOf(
            "BIND_FAILED",
            "BIND_EXCEPTION",
            "BIND_TIMEOUT",
            "BINDING_DIED",
            "NULL_BINDING",
            "NULL_BINDER",
            "SERVICE_DISCONNECTED",
            "REMOTE_EXCEPTION",
            "FRAME_STALL",
        )
        val RENDER_ERRORS = setOf(
            "ATTACH_FAILED",
            "DETACH_FAILED",
            "SURFACE_INVALID",
            "SERVICE_NOT_CONNECTED",
            "FRAME_STALL",
        )
    }
}
