# v73 report — Task 4: JIT intent, runtime diagnostics, and user-only control

## Scope and evidence boundary

- This report covers **Task 4 only**; Task 5/CarPlay is excluded.
- Reviewed checkout: `fix/v2`, HEAD `ce4c853c763a54cb1092b3ababc3e83976bbb9df` (`Fix JIT intent and runtime diagnostics`); it was clean and synchronized with `origin/fix/v2` before report-only edits.
- The supplied main log's `run=6d295ea6` is v72 (`versionCode=72`, `versionName=1.0.72`, `commit=dbe6c47`). It is not evidence that the current v73 code ran on the device.

## Conclusion

**State separation and diagnostic source review: PASS. Click-only system JIT-property control: PASS at source level. Automated/periodic property-write prohibition: PASS at source level. A separate conditional `speed-profile` package-compilation path remains scheduled from boot/fact-retry and after an explicit click; it is a real ART compilation side effect, but is not a `dalvik.vm.*` property write or zygote restart. Whether it violates the user-only rule depends on whether that rule also forbids automatic package compilation; it must not be described as a read-only diagnostic. Unit-test execution and v73 device acceptance: NOT VERIFIED.**

The `dalvik.vm.usejit` / `dalvik.vm.usejitprofiles` writes and zygote restart are confined to the explicit-click chain, and no persistent JIT property write was found in the production setter. Separately, boot and post-click scheduling can run `cmd package compile -m speed-profile` later for opted-in packages. This does not change the runtime properties or restart zygote, but does alter package compilation state automatically. The source is therefore consistent with “only a user click changes the system JIT setting,” while not being side-effect-free in the broader sense of “diagnostics may only read and never trigger any compilation.” No code changes were authorized in this report-only task.

## What the v72 log establishes

- At main-log line 16593, v72's `JIT_BOOT` reports an 8-second ADB timeout, `rc=137`, `value=unknown`, `pref=on`, `write=none`. This does not establish that runtime JIT was OFF; the read failed.
- At line 16597, the old `JIT_ARTIFACTS` line reports `jit_cache_exec_maps=0`, `jit_cache_exec=false`, `runtime=unexpected`, and unreadable OAT counts. A single process maps sample and unreadable OAT directory do not prove global runtime JIT OFF.
- At line 16641, `JIT_PROBE skipped reason=no_pedido ... commands=0` means there was no outstanding click request to verify; it is not a JIT-off result.
- These are v72 observations. They do not identify why a v72 UI toggle appeared OFF and do not verify the current v73 UI or diagnostics on-device.

## Current source review

### Desired state vs property vs runtime activity

- `ToolsBackend.kt` exposes the saved `perf_auto_otimizar` preference separately from the read-only `dalvik.vm.usejit` property and process/OAT evidence. `ToolsPanel.kt:1158–1254` positions the JIT switch from `perfJitPreferenceState`, not from `getprop`; unknown intent is explicitly labelled and the toggle is disabled until resolved. Readback mismatch does not silently reposition the saved-intent switch.
- The UI click handler marks the click generation before dispatching `settings.change`; `ToolsBackend` routes the JIT change to `AppPerformance.setAutoOptimize`. `JitMech.click` stores the explicit request/preferences and sends the click chain.
- `JitMech.kt:78–90` contains the runtime property chain: `setprop dalvik.vm.usejit`, `setprop dalvik.vm.usejitprofiles`, then `setprop ctl.restart zygote`. It contains no `persist.dalvik.vm.usejit` write. The source search found the production property-setting chain only in `JitMech.kt`; boot and periodic diagnostic bodies do not send that chain.
- `JitMech.verify` is a read-only `getprop` comparison when `jit_pedido` exists; without a request it logs `no_pedido` and sends no property read. A matching readback removes the one-shot app request, while mismatch or unknown retains it. This is app-pref bookkeeping, not a system-property write.

### Diagnostics and limitations

- `AppPerformance.jitBootProbe` and the fixed-delay periodic probe read `dalvik.vm.usejit`; property reads are bounded and single-flight with maps reads/clicks. Logs separate desired state, raw property/rc/value/reason, time, PID, and write status.
- `JitArtifactDiagnostics.kt` caps `/proc/<pid>/maps` reads at 256 KiB, distinguishes readable/truncated/partial/unreadable, redacts addresses and unrelated full paths in samples, and limits OAT directory inspection to 256 entries. Runtime activity is described as a process/time-local sample. OAT/AOT files are explicitly not used as proof of runtime JIT; incomplete reads stay unknown/insufficient rather than becoming false.
- The diagnostic helper itself does not issue shell commands, write system properties, restart zygote, start timers, or modify OAT directories. The **boot probe wrapper**, however, has the scheduling behavior below.

