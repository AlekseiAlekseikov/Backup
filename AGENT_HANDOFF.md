# Agent handoff — Task 5 (CarPlay responsiveness)

## Current state

- Task 5 remains **in progress / not accepted**. Work is limited to CarPlay diagnostics and the one confirmed main-thread lookup described below; there is no claim that reported animation jank is fixed.
- Checkout: branch `fix/v2`, `HEAD` and `origin/fix/v2` both `757c6b957bbb9bc0bcd1c196abd971bdff01d911`. Changes are uncommitted. No commit, push, release, install, or head-unit action was performed.
- v72 logs searched earlier contain no `CARPLAY`/`CarPlay` events. They do not establish a runtime cause or provide a before/after frame rate.

## Comparison with capy

Reference clone: `/home/user/.cache/capy-reference`, `Timoteohss/capy` commit `e39777c11c8eed28d1fd4af108d725525e270300`.

- **Lifecycle/attach policy:** both implementations use the `CarplayRenderCoordinator` gates for activity, service, surface, and active projection; the local implementation adds a frame-stall-gated recovery/takeover path. Do not change those gates without runtime evidence.
- **Surface ownership:** capy uses Flutter `TextureRegistry.SurfaceTextureEntry`; this app uses a native `TextureView` overlay above the WebView. In this app, `TextureView` callbacks and `Surface`/`SurfaceTexture` bookkeeping are main-looper-owned, and retirement remains ordered after remote detach. Flutter texture creation/release code is not mechanically compatible.
- **Threads/callbacks:** both route ordinary render/binder work through `HandlerThread("CarplayHost")`; OEM AIDL calls are synchronous but must stay off the Activity main thread. Both source trees also had `available = serviceAvailable()` during host property initialization; in this app construction occurs from `MainActivity.onCreate`, so the main-thread PackageManager query is confirmed. Capy's constructor call is also before its host-thread work starts, so do not assume its ordinary-work threading comment moves that property initializer. This app now defers its query to `CarplayHost`. The local bridge dispatches framework callbacks onto its host thread and logs enqueue/dispatch delay.
- **Pause difference/risk:** capy's `CarplaySurfaceHost.onActivityPaused()` reconciles synchronously on its caller (main) thread; its comments cite an OEM `CarplayActivity` surface/EGL ordering hazard. This app deliberately changes its requested lifecycle gate immediately and queues reconcile/detach at the front of `CarplayHost` so a slow Binder/EGL call cannot block `Activity.onPause()`. This compatibility trade-off is **not verified on the Geely head unit**; do not make detach synchronous without hardware evidence and explicit approval.
- **Refresh/reconnect/frame pacing:** both contracts use bounded startup re-refresh delays of 600/1800 ms. capy relies on framework rebind for `onServiceDisconnected` and calls `bindLocked()` immediately for `onBindingDied`; this app adds explicit bind/reconnect timeouts, backoff 1/2/5/10/30 s, and a 2 s live-session/frame-progress watchdog. capy has `HEARTBEAT_MS=10_000`; this app has `HEARTBEAT_MS=0`. Neither CarPlay path contains an explicit Choreographer/setFrameRate pacing implementation. Do not re-enable capy's heartbeat or alter recovery cadence without device validation.
- **Compatibility:** build uses `minSdk=28`, `compileSdk=36`; `Window.FrameMetrics` is available from API 24. This meets the declared app API floor, but target head-unit API behavior and real OEM lifecycle ordering remain a manual check.

## Code evidence and changes now present

- Confirmed baseline issue: `CarplaySurfaceHost` had `private var available = serviceAvailable()`. `ProjectionRenderBridge` is constructed during `MainActivity.onCreate`, so its `PackageManager.queryIntentServices()` ran synchronously during Activity creation. This is a confirmed main-thread lookup, **not proof it caused the reported animation jank**.
- The eager lookup is removed. Availability is queried/measured by `bindOnHost()` on `CarplayHost` (including repeated activation/ensureBound checks); the initial snapshot is pending/false until that query. A main-thread guard log protects against accidental future calls.
- Added monotonically increasing render-session IDs, connection generations, transition/callback timestamps, thread names, queue delays, surface generation logs, and RPC start/end/timeout timing. Logs are state/edge based, not per-frame.
- Added fixed-memory five-second aggregation for TextureView update intervals (50/100 ms gaps), projection-geometry enqueue→main-dispatch and processing latency, and `Window.FrameMetrics` (total/long frames, listener drops and input/layout/draw/GPU stage maxima). The Window listener is started only while CarPlay is active and Activity-resumed, uses a dedicated HandlerThread, and is stopped on deactivate/pause/destroy. No device measurement exists yet; instrumentation overhead is not measured.
- Added pure JVM tests for metric aggregation/thresholds/reset/partial flush and coordinator attach/detach order across duplicate connect, reconnect, background/foreground, and surface-ready edges. They were **not run**.
- Geometry comes from `ShellGeometry.refresh()` on layout/size/tab changes, not proven to occur each animation frame. Geometry-processing duration is the bridge handler body, not the full Android layout traversal; Activity `FrameMetrics` separately reports layout/draw stages.

## Verification status / constraints

Commands attempted after the current edits:

- `./gradlew :app:testDebugUnitTest` — failed before tests start: Gradle 9.1 requires JVM 17+, environment runs OpenJDK 11.
- `./gradlew :app:assembleDebug` — same JVM 11 failure; no build result.
- `./gradlew :app:lintDebug` — same JVM 11 failure; no lint result.
- `git diff --check` — passed at the last check; rerun after any further edit.

`ANDROID_HOME` is unset and `local.properties` points to `/Users/aleks/Library/Android/sdk`, unavailable in this workspace. Only `/usr/lib/jvm/jdk-11` is installed. No emulator/head-unit is connected; animation, reconnect, pause/resume, surface recreation, slow Binder, and instrumentation-overhead acceptance remain **NOT VERIFIED**.

## Exact next steps

1. Re-run `git diff --check`, inspect the complete diff/status, and confirm only the Task 5 files listed there are modified.
2. With JDK 17+ and an Android SDK matching `compileSdk=36`, run `./gradlew :app:testDebugUnitTest`, `./gradlew :app:lintDebug`, and `./gradlew :app:assembleDebug` separately; record real output.
3. On the Geely head unit, capture baseline and instrumented logs; exercise connect, first frame, duplicate connect, reconnect, surface replacement, background/foreground, pause detach ordering, and repeated UI transitions. Compare frame/queue/RPC aggregates and check for regression/freeze. Do not claim success before this.
4. Keep changes uncommitted/unpushed and stop for user review; no unrelated HVAC, prefs backup, status-bar controls, or secret changes are in scope.
