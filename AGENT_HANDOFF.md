# Agent handoff — Task 6: CarPlay animations and built-in telemetry

## Current state

- Active scope is only **Task 6 — CarPlay: анимации и встроенная телеметрия** from `/home/user/uploads/prompt_v74_rewritten.md`. Do not start Task 7 or revisit completed Task 5.
- Checkout: `/home/user/voiceapp3_task5_lock_sound_resume_recovered`, branch `fix/v2`. Task 6 implementation commit `984a7c2e19ce435623bb6f99925da5a89270e435` (parent `056e9c8f6612b1a769f67f33f25f6c9cfdbffb42`) was pushed successfully after the owner added the SSH public key. Explicit-key SSH authentication succeeded; ordinary non-force push advanced the remote, and `git ls-remote` confirmed `fix/v2` at `984a7c2e19ce435623bb6f99925da5a89270e435`.
- The prior default-key push failure was `Permission denied (publickey)`; it was resolved by using the newly authorized key. No force-push or overwrite was used. The private key is outside the repository and was not printed or added to any report.
- A documentation-only follow-up records the publication outcome; it changes no source or tests. No APK build/install was performed.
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

## Completion / publication

- Source review, 29-test Android-free suite, five repeated dispatcher-test runs, adapter stub syntax smoke compile, and final diff check are recorded above and in `docs/agent/REPORT_v74_task6_carplay.md` / `docs/carplay-task6-validation.md`.
- Task 6 implementation commit `984a7c2e19ce435623bb6f99925da5a89270e435` was pushed to `fix/v2` using the newly authorized SSH key. The push was ordinary and non-force; `git ls-remote` confirmed the remote at that commit before the documentation-only follow-up.
- The follow-up updates only this handoff and the Task 6 report; it changes no source/tests. Do not expose or overwrite private SSH material.
- Android build/full Gradle tests/lint and Geely head-unit smoothness, Surface/Binder behavior, and diagnostic overhead remain **NOT VERIFIED**. Checkout markers remain v73; no v74 build or release is claimed.
