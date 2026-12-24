# Task 5 — LOCK_SOUND: безопасно разрешить зависший late shell

## Scope and provenance

- Working checkout: `/home/user/voiceapp3_task5_lock_sound_resume_recovered`
- Branch: `fix/v2`
- Audited base: local `HEAD` and freshly fetched `origin/fix/v2` both equal `7964562379d2893f1650d9329f06c8c4f5f6b695`.
- Scope is only the exact Task 5 heading above. No Task 1–4 or Task 6 implementation files were changed.

## Exact source/test inventory before this handoff

Six modified tracked files:

1. `app/src/main/java/com/example/voiceapp3/tools/AdbClient.kt`
2. `app/src/main/java/com/example/voiceapp3/tools/LockSound.kt`
3. `app/src/main/java/com/example/voiceapp3/tools/ScriptDelivery.kt`
4. `app/src/test/java/com/example/voiceapp3/tools/Iter54DeliveryTest.kt`
5. `app/src/test/java/com/example/voiceapp3/tools/Iter61SoundEvidenceTest.kt`
6. `app/src/test/java/com/example/voiceapp3/tools/Iter62SoundRecoveryTest.kt`

One untracked Task 5 test:

- `app/src/test/java/com/example/voiceapp3/tools/V74LockSoundLateShellSafetyTest.kt`

This handoff is the only additional file intended for the Task 5 commit. The pre-existing root `AGENT_HANDOFF.md` describes CarPlay and is deliberately untouched.

## Diff summary

- `ScriptDelivery.kt`: bounded NUL-preserving exact-argv `/proc` scan; fail-closed marker reads; durable prepared transport; no-clobber script/sidecar creation; retained evidence for durable results; durable payload rc is taken only from strict read-only `.done` reconciliation, never from payload-authored stdout markers.
- `AdbClient.kt`: prepared evidence-retention policy now follows `Prepared.preserveEvidence` instead of a name-specific `lock_bind` rule.
- `LockSound.kt`: late-shell recovery fence; read-only/fail-closed journal and legacy archive path; durable observer, bind, restore, and staging-writer delivery; no automatic cleanup of scripts, markers, staging WAV, or its `.b64` sidecar; OFF stays unknown until independent observer terminal and stock mount readback. Reconcile log now describes policy, not falsely claiming read-only execution.
- Iter54/61/62 tests: source/fixture expectations aligned to the Task 5 durable transport.
- V74 tests: exact argv, wrapper lifecycle, late-shell fence, incomplete scans, error-looking/fake terminal output, strict `.done`, journal/archive policy, staging collisions/retention, and OFF gating.

## Acceptance matrix — source/available host tests

| Current Task 5 criterion | Source behavior | Available evidence | Status |
|---|---|---|---|
| Exact token/path scan and shell lifecycle | NUL-delimited argv tokens are compared exactly; `.started`/`.done` are format-checked; scan is bounded by entries, per-cmdline and aggregate bytes. | V74 unrelated substring, exact wrapper argument, real shell lifecycle, marker-format and limit cases. | PASS (host/source) |
| Active late shell holds recovery fence | `LockOp.reconStep` returns `late_shell_active` before observer/restore; aggregate gate blocks competing bind and OFF publication. | V74 active shell test asserts zero observes/restores; active, absent-started, and incomplete scans remain unresolved. | PASS (host/source) |
| Quiescence requires complete scan plus independent mount facts | Quiescence requires exact `.started` presence and a complete negative process scan; mount observer is used before declaring stock or restoring an owned layer. | V74 quiescence/readback tests and existing Iter61/62 recovery tests. | PASS (host/source) |
| Payload output cannot replace delivery status | Durable delivery does not infer NotSent from an error-looking line and does not accept stdout terminal text as payload rc; `.done` must be read back exactly. | V74 payload prints `ERR_SCRIPT_UPLOAD` and a fake `rc=0` terminal line but exits 7; result and `.done` both resolve to rc=7. | PASS (host shell) |
| Journal/legacy archive fail closed; no automatic migration/overwrite | Production read path checks no-follow presence/type, rejects corrupt marker/archive and nonempty legacy input, validates an existing `.migrated` archive read-only; reconciliation no longer calls repair/migrate helpers. | V74 source assertions cover disabled repair/migration, legacy blocking and archive read-only validation. Repo search found no production callsites for the retained legacy migration/repair helper definitions. | PASS (source contract; Android integration NOT VERIFIED) |
| Staging path does not overwrite existing evidence | Existing WAV/`.b64` paths and symlinks are rejected; both payload and decoded WAV use no-clobber redirection. | V74 source assertions; local `/bin/sh` spot check confirmed existing sentinels remain unchanged and successful `.b64` remains present. | PASS (source + host shell spot check) |
| Evidence is retained and address/reason logged | All LOCK_SOUND prepared bind/restore/observer/staging calls set `preserveEvidence=true`; durable `ScriptDelivery` branches do not call cleanup. LockSound contains no `rm -f`, `delete()`, cleanupStage, or `ScriptDelivery.cleanCommand` call. Retention logs include operation phase/path/reason; stage log includes WAV and `.b64` paths. | V74 successful durable run checks `.sh`, `.started`, `.done` retention; source assertions cover production callsites and retention. | PASS (host/source) |
| OFF is not reported confirmed before independent readback | OFF verification bit is cleared on intent/unknown; `appliedState` returns unknown until a durable observer is terminal and all requested targets read back stock. | V74 OFF/status/source checks; observer payload rc and per-target details are required. | PASS (host/source) |

