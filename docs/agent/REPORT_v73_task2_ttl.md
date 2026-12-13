# v73 report — Task 2: TTL chain ownership, collision safety, and readback

## Scope and evidence boundary

- This report covers **Task 2 only**; Task 5/CarPlay is excluded.
- Reviewed checkout: `fix/v2`, HEAD `ce4c853c763a54cb1092b3ababc3e83976bbb9df`; it was clean and synchronized with `origin/fix/v2` before report-only edits.
- Main device log `/home/user/uploads/voiceapp3-11.12.2026.log` identifies `run=6d295ea6` as v72 (`versionCode=72`, `versionName=1.0.72`, `commit=dbe6c47`). The verbose `.1.log` contains this run's transport trace. These records describe v72, not the current v73 source.
- Task 2 source change is commit `ae6a54a218ae37c269669eedec6312a8f8b65bab` (`Fix TTL rule ownership readback and diagnostics`). Current source declares v73, but no v73 device result or verified build is available.
- Follow-up host-test work was performed on `fix/v2`; stale `TtlScriptTest` assertions were refreshed in commit `4328e1e` (`Refresh TTL script tests for ownership readback`). The final isolated suite ran against that source/test tree.

## Conclusion

**Source-level safety/readback review: PASS. Selected isolated JVM/JUnit suite: PASS (44 tests). Full Gradle test suite, verified v73 build, and device acceptance: NOT VERIFIED.** The current code recognizes the canonical quoted comment serialization used by `iptables -S`, requires exact ownership evidence, and reports final IPv4/IPv6 readback. The selected host tests cover the quoted-rule regression, foreign/unproven collisions, family conflicts, idempotence, generation guards, and runner serialization using pure JVM code and a fake-shell harness. The v72 log still shows a real collision/pending state in that older run; it does not prove whether that device collision was an owned quoted rule or a genuinely foreign/unproven chain.

## What the v72 log establishes — and what it does not

- In `run=6d295ea6`, the main log contains **9** `TTL_APPLY_RESULT` and **24** `TTL_STATE` entries. At line 17312, v72 reports `chain4=collision chain6=collision`, `rc=0`, `ok=false`, `own_off_reached=false`, and the reason that the `VAPP_TTL` chain's contents did not match the expected rule. A nearby state line (16586) says `desired=true applied=pending`.
- The v72 registry line (16655 in the log) identifies `VAPP_TTL_e9f8a568`. The v72 `TTL_APPLY_RESULT` format does not include the exact serialized `iptables -S` rule lines or the newer per-family ownership/readback hashes. Therefore the log cannot establish whether the collision was caused by canonical quoting or by an actually foreign/different rule.
- The old log is evidence that the v72 operation did not reach confirmed applied state and did not claim success merely from `rc=0`; it is not a device acceptance result for the v73 fix.

## Current source review

### Ownership and the v72 collision diagnosis

- `TtlScript.kt:450–505` normalizes only the exact ownership marker in unquoted, single-quoted, or double-quoted serialized forms. It then requires the remaining body to equal the expected TTL/HL rule exactly. This is the code-level correction described by the regression test: iptables canonicalizes the comment as `--comment "<value>"`, while the earlier matcher only removed the unquoted form.
- Chain ownership is not inferred from the chain name alone. The source requires the exact marker plus expected rule body, or a device-side creation marker tied to registry chain, token/generation, family, and current chain existence for the supported no-comment fallback. Empty, unreadable, unproven, or mismatched chains are retained and diagnosed; an unknown registry refuses table mutation.
- The script checks references across the mangle table, including jump/goto references, before dropping an owned chain. Foreign/unproven chains are not flushed, deleted, overwritten, or adopted merely by name or matching rule text. IPv4/IPv6 ownership is evaluated independently; a conflict in either supported family prevents a partial enable.

### Generations, serialization, and final readback

- `NetworkTtl.kt:374–562` uses a registry-derived chain and durable attempt identity, checks prior attempts, and reports a typed delivery outcome. A lost response remains unknown rather than being treated as applied. `TtlRunner` serializes work and coalesces pending triggers within the process; its own documentation notes that this lock is not inter-process serialization.
- The generated shell has generation guards at mutation points and refuses superseded work (`VAPP_TTL_SUPERSEDED`, exit 90). Mutation commands use `iptables -w 5`/`ip6tables -w 5`.
- `TtlScript.kt:358–430, 1075–1084` emits a final per-family snapshot with ownership decision, snapshot read status, counts and hashed rule/jump signatures, references, token and apply generation. Raw rule bodies are not printed in the structured final trace. `TtlVerify.kt:66+` parses the final snapshot; the regression test verifies that a final mismatch overrides an earlier success marker. `NetworkTtl.kt:567–587` includes those facts in `TTL_APPLY_RESULT` rather than using rc alone.
- `NetworkTtl.kt:880–912` counts only the current registry-derived chain; unreadable/unknown registry is not converted into zero and the legacy `VAPP_TTL` name is not silently treated as current ownership.

