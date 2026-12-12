# v73 report — Task 5: CarPlay animation stutter/delay

**Prepared:** 2026-10-22
**Scope:** Task 5 only — investigate reported CarPlay animation delay/stutter while preserving attach, reconnect, Surface, and lifecycle behavior.

## Conclusion and evidence boundary

**The reported stutter's root cause and any performance improvement are NOT VERIFIED.** Source review confirmed a synchronous service-discovery query that ran during Activity creation; the Task 5 source change moves that lookup to `CarplayHost` and adds bounded diagnostics. That finding is not evidence that the lookup caused the animation issue. The reviewed v72 log set contained no `CARPLAY`/`CarPlay` events, and no head-unit baseline, instrumented run, frame-rate measurement, or before/after comparison is available.

The pure-JVM CarPlay suite now passes **22 tests**. These exercise the Android-free policy, recovery, metrics, and coordinator state machines; they do not execute `CarplaySurfaceHost`, Android callbacks, Binder/EGL behavior, or the Geely head unit. Full Gradle unit tests, lint, assembly, and hardware acceptance remain **NOT VERIFIED**.

## Repository and reference evidence

- Before this report/test follow-up, `fix/v2` was fetched and the local source baseline `c819fc87314cbf1218d861bf1b1efc23f4767b9a` matched the fetched remote branch. The working tree then contained only the two Task 5 test corrections described below.
- Comparison target: `/home/user/.cache/capy-reference`, commit `e39777c11c8eed28d1fd4af108d725525e270300`.
- Both projects gate renderer attachment on lifecycle/session readiness and serialize ordinary CarPlay host work. The reference uses Flutter `TextureRegistry` / `SurfaceTextureEntry`; this app uses a native `TextureView` overlay above a WebView. Flutter texture ownership/release behavior was **not** transplanted.
- A source difference remains a hardware risk: capy's pause handler reconciles synchronously on its caller, whereas this app queues pause detach/reconcile to `CarplayHost` so a slow synchronous OEM Binder/EGL operation cannot block the Activity main thread. The ordering trade-off has not been checked on the Geely unit.
- No explicit Choreographer/frame-rate pacing path was identified in the compared CarPlay paths. The local periodic heartbeat remains disabled (`HEARTBEAT_MS=0`); capy's 10-second heartbeat was not re-enabled.

## Source finding and Task 5 implementation

- Before the source change, `CarplaySurfaceHost` initialized availability by calling `serviceAvailable()` in a property initializer. `ProjectionRenderBridge` is created during `MainActivity.onCreate`, so the synchronous `PackageManager.queryIntentServices()` lookup ran on the main thread. This is a confirmed main-thread lookup, **not a confirmed animation-stutter cause**.
- Source commit `c819fc87314cbf1218d861bf1b1efc23f4767b9a` defers availability lookup to `bindOnHost()` on `CarplayHost`, logs lookup duration, and includes a guard diagnostic for an accidental main-thread query.
- The same source change adds edge/state diagnostics for render-session and connection generations, lifecycle transitions, callback enqueue/dispatch queue delay and thread, Surface generations/retirement, and synchronous RPC duration/timeouts. Frame events are aggregated rather than logged individually.
- Fixed-memory windows aggregate TextureView update intervals and long gaps, projection-geometry enqueue-to-dispatch/process timing, and `Window.FrameMetrics` frame/stage durations and listener drops. The Window listener is scoped to active/resumed CarPlay and uses a dedicated handler thread. Instrumentation overhead has not been measured.
- Geometry is refreshed on layout/size/tab changes; available source evidence does not establish that geometry callbacks occur on every animation frame. Geometry processing duration measures the bridge handler body, not the whole Android layout traversal.

## Test investigation and results

The first isolated run compiled the targeted pure-JVM sources but reported **9 tests, 2 failures**. Inspection showed both failures were test expectation/input defects; no production code change was justified:

1. `CarplayFrameMetricsTest.geometryLatencyWindowBucketsQueueDelayAndIgnoredGeometryEvents` used tiny values such as `50L` for timestamps even though the production bucket threshold is `50_000_000L` nanoseconds. Its `queueOver50Ms` expectation therefore did not match its test data. The test now uses monotonic nanosecond timestamps spanning a 100 ms aggregation window and checks the 50 ms bucket with the corresponding nanosecond values.
2. `CarplayRenderCoordinatorTest.reconnectAndScreenSurfaceEdgesDetachBeforeEachReattach` omitted the initial `detach` before a takeover. `CarplayRenderCoordinator` deliberately performs `detach()` before every `TAKE_OVER`; release edges also detach. The expected call sequence now records those detach-before-attach operations. Production behavior was not changed.

After those corrections, the targeted run passed **9/9**, and then all Android-free Kotlin sources and tests in the CarPlay package were compiled and run directly with Kotlin/JUnit: **22/22 passed**. The six executed test classes were `CarplayAttachPolicyTest`, `CarplayContractTest`, `CarplayFrameMetricsTest`, `CarplayFrameRecoveryMarkerTest`, `CarplayFrameRecoveryPolicyTest`, and `CarplayRenderCoordinatorTest`.

Exact shell used for the full pure-JVM run (from the repository root):

