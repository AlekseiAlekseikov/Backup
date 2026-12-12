# Agent handoff — Task 5 (CarPlay responsiveness)

## Current status

- Task 5 is still **open / not accepted as a performance fix**. The reported animation stutter's root cause, any before/after improvement, freeze behavior, and real-device lifecycle compatibility remain unverified.
- Source/instrumentation baseline: branch `fix/v2`, commit `c819fc87314cbf1218d861bf1b1efc23f4767b9a`. The dedicated report is `docs/agent/REPORT_v73_task5_carplay.md`; it records the test results and evidence limitations. The report/test follow-up is scoped to Task 5 and was requested for the remote repository.
- Before the report/test follow-up, `git fetch origin fix/v2` confirmed local `HEAD` and fetched remote tip both at `c819fc87314cbf1218d861bf1b1efc23f4767b9a`. Re-check local/remote equality after any further changes.
- The v72 logs previously searched contain no `CARPLAY`/`CarPlay` events; they provide no CarPlay runtime cause or frame-rate baseline.

## Source finding and capy comparison

- Confirmed baseline issue: `CarplaySurfaceHost` initialized availability with `serviceAvailable()`. Because `ProjectionRenderBridge` is constructed during `MainActivity.onCreate`, `PackageManager.queryIntentServices()` ran synchronously on the Activity main thread. The source change defers this lookup to `bindOnHost()` on `CarplayHost` and measures it. This is a confirmed main-thread lookup, **not proof it caused the animation stutter**.
- Reference clone: `/home/user/.cache/capy-reference`, commit `e39777c11c8eed28d1fd4af108d725525e270300`.
- Both implementations gate attachment on render/lifecycle state and serialize ordinary host work. capy uses Flutter `TextureRegistry`/`SurfaceTextureEntry`; this app uses a native `TextureView` overlay over a WebView. Do not transplant Flutter texture ownership/release behavior.
- capy's pause path reconciles synchronously on its caller; this app queues pause detach/reconcile on `CarplayHost` to avoid blocking the Activity main thread on synchronous OEM Binder/EGL work. The compatibility trade-off is **not verified on the Geely unit**.
- Added diagnostics are edge/state based: render-session and connection generations; lifecycle transitions; callback enqueue/dispatch queue delay and thread; Surface generations/retirement; RPC timing/timeouts. Fixed-memory aggregates cover TextureView update intervals, geometry dispatch/processing, and active/resumed `Window.FrameMetrics`. Per-frame log spam is avoided; instrumentation overhead is not measured.
- The app's periodic heartbeat remains disabled (`HEARTBEAT_MS=0`); capy's 10-second heartbeat was not re-enabled. No explicit frame pacing implementation was identified in either compared path.

## Test status

- An initial targeted direct-JVM run reported 9 tests with 2 failures. Both were in test data/expectations: geometry timestamps were tiny nanosecond values despite a 50,000,000 ns bucket, and the coordinator expectation omitted the documented detach-before-TAKE_OVER call.
- Those two test expectations were corrected without changing production code. The targeted 9-test run then passed, and the full Android-free CarPlay source/test subset passed **22/22 JUnit tests** across `CarplayAttachPolicyTest`, `CarplayContractTest`, `CarplayFrameMetricsTest`, `CarplayFrameRecoveryMarkerTest`, `CarplayFrameRecoveryPolicyTest`, and `CarplayRenderCoordinatorTest`.
- The direct JVM run compiled with the cached Kotlin 2.2.0 compiler and Java 11 target. It excluded `CarplaySurfaceHost.kt` because that source depends on Android/OEM APIs; this is not a substitute for the Android Gradle test task.
- `./gradlew :app:testDebugUnitTest`, `./gradlew :app:assembleDebug`, and `./gradlew :app:lintDebug` stopped before project tasks because Gradle 9.1 requires Java 17+ and only Java 11 is installed. `ANDROID_HOME`/`ANDROID_SDK_ROOT` are unset and `local.properties` points to an unavailable host SDK path. Full Android tests/build/lint are **NOT VERIFIED**.
- No emulator/head-unit runtime test was performed. Animation performance, pause/surface ordering, reconnect stability, freeze behavior, and diagnostic overhead remain **NOT VERIFIED**.

## Scope and next steps

- Keep work limited to Task 5. Do not alter HVAC digital properties, preferences/backup behavior, removed status-bar buttons, unrelated behavior, or JIT.
- After Java 17+ and a matching Android SDK are available, run `./gradlew :app:testDebugUnitTest`, `./gradlew :app:lintDebug`, and `./gradlew :app:assembleDebug` separately and record actual outputs.
- On the Geely head unit, capture baseline and instrumented logs; exercise first frame, duplicate connect, Binder reconnect, Surface replacement, background/foreground, pause/detach ordering, and repeated UI transitions. Compare frame/queue/RPC aggregates and check for freezes and diagnostic overhead. Do not claim a root cause or performance improvement without those measurements.
- No release or install was requested or performed. The user authorized only the Task 5 report/test follow-up and its remote update.
