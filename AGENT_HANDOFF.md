# Agent handoff — Task 6: CarPlay animations and built-in telemetry

## Current state

- Active scope is only **Task 6 — CarPlay: анимации и встроенная телеметрия** from `/home/user/uploads/prompt_v74_rewritten.md`. Do not start Task 7 or revisit completed Task 5.
- Checkout: `/home/user/voiceapp3_task5_lock_sound_resume_recovered`, branch `fix/v2`, local HEAD `056e9c8f6612b1a769f67f33f25f6c9cfdbffb42` (still uncommitted changes). At the last pre-edit audit local/tracking/queried `origin/fix/v2` matched that SHA; fetch and compare the actual remote again before final commit/push.
- No commit, push, APK build, or install has been performed for Task 6. User authorized a Task-6-only ordinary commit/push at completion. No force-push; stop if remote moves/conflicts. Keep only confirmed Task 6 files plus handoff/report in the change set.
- Build markers remain `versionCode=73`, `versionName=1.0.73`; do not claim a v74 build. Do not change unrelated task/version behavior without resolving it against the active scope.

## Confirmed implementation findings

- Existing CarPlay instrumentation already covers callback enqueue/dispatch, FrameMetrics/TextureView/geometry windows, Surface lifecycle, RPC IDs/results/timeouts, and recovery/reconnect. No per-frame log statements were found in the existing aggregate paths.
- Before this stage, inspected CarPlay host/bridge events went directly to `android.util.Log`; no CarPlay `AppLog` callsites were found. The supplied 40 log files had zero occurrences of the searched structured CarPlay markers. Generic `CARPLAY` text was not evidence of structured telemetry. Their timestamps appear in Nov–Dec 2026, later than the current session date 2026-10-22, so they are not current-run evidence.
- `AppLog.init(this)` runs at Application startup. `AppLog.iAndVerbose` synchronously wrote to the main and verbose AppLog routes but discarded file results. `LogFiles` provides the existing dated main/verbose tiers and rotation/retention.
- Completed whole-app capture/redirection audit: no stdout/stderr redirect, `Log.println` interception, global Logcat file reader, or general `android.util.Log`→AppLog redirect. `AppFileLogger` has no production callsites found; `LogKit.attach` is not a global Android Log capture. `AdbClient` reads only targeted adbd Logcat; `UiBridge.dev.getLogcat` is on-demand `CENTRAL_*:V` display-only capture (CarPlay tags are not in that filter). There was no alternate built-in CarPlay file path before this fix.
- Read-only `capy` reference: `/tmp/task6-capy-reference-readonly`, commit `e39777c11c8eed28d1fd4af108d725525e270300`. Its Flutter texture ownership differs from this app's native TextureView; no Flutter ownership code was transplanted.

## Task 6 changes currently in worktree

Modified:
- `app/src/main/java/com/example/voiceapp3/tools/AppLog.kt` — added `logAndVerbose`, returning legacy-main, dated-main, and dated-verbose write receipts; `iAndVerbose` delegates to it. Buffered-before-init is distinguished from persisted output.
- `app/src/main/java/com/example/voiceapp3/ui/ProjectionRenderBridge.kt` — routes CarPlay metrics/lifecycle/status-push-failure records through the new adapter; Android Auto's generic status-push failure remains on its previous Logcat path.
- `app/src/main/kotlin/com/timhss/capyenergy/carplay/CarplaySurfaceHost.kt` — routes existing CarPlay connection, callback/RPC, Surface, lifecycle, recovery, and terminal-result markers through the adapter. No render/animation policy was changed.
- `app/src/test/java/com/timhss/capyenergy/carplay/CarplayFrameMetricsTest.kt` — adds a high-frame-rate/no-per-frame-spam assertion.

Added:
- `app/src/main/java/com/example/voiceapp3/tools/CarplayAppTelemetry.kt` — AppLog bridge; masks with `LogRedact` on the writer thread.
- `app/src/main/kotlin/com/timhss/capyenergy/carplay/CarplayTelemetryDispatcher.kt` — bounded single-writer queue (512 default, 64 reserved slots for important events), non-blocking producers, event ID, enqueue/dispatch monotonic times, queue delay/depth, bounded messages, coalesced drop/write-failure marker.
- `app/src/test/java/com/timhss/capyenergy/carplay/CarplayTelemetryDispatcherTest.kt` — receipt mapping, queue priority, off-producer blocking check, loss handling, timing/correlation.
- `app/src/test/java/com/timhss/capyenergy/carplay/CarplayTelemetryRedactionTest.kt` — password/SSID/MAC/IPv4 masking.
- `app/src/test/java/com/example/voiceapp3/tools/AppLogDualTierWriteResultTest.kt` — AppLog receipt semantics; not executed in this environment.

Updated documentation:
- `docs/carplay-task6-validation.md` — supersedes the stale ADB-logcat-first guidance with built-in AppLog routing, exact evidence, tests, and remaining acceptance boundaries.
- `docs/agent/REPORT_v74_task6_carplay.md` — Task 6 report; details the change set and PASS/NOT VERIFIED evidence boundaries.
- This `AGENT_HANDOFF.md` — Task 6 checkpoint.

## Validation so far

- Direct Android-free Kotlin/JUnit run (cached Kotlin 2.2.0 compiler, JVM target 11, JUnit 4.13.2): **29/29 passed**. Included six prior CarPlay classes (22 tests), new dispatcher/pipeline tests, redaction, and no-per-frame-spam coverage. Exact command and class list are in `docs/carplay-task6-validation.md`.
- Adapter syntax smoke compile passed using a stubbed AppLog API; this is **not** an Android build or integration acceptance.
- `git diff --check` passed. Source grep shows no direct `android.util.Log` calls remain in `CarplaySurfaceHost`; only the shared Android Auto status-push failure remains direct in `ProjectionRenderBridge`. CarPlay status failures use the adapter.
- Android build/full Gradle tests/lint and head-unit smoothness/Surface/Binder/overhead remain **NOT VERIFIED**. Environment has OpenJDK 11, Gradle 9.1 requires Java 17+, and no Android SDK platform/`android.jar` is installed. Do not make manual `adb logcat` a gate or substitute.

## Immediate next steps

1. Review the actual full diff, including untracked files; verify `AppLog.logAndVerbose` callback/report semantics and all CarPlay markers are routed while no non-Task-6 code is included. Re-run `git diff --check` and the exact 29-test suite after any edits.
2. Keep `AppLogDualTierWriteResultTest` listed as added but unrun unless an Android-capable Gradle environment becomes available. Do not claim the adapter smoke compile as a build.
3. Finalize report/handoff evidence. Recheck `git status`, `git diff`, branch/HEAD, `git fetch --no-tags origin fix/v2`, and `git ls-remote` immediately before publishing. If origin moved or conflicts, stop without overwrite. If unchanged, create only the authorized Task 6 commit and ordinary push using the previously successful SSH route; no force push.
4. Continue to label Android build and Geely head-unit acceptance **NOT VERIFIED**; no v74 identity/release claim while checkout markers remain v73.
