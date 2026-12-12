# v73 report — Task 3: LOCK_SOUND journal recovery and terminal bind/restore outcomes

## Scope and evidence boundary

- This report covers **Task 3 only**; Task 5/CarPlay is excluded.
- Reviewed checkout: `fix/v2`, HEAD `ce4c853c763a54cb1092b3ababc3e83976bbb9df`; it was clean and synchronized with `origin/fix/v2` before report-only edits.
- Task 3 implementation commit: `88659d9a55b34cb6b3d61091d750e69e32100c2a` (`Fix LOCK_SOUND recovery and journal evidence`). The current Gradle source declares v73, but no v73 build or device run was verified.
- The supplied main log's `run=6d295ea6` is v72 (`versionCode=72`, `versionName=1.0.72`, `commit=dbe6c47`). It is symptom evidence for the older build only.

## Conclusion

**Source-level recovery and outcome handling: PASS with one evidence-retention finding. Unit-test execution and v73 device acceptance: NOT VERIFIED.** Current code distinguishes transport delivery, possible shell execution, terminal completion, mount readback, restore outcome, and durable journal state. It archives/validates corrupted journal bytes and blocks a competing bind on unresolved history. However, the literal standing instruction not to delete old LOCK_SOUND operation evidence is **not fully met**: after a durable terminal bind is confirmed, the code removes that bind attempt's remote script and `.started`/`.done` files. The append-only journal row and corruption archive remain, but the temporary terminal artifacts do not.

## What the v72 log establishes

- At main-log line 18184, v72 reports `LOCKSOUND_JOURNAL_CLEANUP action=recovery_linked ... repair_path=none`.
- The same run later reports `LOCK_SOUND_STATE desired=true applied=unknown` with `late_shell_possible` (line 18834), and `applied=pending` with `outcome_unknown:stdout_lost_may_have_run` (line 19234). Other v72 entries show unresolved restore/late-shell fences.
- These lines show that the v72 device run did not prove the bind/restore terminal outcomes. They do not show how the current v73 code behaves. Also, `repair_path=none` is not inherently a success: current code deliberately uses it on refused/unproven repairs; a verified no-write path is named `verified_no_rewrite`.

## Current source review

### Journal repair and identity

- `LockOp.kt:610–695, 742–966` archives original corrupted journal bytes, validates archive hashes and marker identity, checks expected/found identities, and uses atomic replacement plus readback for a justified boundary repair. A prefix or marker mismatch is refused without rewriting the active file. The boundary repair path is named `legacy_append_boundary`; a verified no-write pass with an existing marker is named `verified_no_rewrite`.
- `LockSound.kt:1582–1614` emits structured cleanup/repair diagnostics and keeps bind blocked when cleanup or recovery linking is not confirmed. `appendOp`/`finishOpJournal` (lines 1618–1668) append per-operation rows and confirm the full significant identity by reading the journal back; a new bind is not sent if its planned row is unconfirmed.
- Each operation retains its own ID, generation, targets, staging path, bind evidence path, and restore evidence path. `ioGate` serializes bind/restore/reconcile operations within this process.

### Delivery, terminal state, and mount proof

- `ScriptDelivery` provides typed `NotSent`, `Unknown`, and `Finished` outcomes. `LockOp.parseEvidence` (LockOp.kt:77–113) does not collapse missing/unreadable `.started`/`.done` data into a terminal result. A completed outcome requires a `.done` value of `rc=<number>`; a complete process scan with no matching process is separately represented as quiescence, not success.
- A lost bind response is journaled as `UNDEFINED` with its evidence address and is not retried blindly. `LockSound.kt:1115–1149` distinguishes typed transport outcomes. A bind can become `applied=true` only after per-target verified mount facts and confirmed durable `DONE`; the source explicitly does not equate `MOUNTED_OK` text or transport rc alone with applied state (`LockSound.kt:1200–1280`).
- `LockOp.reconStep` (LockOp.kt:1269+) gates restore on bind terminal or positive quiescence evidence, then evaluates prior restore evidence. Restore identity is prepared and persisted before handoff; a `restore_handoff` phase is appended before sending. Unknown restore outcome is kept unresolved and fences another restore/bind. A terminal restore plus per-target stock readback is required to close the operation (`LockSound.kt:1961–2084`, `LockOp.kt:1269–1515`).
- Read-only reconciliation uses the chunked detailed transport and refuses partial/lost stdout as readback (`LockSound.kt:1961–1984`). A bounded, deduplicated delayed reread is limited to three per operation; it is read-only. If evidence never becomes readable or terminal, the safe result can remain unresolved and require a later real event or explicit owner resolution—current code does not claim that every unknown can be automatically cleared.

