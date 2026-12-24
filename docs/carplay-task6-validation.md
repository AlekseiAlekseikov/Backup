# Task 6 — CarPlay: анимации и встроенная телеметрия

## Scope and evidence boundary

This report is limited to Task 6. It records a source-level telemetry-path correction and JVM test evidence. It does **not** claim that the reported CarPlay animation stutter is fixed or that the head unit is smooth: Geely head-unit behavior, OEM Binder/EGL timing, and diagnostic overhead remain **NOT VERIFIED**.

The checkout is still at `versionCode=73`, `versionName=1.0.73`; no v74 APK/build identity is claimed. No APK was assembled or installed.

## Re-audit findings

- The prior CarPlay instrumentation already measured callback enqueue/dispatch delay, session/connection/surface generations, Binder RPC duration/result/timeouts, recovery/reconnect transitions, TextureView update gaps, geometry queue/process latency, and five-second `Window.FrameMetrics` aggregates.
- Before this telemetry change, the inspected CarPlay host and bridge emitted 82 direct `android.util.Log` calls. Those records did not enter the built-in AppLog files. The supplied 40 log files had zero instances of the searched structured CarPlay markers; generic text containing `CARPLAY` was not structured telemetry evidence. The supplied timestamps are in November–December 2026, later than the current session date of 2026-10-22, so those files do not establish current-run behavior.
- `AppLog.init(this)` is called from the Application startup path. Its existing main/verbose appenders already rotate and return `LogFiles.Result`; the previous `iAndVerbose` helper discarded those results and performed synchronous file writes.
- A whole-app capture/redirection audit found no `System.setOut`/`setErr`, `Log.println` interception, global Logcat reader, or general `android.util.Log`→AppLog redirect. `AppFileLogger` is an explicit API with no production callsites found; `LogKit.attach` manages its own summary/markers, not all Android logs. `AdbClient` Logcat reads are limited to adbd diagnostics, and `UiBridge.dev.getLogcat` is on-demand `CENTRAL_*:V` display-only capture; CarPlay tags are outside that filter and it is not a file sink. This confirms the pre-change CarPlay direct `Log.*` records had no alternate built-in capture path.
- The read-only `capy` comparison remains architectural only: capy uses Flutter `TextureRegistry`/`SurfaceTextureEntry`, while this app owns a native `TextureView` and retained `SurfaceTexture`. No Flutter ownership/release behavior was transplanted.

## Task 6 source changes

- Added `CarplayTelemetryDispatcher`: bounded 512-event queue, one daemon file-writer thread, non-blocking producers, 64 reserved queue slots for lifecycle/recovery/terminal events, bounded message length, event-order IDs, source-thread identity, enqueue/dispatch monotonic timestamps, queue delay/depth, and coalesced degradation records for dropped events or AppLog write failures.
- Added `CarplayAppTelemetry`: redacts through `LogRedact` on the writer thread, then calls `AppLog.logAndVerbose`. Activity, TextureView, host callback, and FrameMetrics producer paths only submit to the bounded queue; they do not perform AppLog file I/O/fsync.
- Added an AppLog result API that reports the legacy `voiceapp3.log` write attempt, dated main `LogFiles` result, dated verbose `LogFiles` result, and pre-init buffering separately. CarPlay event records use the existing main and verbose tiers, including their existing rotation/retention. In this checkout the dated names are `voiceapp3-DD.MM.YYYY.log` and `voiceapp3-verbose-DD.MM.YYYY.log`; no new export path or manual `adb logcat` prerequisite was introduced.
- Routed CarPlay host lifecycle, Surface, connection, callback/RPC, attach/recovery, and frame-window events from `CarplaySurfaceHost` and `ProjectionRenderBridge` through that adapter. The remaining direct `Log.w` in `ProjectionRenderBridge` is only the shared Android Auto status-push failure path; CarPlay status-push failures use `CarplayAppTelemetry`.
- Kept the existing windowed metrics behavior; added explicit high-frame-rate coverage that verifies TextureView callbacks produce window aggregates rather than one event per frame. No attach policy, animation, Surface ownership, or recovery behavior was otherwise changed.

## Diagnostics and file route

For a successfully persisted CarPlay event, the route is:

`CarplaySurfaceHost / ProjectionRenderBridge → CarplayAppTelemetry → bounded CarplayTelemetryDispatcher → AppLog.logAndVerbose → legacy main + dated main + dated verbose sinks`.

AppLog supplies the wall-clock/uptime/thread line prefix and run context; the dispatcher adds `carplay_event_id`, `source=voiceapp3.carplay`, enqueue and dispatch monotonic nanoseconds, `source_thread`, `log_queue_delay_ms`, and `log_queue_depth`. Existing CarPlay messages retain their `session_id`, `connection_id`, surface generation, RPC/call IDs, phase, and operation result fields. Secret/network-identifier masking is applied before file write. If the queue drops events or either tier fails, a coalesced `CARPLAY_TELEMETRY state=degraded result=partial ...` record is attempted; the individual AppLog receipt distinguishes durable writes from early buffering.

