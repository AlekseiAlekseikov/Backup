# Task 6 — CarPlay: анимации и встроенная телеметрия

## Repository status

- Checkout: `/home/user/voiceapp3_task5_lock_sound_resume_recovered`, branch `fix/v2`.
- Source base at audit start and final pre-publication check: `056e9c8f6612b1a769f67f33f25f6c9cfdbffb42`. On the final refresh, local HEAD, fetched `origin/fix/v2` tracking ref, and `git ls-remote origin refs/heads/fix/v2` all matched that SHA.
- Historical pre-commit snapshot for this report: the worktree contained 12 Task 6 implementation/test/documentation/handoff files listed below. No Task 6 commit or push had occurred at that snapshot; see the publication update at the end of this report.
- `app/build.gradle.kts` remains at `versionCode=73`, `versionName=1.0.73`; this is not presented as a v74 build.

## Re-audited evidence

- Existing source already contained fixed-window TextureView update-gap, geometry queue/process, and Window.FrameMetrics/jank aggregation, plus lifecycle/Surface, callback/RPC IDs/results/timeouts, reconnect, and frame-recovery markers.
- CarPlay host/bridge previously had 82 direct `android.util.Log` sites and no `AppLog` route in those inspected paths. Whole-app audit found no global `android.util.Log` redirection, `Log.println` interception, stdout/stderr redirect, or general Logcat-to-file reader. `AppFileLogger` has no production callsite found; `LogKit.attach` is not a global capture. `AdbClient` Logcat reads are adbd-specific; `UiBridge.dev.getLogcat` is on-demand `CENTRAL_*:V` display-only capture and excludes CarPlay tags. The previous direct CarPlay records therefore had no alternate built-in file route.
- Scanned 40 supplied `voiceapp3*.log` files: all searched structured CarPlay marker counts were zero. Generic `CARPLAY` text is not structured telemetry evidence. The files' timestamps are November–December 2026, later than the session date 2026-10-22, so they do not establish current-run behavior.
- Comparison-only `capy` inspection: commit `e39777c11c8eed28d1fd4af108d725525e270300`; Flutter `TextureRegistry` ownership differs from this app's native TextureView. No Flutter ownership code was transplanted.

## Confirmed Task 6 changes

1. Added `CarplayTelemetryDispatcher`, a bounded 512-event single-writer queue. Platform producers use non-blocking offers; the default queue reserves 64 slots for lifecycle/callback/attach/recovery/terminal events. Records receive a file-order event ID, enqueue/dispatch monotonic nanoseconds, source thread, queue delay, and depth. Low-priority reserve drops, full-queue drops, and AppLog sink failures are reported in a coalesced `CARPLAY_TELEMETRY state=degraded` marker.
2. Added `CarplayAppTelemetry`: redacts with `LogRedact` on the writer thread and routes each event to `AppLog.logAndVerbose`. AppLog performs the synchronous legacy-main, dated-main, and dated-verbose writes off the Activity/TextureView/FrameMetrics callback threads.
3. Added the AppLog receipt API. It returns dated-main and dated-verbose `LogFiles.Result`s plus legacy `voiceapp3.log` write confirmation; early buffering is not misreported as persisted. The existing AppLog/LogFiles rotation and retention implementation is reused. Dated files in this checkout are `voiceapp3-DD.MM.YYYY.log` and `voiceapp3-verbose-DD.MM.YYYY.log`.
4. Routed existing CarPlay host, callback/RPC, Surface/lifecycle, reconnect/recovery, status-push, and frame-window records in `CarplaySurfaceHost` and `ProjectionRenderBridge` through the adapter. The one remaining direct `Log.w` in `ProjectionRenderBridge` handles only the shared Android Auto status-push failure path.
5. Kept render/animation/attach/recovery behavior unchanged. Texture, geometry, and Window.FrameMetrics metrics remain bounded-window outputs; no per-frame logging was added.

## Changed files