Generic non-durable delivery still has its pre-existing cleanup helpers for non-LOCK_SOUND consumers. LOCK_SOUND production callsites use the durable prepared flag; no automatic cleanup helper is called from LockSound.

Task 5 events use `AppLog.i/w/e` through the existing primary AppLog sink (`voiceapp3.log`); paths/reasons are included in evidence and reconciliation events. This host subset does not re-test Android log-file rotation/export.

## Exact standalone compile/test command

Run from the checkout root. The compiler compiled exactly these ten Kotlin sources: `ScriptChunker.kt`, `MountInfo.kt`, `LockOp.kt`, `LockMountScripts.kt`, `ScriptDelivery.kt`, `RealShellDevice.kt`, `V74LockSoundLateShellSafetyTest.kt`, `Iter54DeliveryTest.kt`, `Iter61SoundEvidenceTest.kt`, and `Iter62SoundRecoveryTest.kt`. `LockSound.kt` and `AdbClient.kt` were read by source assertions but were **not** Android-compiled by this standalone command.

```sh
set -eu
GRADLE_LIB=/home/user/.gradle/wrapper/dists/gradle-9.1.0-bin/9agqghryom9wkf8r80qlhnts3/gradle-9.1.0/lib
STDLIB="$GRADLE_LIB/kotlin-stdlib-2.2.0.jar"
CP="$STDLIB:/home/user/toolchains/jars/junit-4.13.2.jar:/home/user/toolchains/jars/hamcrest-core-1.3.jar"
OUT=/tmp/task5-related-tests
rm -rf "$OUT" && mkdir -p "$OUT"
java -cp "$GRADLE_LIB/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 11 -classpath "$CP" -d "$OUT" \
  app/src/main/java/com/example/voiceapp3/tools/ScriptChunker.kt \
  app/src/main/java/com/example/voiceapp3/tools/MountInfo.kt \
  app/src/main/java/com/example/voiceapp3/tools/LockOp.kt \
  app/src/main/java/com/example/voiceapp3/tools/LockMountScripts.kt \
  app/src/main/java/com/example/voiceapp3/tools/ScriptDelivery.kt \
  app/src/test/java/com/example/voiceapp3/tools/RealShellDevice.kt \
  app/src/test/java/com/example/voiceapp3/tools/V74LockSoundLateShellSafetyTest.kt \
  app/src/test/java/com/example/voiceapp3/tools/Iter54DeliveryTest.kt \
  app/src/test/java/com/example/voiceapp3/tools/Iter61SoundEvidenceTest.kt \
  app/src/test/java/com/example/voiceapp3/tools/Iter62SoundRecoveryTest.kt
java -cp "$OUT:$CP" org.junit.runner.JUnitCore \
  com.example.voiceapp3.tools.V74LockSoundLateShellSafetyTest \
  com.example.voiceapp3.tools.Iter54DeliveryTest \
  com.example.voiceapp3.tools.Iter61SoundEvidenceTest \
  com.example.voiceapp3.tools.Iter62SoundRecoveryTest
```

Latest actual result: `OK (46 tests)` (48.671 seconds). `git diff --check` was clean.

## NOT VERIFIED / publication boundary

- Android Gradle build and Android unit tasks: **NOT VERIFIED**. Environment has OpenJDK 11 only (Gradle 9.1 requires JDK 17+) and `/home/user/android-sdk` contains `platform-tools` but no Android platforms/`android.jar`.
- Full `LockSound.kt` Android compilation: **NOT VERIFIED**; earlier partial K2 attempt used incomplete Android classpath and is not a build.
- Geely/vehicle/device acceptance: **NOT VERIFIED**.
- No Task 6 work was started.