## Regression coverage found in source

`TtlOwnershipReadbackRegressionTest.kt` covers: quoted exact owned rules across IPv4/IPv6; idempotent reapplication; wrong TTL retained as foreign; empty chain not adopted/deleted; one-family conflict preventing partial mutation; final snapshot mismatch overriding earlier success; and registry-derived diagnostics. Related executed tests cover argument-safe deletion, family partials, generation guards, runner serialization, and apply/readback tracing.

The first host run exposed six failures in the older `TtlScriptTest.kt`: its static assertions still expected retired iter33 output (`ROUTE_SRC`, `TTL_SANITIZED`, `TTL_ADD_COUNT`, and direct POSTROUTING rules). The tests were updated to the current ownership/readback contract; runtime assertions now use `Iter50Stand` to execute generated scripts with fake `iptables`/`ip6tables`, preserving foreign rules and checking ON reapply/OFF readback. This changed tests only; the Task 2 production behavior was not altered in this follow-up.

## Acceptance checklist

| Criterion | Source review | Host-side tests | v73 device acceptance |
|---|---|---|---|
| Clean-state enable is confirmed only by final readback and can become `applied=true` | **PASS** — exact rule/jump and final snapshot are parsed; rc alone is insufficient | **PASS (isolated)** — generated script/readback/parser tests pass; runner promotion is tested with a synthetic confirmed outcome. `NetworkTtl` Android integration was not compiled by this harness. | **NOT VERIFIED** — no installed v73 build or real table readback |
| Foreign/unproven chain is kept without flush/delete/overwrite | **PASS** — ownership gate retains unknown, empty, and mismatched chains | **PASS (fake iptables)** — wrong-TTL, empty-chain, quoted collision, and family-conflict fixtures preserve foreign state | **NOT VERIFIED** — device kernel/table not exercised |
| Reapply is idempotent and does not duplicate chains/jumps | **PASS** — current ownership/readback flow requires exact state | **PASS (fake iptables)** — repeated ON leaves one chain rule and one jump per supported family | **NOT VERIFIED** — no device run |
| Superseded script cannot mutate after generation changes | **PASS** — generation guards precede mutation sites in generated ON/OFF scripts | **PASS (source-level test)** — `Iter63TtlGuardCoverageTest` passed; no real race was scheduled | **NOT VERIFIED** — no target-device race test |
| Foreign collision is reported without endless churn | **NOT VERIFIED** — a durable `desired=true` conflict can be retried on later real triggers; quiet handling has not been established | **NOT VERIFIED** — the selected suite does not measure repeated trigger cadence | **NOT VERIFIED** — no v73 run measures repeated attempts |

## Verification actually obtained

- The selected subset was compiled with Kotlin `K2JVMCompiler` 2.0.21 (`-jvm-target 11`) and run with JUnit 4.13.2: **`OK (44 tests)`** on the tree containing test-refresh commit `4328e1e`.
- Test classes: `TtlOwnershipReadbackRegressionTest`, `TtlScriptTest`, `TtlRulesTest`, `Iter50TtlArgvTest`, `Iter51TtlFamilyTest`, `Iter63TtlGuardCoverageTest`, `TtlRunnerConcurrencyTest`, and `Iter68TtlApplyTraceTest`. Compiled production subset: `TtlScript.kt`, `TtlVerify.kt`, `TtlRules.kt`, `TtlRunner.kt`, and `Toggles45.kt`, plus `Iter50Stand` and the listed tests.
- `Iter50Stand` runs generated production scripts through the host `/bin/sh` with fake `iptables`/`ip6tables` and an in-memory rule table. It does **not** call the host firewall or an Android device. Some guard/apply-log assertions are source-level or use synthetic runner outcomes; `NetworkTtl` Android integration was not compiled by this harness.
- Full `./gradlew :app:testDebugUnitTest`, APK build, and lint remain **NOT VERIFIED**. Gradle 9.1.0 needs JVM 17+, while this environment has Java 11 only. The configured SDK path is host-specific/unavailable; `/home/user/android-sdk` has platform-tools/licenses but no installed platforms/build-tools.
- No v73 installation, real device-side `iptables`/`ip6tables` readback, packet TTL measurement, or CI workflow result is claimed.