The intended primary diagnostics are the built-in AppLog files. Logcat may be used voluntarily for a narrowly targeted device investigation, but is not a prerequisite or substitute for those files.

## Tests and exact results

The Android-free CarPlay/JUnit subset was compiled with the cached Kotlin 2.2.0 compiler, Java 11 bytecode target, JUnit 4.13.2, plus the pure `LogRedact.kt` source. Command (run from repository root):

```bash
set -e
GRADLE_LIB=$(find "$HOME/.gradle/wrapper/dists/gradle-9.1.0-bin" -type d -path '*/gradle-9.1.0/lib' -print -quit)
JUNIT=/home/user/toolchains/jars/junit-4.13.2.jar
HAMCREST=/home/user/toolchains/jars/hamcrest-core-1.3.jar
STDLIB="$GRADLE_LIB/kotlin-stdlib-2.2.0.jar"
CP="$STDLIB:$JUNIT:$HAMCREST"
OUT=/tmp/task6-carplay-jvm-run6
mkdir -p "$OUT"
java -cp "$GRADLE_LIB/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 11 -classpath "$CP" -d "$OUT" \
  $(find app/src/main/kotlin/com/timhss/capyenergy/carplay -maxdepth 1 -type f -name '*.kt' ! -name 'CarplaySurfaceHost.kt' -print | sort) \
  app/src/main/java/com/example/voiceapp3/tools/LogRedact.kt \
  $(find app/src/test/java/com/timhss/capyenergy/carplay -maxdepth 1 -type f -name '*.kt' -print | sort)
java -cp "$OUT:$CP" org.junit.runner.JUnitCore \
  com.timhss.capyenergy.carplay.CarplayAttachPolicyTest \
  com.timhss.capyenergy.carplay.CarplayContractTest \
  com.timhss.capyenergy.carplay.CarplayFrameMetricsTest \
  com.timhss.capyenergy.carplay.CarplayFrameRecoveryMarkerTest \
  com.timhss.capyenergy.carplay.CarplayFrameRecoveryPolicyTest \
  com.timhss.capyenergy.carplay.CarplayRenderCoordinatorTest \
  com.timhss.capyenergy.carplay.CarplayTelemetryDispatcherTest \
  com.timhss.capyenergy.carplay.CarplayTelemetryRedactionTest
```

Result: **OK (29 tests)**. This includes the earlier 22 Android-free CarPlay tests plus the new dispatcher/pipeline, producer non-blocking, important-result reservation, dual-tier receipt, redaction, and no-per-frame-spam tests. The five dispatcher tests were then rerun five times; all five repeat runs passed. The added `AppLogDualTierWriteResultTest` is not in this Android-free command and has **not** been run.

A separate adapter syntax smoke compile used a stubbed `AppLog` API; that is not counted as an app build or integration test. Final `git diff --check` across tracked and new files also passed.

## Acceptance status

| Criterion | Status | Evidence / boundary |
|---|---|---|
| Route CarPlay metrics/lifecycle/RPC/recovery events through built-in main and verbose AppLog tiers | **PASS (source path)** | `CarplayAppTelemetry → AppLog.logAndVerbose`; main/verbose receipts are checked by the dispatcher. Full Android compile remains unverified. |
| Bounded off-UI file dispatch and explicit queue/sink loss reporting | **PASS (pure JVM tests)** | Dispatcher tests cover non-blocking producers, reserved capacity, sink failure, and coalesced degradation markers. |
| Correlation and enqueue-to-dispatch timing | **PASS (source + pure JVM test)** | Existing session/connection/generation/call IDs preserved; dispatcher event ID and monotonic queue timing tested. |
| Frame/jank aggregates without per-frame log spam | **PASS (source + pure JVM tests)** | Existing fixed-memory five-second metrics plus 601-callback aggregation test. |
| Secret/network-identifier masking before CarPlay file write | **PASS (pure sanitizer test + source path)** | Adapter invokes `LogRedact.text`; password, SSID, MAC, and IPv4 cases tested. |
| AppLog Android compilation, full Gradle tests, lint, and APK assembly | **NOT VERIFIED** | Environment has OpenJDK 11, Gradle 9.1 requires Java 17+, and no Android platform SDK/`android.jar` is installed. The pure suite excludes Android/OEM `CarplaySurfaceHost.kt` and the Android AppLog adapter. |
| Geely head-unit smoothness, Surface/Binder behavior, and diagnostic overhead | **NOT VERIFIED** | No emulator/head unit was available. Do not infer an animation fix or performance gain from source/JVM tests. |
| v74 build identity/release | **NOT VERIFIED / NOT CLAIMED** | Checkout still declares v73; no build or install was performed. |

## Remaining validation

With a supported JDK and Android SDK, run `:app:testDebugUnitTest`, `:app:lintDebug`, and `:app:assembleDebug`; then verify the built-in main and verbose files contain correlated CarPlay markers after exercising first frame, attach/detach, pause/resume, Surface replacement, RPC timeout, reconnect, and frame recovery on the Geely unit. Compare queue and frame aggregates and measure instrumentation overhead. Until those steps occur, hardware acceptance remains **NOT VERIFIED**.
