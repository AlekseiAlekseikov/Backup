# v73 — Task 2 M1: typed VHAL readback for DRIVE/RECUP

Date: 2026-10-22

Branch: `fix/v2`

Code commit: `03d83b79c70224d3d2205296c3a71d028f79d136` (`Add typed VHAL readbacks for vehicle modes`)

## Scope and evidence boundary

- Under the current task numbering, **Task 2 is DRIVE/RECUP mode persistence**. Task 4 / TTL is separate and was not changed here.
- M1 acceptance: use a typed VHAL readback with the HAL status, area, actual VHAL sample timestamp and distinct app read timestamp; persist a usable recognized mode to the existing canonical key; leave prefs unchanged for unavailable/error/invalid/unknown or out-of-order observations.
- The current EX2 property IDs and global area 0 are retained from the app's existing implementation. No legacy IDs or behavior were copied from the reference APK.
- This report distinguishes the targeted JVM test result from full Android integration/build/device verification. No APK or target-head-unit result is claimed.

## Implementation

- `VehicleIntReadback` carries raw INT32 value, VHAL `sampleTimestampNanos`, app `readTimestampNanos`, status, area, error, and diagnostic age. `VehiclePropertyHelper.getVehicleIntPropertyReadback()` obtains an `Int` `CarPropertyValue`, preserves its timestamp/status/area and maps unavailable status, null value, manager absence, or exceptions to error readbacks. The existing HVAC-facing helper remains available as an adapter.
- `DriveModeHandler` and `RecupModeHandler` pass typed readbacks to mode synchronization. Polling reads both properties through the same typed helper. An ON_CHANGE callback triggers a current `getProperty` readback; the callback payload is retained as diagnostic evidence, not used as the value to persist.
- `VehicleModeReadback` rejects missing status/value, wrong area, non-positive timestamps, sample timestamps later than the app read, and helper-reported errors. Unrecognized numeric mode values are rejected by the existing `VehicleModeModel` mapping.
- `VehicleModeSyncTracker` requires an explicit VHAL sample timestamp and never falls back to the app read time. It rejects a sample whose timestamp is not newer than the last accepted sample for that property. A successful current readback has **no hard max-age cutoff**: age is logged, while ordering uses the actual VHAL sample timestamp. Callback age is diagnostic; because callback handling rereads current VHAL state, no separate 30-second event-age filter was added.
- In the VHAL-to-prefs path, only accepted recognized values can update the existing keys `vehicle_mode` and `recuperation_mode`. That path does not write mode values back to the car. Existing app SET behavior, backup keys, and TTL behavior were not changed.
- Mode logs now distinguish sample time from read time and include status, area, age, decision, and whether prefs were retained or updated. App SET logs no longer label app observation time as a VHAL sample time.

## Tests and verification

### Targeted JVM tests — PASS

The Android-free mode sources and test classes were compiled and run in a temporary isolated Gradle/Kotlin JVM harness using the current repository sources. Result: **26 tests, 0 failures, 0 errors, 0 skipped**.

| Test class | Result |
|---|---:|
| `VehicleModeSyncTrackerTest` | 10/10 |
| `VehicleModeReadbackTest` | 3/3 |
| `VehicleModePersistenceContractTest` | 7/7 |
| `VehicleModeModelTest` | 6/6 |

Coverage includes non-increasing/out-of-order samples, missing sample timestamp not being replaced by app read time, invalid/error/area/timestamp readbacks, unknown raw values, and an old-but-successful current snapshot remaining usable. The persistence contract tests inspect the actual app source wiring and canonical keys.

`git diff --check`: **PASS** before code commit.

### Full Android module / device — NOT VERIFIED

- The attempted app-module `testDebugUnitTest` stopped at `:app:compileDebugAidl` before running its tests. Gradle could not resolve `com.alekseikov.geelytools.geelytools_telemetry:flutter_release:1.0`; the configured `repo.spring.io/plugins-release` request returned **HTTP 401**.
- No full Android app build, APK, install, or vehicle-HAL/device test is claimed. These require the unavailable Flutter telemetry artifact and subsequent target-device validation.

## Acceptance summary

| Criterion | Targeted/source result | Full app/device result |
|---|---|---|
| Typed status/area/raw/sample/read timestamps flow through poll, app readback, and callback reconciliation | **PASS** — implementation and source-contract tests | **NOT VERIFIED** — full Android task blocked by dependency resolution |
| Invalid, unavailable, unknown, or out-of-order observations retain existing prefs | **PASS** — validator/tracker regression tests and source-contract tests | **NOT VERIFIED** on target VHAL |
| A successful current snapshot is not rejected solely for age; VHAL sample time is not replaced with app read time | **PASS** — tests and explicit required sample timestamp in tracker | **NOT VERIFIED** on target VHAL |
| Correct canonical mode keys remain in use; no VHAL reverse write loop is introduced | **PASS** — source-contract tests | **NOT VERIFIED** in a built app |

---