### Evidence retention finding

- `LockSound.cleanupCommittedBindEvidence` (`LockSound.kt:1831–1864`) calls `ScriptDelivery.cleanCommand(path)` after durable `DONE` is confirmed (bind success path around line 1240; reconcile path around 2110). `cleanCommand` defaults to `withTerminal=true` and removes the remote script, `.started`, and `.done` artifacts (`ScriptDelivery.kt:531–543`). This is guarded by a strict operation-path whitelist and only follows durable terminal accounting; it does **not** erase the append-only journal row or corruption archive.
- Nevertheless, because the stated user constraint is to preserve old LOCK_SOUND operation evidence, this is recorded as **FAIL under the literal keep-all-evidence requirement**. The current report-only request did not authorize changing that behavior. If “old evidence” was intended to mean only unresolved/nonterminal evidence, the source does retain those until durable resolution, but that narrower interpretation must not be silently assumed.

## Regression coverage found in source

- `Iter60SoundAttemptTest.kt` covers crash-before/after-send distinctions, one-attempt terminal identity, bounded reread behavior, journal confirmation, and failed evidence transport.
- `Iter61SoundEvidenceTest.kt` covers absent vs unknown start marker, malformed terminal, complete/incomplete process scan, handoff contradictions, and bind gating.
- `Iter62SoundRecoveryTest.kt` covers prepared/no-handoff recovery, unknown restore with quiescence and owned readback, terminal closure, and generation/desired changes.
- `V71LegacyLockJournalRepairTest.kt` covers archive-backed append-boundary repair, refusal on mismatched archive prefix, marker hash mismatch, and production repair telemetry. These are **test definitions/source assertions, not executed test results**.

## Acceptance checklist

| Criterion | Source review | Runtime/device evidence |
|---|---|---|
| Journal corruption repair preserves original bytes/archive and refuses identity mismatch | **PASS (source/test design)** — archive validation, atomic rewrite/readback, and fail-closed mismatch tests exist | **NOT VERIFIED** — tests not executed; no v73 device recovery trace |
| A new bind is gated on prior recovery; terminal evidence allows safe progress | **PASS (source/test design)** — recovery gate blocks unresolved/conflict and typed terminal/quiescence paths are modeled | **NOT VERIFIED** — no executed test/device trace |
| Applied ON requires all expected target facts plus durable DONE | **PASS (source)** — one verified fact per expected target and confirmed journal terminal are required | **NOT VERIFIED** — no current device MOUNT_FACT/MOUNTED_OK + durable-DONE sequence |
| Unknown stdout/restore is neither success nor blind retry; sufficient evidence can resolve it | **PASS (source/test design)** — typed outcomes, evidence reread, attempt identity, and readback gates exist | **NOT VERIFIED** — no v73 terminal recovery observed; permanently unreadable evidence remains unresolved by design |
| No endless v72-style `repair_path=none`/restore-unknown loop on the target | **NOT VERIFIED** — current code labels verified no-write repair distinctly and bounds delayed rereads, but live recovery was not performed |
| No old LOCK_SOUND evidence is deleted or overwritten | **FAIL (static finding, literal constraint)** — terminal bind delivery artifacts are removed after durable DONE, although the journal row and corruption archive remain |

## Verification actually obtained

- Reviewed current `LockOp.kt`, `LockSound.kt`, `ScriptDelivery.kt` and the regression test sources listed above; no device-side bind/restore or journal operation was executed in this pass.
- The earlier Gradle test attempt stopped before test execution: Java 11 is installed, Gradle 9.1.0 requires Java 17+, `ANDROID_HOME` is unset, and `local.properties` points to a host SDK path unavailable in the sandbox. No successful unit test, build, lint, or v73 installation is claimed.