### Conditional automatic profile-compilation path — scope caveat

- `AppPerformance.kt:1129–1130` calls `scheduleAutoJitRound` at boot when the read-only property is true; the bounded fact-retry path can also schedule it when a later read becomes true (`:1227`). An explicit ON click schedules a post-click check (`:703–717`).
- The scheduler persists a next-due timestamp and schedules a first round after roughly two hours and then daily (`:719–777`). `runAutoJitRound` (`:782–897`) rechecks the saved opt-in, runtime `usejit` and `usejitprofiles`, profile eligibility, and free-memory threshold, then calls `jitRoundSteps`; that method executes `cmd package compile -m speed-profile <pkg>`.
- Thus, under an existing saved ON preference and runtime conditions, compilation can happen without a contemporaneous user click and can be initiated from boot/fact-retry scheduling. This is **not** a `setprop`/zygote-restart path; it is an automatic ART/package-compilation side effect. `JitTask4RegressionTest.bootAndPeriodicProbesDoNotWriteSystemJitPropertiesOrSendTheClickChain` guards the property chain, but its comment explicitly scopes speed-profile maintenance as separate and the test does not prohibit `scheduleAutoJitRound`/`cmd package compile`. It supports the narrower claim that probes do not change system JIT properties, not the broader claim that boot/diagnostic paths have no side effects at all.

## Regression coverage found in source

- `JitTask4RegressionTest.kt`: saved click intent across a simulated restart/update; direct property mismatch remains diagnostic; boot/periodic probes do not send the property chain; diagnostic helper is bounded/read-only.
- `JitUiStateTest.kt`: saved intent remains the switch position when runtime property disagrees; unknown state is explicit; panel verification updates a diagnostic line without per-tick application.
- `JitArtifactDiagnosticsTest.kt`: maps/OAT separation, truncated/unreadable evidence, permission failures, and no false global OFF verdict.
- `JitPeriodicRuntimeProbeTest.kt`, `JitBootBoundaryTest.kt`, and `JitNoPersistTest.kt` cover periodic read probes and absence of persistent JIT property writes.
- These are **test definitions/source assertions, not executed results**.

## Acceptance checklist

| Criterion | Source review | Runtime/device evidence |
|---|---|---|
| Saved toggle intent is distinct from system property and process activity; unknown stays explicit | **PASS (source/test design)** | **NOT VERIFIED** — tests not run; no v73 UI/prefs trace |
| Only an explicit user click changes the system JIT properties; no persistent JIT property write | **PASS (source review)** — setter chain is in `JitMech.click`; no persistent write found | **NOT VERIFIED** — no v73 click/device trace or executed wiring test |
| Boot/fact-retry can only diagnose and cannot trigger any automatic package compilation | **FAIL (static finding, if this broader no-side-effects rule is in scope)** — conditional `cmd package compile -m speed-profile` rounds can be scheduled from boot/fact-retry; this does not itself write JIT properties or restart zygote | **NOT VERIFIED** — no such v73 round was observed or executed in this environment |
| Property and runtime activity are reported separately; AOT/OAT or one maps sample is not treated as global proof | **PASS (source review)** — unknown/insufficient states and explicit AOT caveat are implemented | **NOT VERIFIED** — no v73 diagnostic log |
| Root cause of the v72 OFF-looking toggle is known and corrected on-device | **NOT VERIFIED** — v72 boot property read timed out; current UI source separates intent/readback but no post-update device evidence exists | **NOT VERIFIED** |

## Verification actually obtained

- Reviewed `JitMech.kt`, `JitMechAndroid.kt`, `AppPerformance.kt`, `JitArtifactDiagnostics.kt`, `ToolsBackend.kt`, `ToolsPanel.kt`, `App.kt`, and the test sources listed above. No JIT property, zygote, or profile-compilation command was executed in this reporting pass.
- The earlier Gradle test attempt stopped before test execution: Java 11 is installed, Gradle 9.1.0 requires Java 17+, `ANDROID_HOME` is unset, and `local.properties` points to a host SDK path unavailable in the sandbox. No successful unit test, build, lint, or v73 installation is claimed.