- `AGENT_HANDOFF.md`
- `app/src/main/java/com/example/voiceapp3/tools/AppLog.kt`
- `app/src/main/java/com/example/voiceapp3/tools/CarplayAppTelemetry.kt`
- `app/src/main/java/com/example/voiceapp3/ui/ProjectionRenderBridge.kt`
- `app/src/main/kotlin/com/timhss/capyenergy/carplay/CarplaySurfaceHost.kt`
- `app/src/main/kotlin/com/timhss/capyenergy/carplay/CarplayTelemetryDispatcher.kt`
- `app/src/test/java/com/example/voiceapp3/tools/AppLogDualTierWriteResultTest.kt`
- `app/src/test/java/com/timhss/capyenergy/carplay/CarplayFrameMetricsTest.kt`
- `app/src/test/java/com/timhss/capyenergy/carplay/CarplayTelemetryDispatcherTest.kt`
- `app/src/test/java/com/timhss/capyenergy/carplay/CarplayTelemetryRedactionTest.kt`
- `docs/carplay-task6-validation.md`
- `docs/agent/REPORT_v74_task6_carplay.md` (this report)

## Built-in diagnostic contract

For a successfully persisted event, the route is:

`CarplaySurfaceHost / ProjectionRenderBridge → CarplayAppTelemetry → CarplayTelemetryDispatcher → AppLog.logAndVerbose → legacy main + dated main + dated verbose sinks`.

The AppLog prefix supplies wall-clock time, process uptime, thread, and run context; the dispatcher adds `carplay_event_id`, app/source identity, queue enqueue/dispatch monotonic timestamps, queue delay/depth, and source thread. Existing session/connection/surface/RPC/call IDs and result fields remain in the event message. Password/SSID/MAC/IP masking is applied before file write. Manual `adb logcat` is not a gate or replacement for the built-in files.

## Test commands and actual results

The Android-free CarPlay suite plus pure `LogRedact.kt` was compiled with Kotlin 2.2.0, JVM target 11, and JUnit 4.13.2. Exact command/class list and output are in `docs/carplay-task6-validation.md`.

- Result: **OK (29 tests)**. This combines the prior 22 CarPlay JVM tests with dispatcher/pipeline, non-blocking producer, priority reserve, dual-tier receipt mapping, redaction, and high-frame-rate/no-per-frame-spam tests.
- The five dispatcher tests were repeated five times after the final code changes: **5/5 repeat runs passed**.
- Adapter syntax smoke compile passed against a stubbed AppLog API; it is not a real app integration build.
- `git diff --check` passed across tracked and new files.
- `AppLogDualTierWriteResultTest` was added but **not run** because the Android Gradle environment is unavailable.

## Acceptance

| Criterion | Status | Evidence / limitation |
|---|---|---|
| Built-in main/verbose AppLog path for CarPlay events | **PASS (source path)** | `CarplayAppTelemetry` calls the new result-returning AppLog route; full Android compilation is still unverified. |
| Bounded off-UI telemetry dispatch and loss/result reporting | **PASS (pure JVM tests)** | 29-test suite and repeated dispatcher tests cover queueing, result mapping, reserve, loss, and sink failure. |
| Queue/RPC/session/surface/recovery IDs and terminal outcomes remain observable | **PASS (source + pure JVM test)** | Existing structured markers are retained and now gain a dispatcher event ID and queue timings. |
| Frame/jank aggregation and no-per-frame spam | **PASS (source + pure JVM tests)** | Existing window aggregators remain; high-rate TextureView sample test yields two summaries for 601 callbacks. |
| Secret/network identifier masking | **PASS (pure sanitizer test + source path)** | Adapter calls `LogRedact`; password, SSID, MAC, and IPv4 cases pass. |
| Android Gradle unit tests, lint, build/APK | **NOT VERIFIED** | OpenJDK 11 is installed; Gradle 9.1 requires Java 17+; no Android SDK platform/`android.jar` is available. |
| Geely head-unit smoothness, Surface/Binder behavior, and diagnostic overhead | **NOT VERIFIED** | No head-unit/emulator run. No animation fix or performance improvement is claimed. |
| v74 build identity/release | **NOT VERIFIED / NOT CLAIMED** | Checkout markers remain v73; no APK was built or installed. |

Detailed validation and remaining hardware steps: `docs/carplay-task6-validation.md`. Root continuation checkpoint: `AGENT_HANDOFF.md`.

## Publication update

After the owner added the new SSH public key, the explicit-key GitHub SSH authentication check succeeded. The ordinary, non-force push of Task 6 implementation commit `984a7c2e19ce435623bb6f99925da5a89270e435` advanced `fix/v2` from `056e9c8f6612b1a769f67f33f25f6c9cfdbffb42`; a subsequent `git ls-remote` confirmed the branch at `984a7c2e19ce435623bb6f99925da5a89270e435`. No private key material was added to this repository or printed in the report.