```bash
set -e
GRADLE_LIB=$(find "$HOME/.gradle/wrapper/dists/gradle-9.1.0-bin" -type d -path '*/gradle-9.1.0/lib' -print -quit)
JUNIT=/home/user/toolchains/jars/junit-4.13.2.jar
HAMCREST=/home/user/toolchains/jars/hamcrest-core-1.3.jar
STDLIB="$GRADLE_LIB/kotlin-stdlib-2.2.0.jar"
CP="$STDLIB:$JUNIT:$HAMCREST"
OUT=/tmp/task5-carplay-jvm-all
rm -rf "$OUT" && mkdir -p "$OUT"
java -cp "$GRADLE_LIB/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 11 -classpath "$CP" -d "$OUT" \
  $(find app/src/main/kotlin/com/timhss/capyenergy/carplay -maxdepth 1 -type f -name '*.kt' ! -name 'CarplaySurfaceHost.kt' -print | sort) \
  $(find app/src/test/java/com/timhss/capyenergy/carplay -maxdepth 1 -type f -name '*.kt' -print | sort)
java -cp "$OUT:$CP" org.junit.runner.JUnitCore \
  com.timhss.capyenergy.carplay.CarplayAttachPolicyTest \
  com.timhss.capyenergy.carplay.CarplayContractTest \
  com.timhss.capyenergy.carplay.CarplayFrameMetricsTest \
  com.timhss.capyenergy.carplay.CarplayFrameRecoveryMarkerTest \
  com.timhss.capyenergy.carplay.CarplayFrameRecoveryPolicyTest \
  com.timhss.capyenergy.carplay.CarplayRenderCoordinatorTest
```

JUnit output: `OK (22 tests)` using JUnit 4.13.2. The Kotlin compiler was the cached Kotlin 2.2.0 compiler from the Gradle 9.1.0 distribution, with Java 11 target bytecode. `CarplaySurfaceHost.kt` was intentionally excluded because it depends on Android/OEM APIs.

## Android build and runtime verification

The following repository commands were attempted; each stopped before project tasks ran because the environment has OpenJDK 11 while Gradle 9.1 requires Java 17 or later:

- `./gradlew :app:testDebugUnitTest` — **NOT VERIFIED** (JVM prerequisite failure; no Gradle tests executed).
- `./gradlew :app:assembleDebug` — **NOT VERIFIED** (same prerequisite failure; no APK result).
- `./gradlew :app:lintDebug` — **NOT VERIFIED** (same prerequisite failure; no lint result).

`ANDROID_HOME`/`ANDROID_SDK_ROOT` are unset, and `local.properties` points to `/Users/aleks/Library/Android/sdk`, which is unavailable here. No emulator or head unit was tested.

## Acceptance checklist

| Criterion | Result | Evidence / limitation |
|---|---|---|
| Compare lifecycle, host-thread, callback, Surface ownership, and reconnect design against capy without copying Flutter texture behavior | **PASS (source review)** | Structural comparison recorded above; no Flutter ownership code transplanted. |
| Remove the confirmed synchronous service lookup from Activity creation | **PASS (source-level change)** | Lookup is deferred to `CarplayHost`; this does not prove it caused the reported stutter. |
| Exercise pure lifecycle/reconnect/Surface coordinator and metrics logic | **PASS (pure JVM)** | 22 tests pass across six Android-free CarPlay test classes. |
| Full Android Gradle unit-test suite, debug assembly, and lint | **NOT VERIFIED** | Gradle 9.1/JDK 17+ requirement is unmet; Android SDK is unavailable. |
| Establish root cause of the reported animation stutter or prove performance improvement | **NOT VERIFIED** | No usable CarPlay event log, head-unit timing sample, or before/after measurement. |
| Confirm no freezes and validate attach/reconnect/pause/Surface ordering on Geely hardware | **NOT VERIFIED** | No head-unit/emulator test was performed. |
| Measure diagnostic overhead | **NOT VERIFIED** | No instrumented-device run or overhead comparison. |
| Keep unrelated HVAC, preferences/backup, status-bar controls, and JIT behavior out of scope | **PASS (changed-file review)** | Task 5 changes are limited to CarPlay source/tests, this report, and the handoff. |

## Files in the Task 5 change set

Source/instrumentation commit `c819fc87314cbf1218d861bf1b1efc23f4767b9a`:

- `AGENT_HANDOFF.md`
- `app/src/main/java/com/example/voiceapp3/ui/CarplayUiFrameMetricsMonitor.kt`
- `app/src/main/java/com/example/voiceapp3/ui/ProjectionRenderBridge.kt`
- `app/src/main/kotlin/com/timhss/capyenergy/carplay/CarplayFrameMetrics.kt`
- `app/src/main/kotlin/com/timhss/capyenergy/carplay/CarplaySurfaceHost.kt`
- `app/src/test/java/com/timhss/capyenergy/carplay/CarplayFrameMetricsTest.kt`
- `app/src/test/java/com/timhss/capyenergy/carplay/CarplayRenderCoordinatorTest.kt`

Report/test follow-up:

- `docs/agent/REPORT_v73_task5_carplay.md` (this report)
- `AGENT_HANDOFF.md` (status and verification record updated)
- `app/src/test/java/com/timhss/capyenergy/carplay/CarplayFrameMetricsTest.kt` (time-unit-consistent test data)
- `app/src/test/java/com/timhss/capyenergy/carplay/CarplayRenderCoordinatorTest.kt` (correct takeover call-order expectation)

## Required next validation

With Java 17+ and the Android SDK configured, run the three Gradle commands above. Then on the Geely head unit, capture baseline and instrumented logs and exercise first attach/frame, duplicate connect, Binder reconnect, Surface replacement, background/foreground, pause/detach ordering, and repeated UI transitions. Compare frame/queue/RPC aggregates, check for freezes, and assess diagnostic overhead. Do not claim a root cause or a performance improvement until those measurements exist.
