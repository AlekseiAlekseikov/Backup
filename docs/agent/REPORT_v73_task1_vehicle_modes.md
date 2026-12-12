# v73 report — Task 1: VHAL → prefs synchronization for drive and recuperation modes

## Scope and evidence boundary

- This report covers **Task 1 only**. Task 5/CarPlay is outside the selected scope.
- Reviewed checkout: `fix/v2`, HEAD `ce4c853c763a54cb1092b3ababc3e83976bbb9df` (`Fix JIT intent and runtime diagnostics`); the checkout was clean and synchronized with `origin/fix/v2` before these report files were added.
- Task 1 implementation history includes `8b7c48e82cf391a0d0ea7499882d42a5b63ed160` and follow-up `97b80880305f64c16bc249365f964837cb78c2d1` (`fix: sync vehicle modes from VHAL (v1.0.73)`). The current Gradle source declares versionCode 73 / versionName 1.0.73; no v73 build or installed-v73 log was verified.
- Device log evidence below is **v72 only**: `/home/user/uploads/voiceapp3-11.12.2026.log`, `run=6d295ea6`, whose BUILD row identifies `versionCode=72`, `versionName=1.0.72`, `commit=dbe6c47`. The companion `voiceapp3-verbose-11.12.2026.1.log` contains this run's ADB trace. The other verbose file contains `run=c0942001` only and is not used as v72 evidence.

## Conclusion

**Source-level implementation review: PASS. Automated execution and v73 device acceptance: NOT VERIFIED.** The current source has an ON_CHANGE observer plus a two-second VHAL poll, adopts valid live values into prefs, and does not gate sync on motion. The tests include the intended policy and wiring cases, but none were executed in this environment. The supplied vehicle log is from the older v72 implementation and cannot establish v73 behavior.

## What the v72 evidence establishes

- At main-log line 16563, the v72 service reports `vehicle_mode_sync action=start interval_ms=15000`.
- At line 17947, a `user_present` restore still has `pending=drive:eco`; at line 18270 it ends with `retry=exhausted`. The v72 log contains no `vhal_mode` entries. This is evidence of the old restore/poll path and its unresolved outcome, **not** proof that the current v73 observer ran or that a particular external system-UI change was lost.
- The v72 log therefore supports the reported symptom and the need for a different synchronization direction; it does not prove the v73 fix on-device.

## Current source review

### VHAL IDs, types, values, and motion context

- `Ex2Vehicle.kt:37–39, 134` defines `DRIVE_MODE=0x214020D5`, `PERF_VEHICLE_SPEED=0x11600207`, `CURRENT_GEAR=0x11400401`, and `RECUP_MODE=0x2140A6F3`.
- `/home/user/uploads/vhal-dump.txt:265` reports DRIVE_MODE as vendor/global/INT32, RW, area 0, with sample value `570491138` (the source mapping is `comfort`). Line 1397 reports ID `0x2140A6F3` as vendor/global/INT32, RW, area 0, sample `537003266`; the dump leaves the property name blank, so the **ID/type/value** are present but its “RECUP_MODE” label comes from project source rather than the dump's name field.
- `VehicleModeModel.kt:29–48` maps the drive values `570491137/138/139` to eco/comfort/sport and recuperation values `537003265/266/267` to weak/medium/strong. Motion state is derived separately from speed and gear for log context; it is not a condition for VHAL→prefs synchronization. DRIVE_MODE itself is not used as a movement signal.

### Read/observe/persist path

- `VehicleModeVhalObserver.kt:42–124` subscribes to both global mode IDs using `SENSOR_RATE_ONCHANGE`, validates availability, area 0, INT32 value, and positive timestamp, and reports unavailable/error events without treating them as values. Failed registration is logged as `polling_fallback`; the observer is stopped during service cleanup.
- `VoiceAssistantService.kt:618–741` starts the observer at service creation, immediately reads both modes, then schedules the VHAL poll at **2,000 ms**. The poll is independent of motion and screen lifecycle; SCREEN_ON/USER_PRESENT also enqueue an immediate read. A generation check cancels stale callbacks/polls when the service is cleaned up.
- `VehicleModePreferences.kt:172–307` reads live VHAL values; for callbacks it re-reads the current property before considering persistence, so a stale callback payload is not blindly adopted. `syncModeObservation` saves only recognized values when the tracker says the observation is authoritative. Missing, unavailable, or unrecognized values are skipped and prefs are retained.
- `VehicleModeSyncTracker.kt` provides a bounded three-second app-write settling window. A matching readback confirms the app write; a newer timestamped VHAL edge beats an older app intent; after the grace window a valid current VHAL value wins. Repeated matching observations are no-ops, preventing a prefs↔VHAL write loop.
- Startup/wake no longer replays saved mode prefs into the car: the prior `requestVehicleModeRestore` / `scheduleSettledVehicleModesRestore` path is absent from the service. Current sync is VHAL→prefs; app-originated writes remain in the explicit selection handlers.
- `QuickPanel.kt` reads the saved drive/recup prefs and keeps unknown values nullable rather than inventing a comfort/medium default. The existing `Prefs2` backup keys remain the canonical `vehicle_mode` and `recuperation_mode`; this reporting pass does not change `Prefs2`.

### Logging

The VHAL mode line includes source/trigger, property ID, raw and decoded value, callback/sample/observed timestamps and age, motion context, origin, prefs result, and skip reason. App writes use a separate `mode_write source=app` line with intent time and write/readback status. The source configures a two-second poll and logs callback sample age, but **measured v73 callback/poll latency is unavailable**.

## Acceptance checklist

| Criterion | Source review | Runtime/device evidence |
|---|---|---|
| External drive and recuperation changes are adopted while stationary or moving | **PASS (source)** — both properties are observed independently of motion; policy tests cover both contexts | **NOT VERIFIED** — no v73 device run; v72 log is from older code |
| No intentional 15-second delay; callback/poll latency is surfaced | **PASS (source configuration)** — ON_CHANGE plus 2,000 ms fallback and timestamp/age logging | **NOT VERIFIED** — actual callback support and latency on the target HAL were not measured |
| Missing/invalid VHAL does not overwrite existing prefs | **PASS (source)** — invalid/unavailable decisions skip persistence; corresponding tests are present | **NOT VERIFIED** — tests did not execute |
| Stale app intent cannot overwrite newer system state; no sync loop | **PASS (source)** — app-write tracker, fresh readback, no VHAL write in the reverse-sync entry point | **NOT VERIFIED** — tests did not execute; device race behavior not measured |
| Logs distinguish app vs external VHAL changes and include IDs/raw/decoded/time/context/result | **PASS (source)** — separate `mode_write` and `vhal_mode` formats | **NOT VERIFIED** — no v73 device log was supplied |

## Tests and verification actually obtained

- Test source reviewed: `VehicleModeSyncTrackerTest.kt` (callback, poll, moving/stationary, invalid values, app-write race, stale callback, restart, and loop suppression) and `VehicleModePersistenceContractTest.kt` (wiring, no motion gate, no stale restore path, UI nullable state, IDs, and backup-key contract).
- These are **test definitions/source assertions, not test results**. The earlier `./gradlew :app:testDebugUnitTest --no-daemon` attempt stopped before tests: the sandbox has Java 11 while the wrapper is Gradle 9.1.0 (requires Java 17+); `ANDROID_HOME` is unset and `local.properties` points to a host SDK path unavailable in this sandbox. No successful unit test, build, lint, or device verification is claimed.
