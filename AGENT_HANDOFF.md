# Agent handoff — Task 2 (TTL) only

- Repository: `/home/user/voiceapp3_v73_fixv2`; branch `fix/v2`; local HEAD and `origin/fix/v2` both `e9222f67e13185a5976eb61c41645ece38164b7d` at last check.
- Active scope: only Task 2, TTL ownership/readback. Do not start Tasks 3–5. Do not install on the head unit. No commit or push has been made for this work.
- User acceptance focus: parse quoted/unquoted iptables comment-marker readback; prove exact owned rule structure rather than chain-name/TTL similarity; never mutate a foreign/wrong-TTL chain; use registry-derived chain in diagnostics; verify IPv4/IPv6 idempotence and cross-family safety; report privacy-safe structured readback; do not claim `rules_restored=yes` from counts alone.

## Current changes

- `app/src/main/java/com/example/voiceapp3/tools/TtlScript.kt`
  - Normalizes quoted, single-quoted and unquoted serialized ownership markers, then requires exact remaining rule body.
  - Preserves empty/unproven/foreign chains; ownership remains family-specific.
  - After a no-comment chain is created and its device-side marker is read back, updates that same run's family-specific named-ownership state so final readback can verify the created rule.
  - Emits `TTL_RULE_READBACK` with registry chain/token/apply generation, per-family ownership basis/reason, counts, hashed rule/jump signatures, read state and references. Raw rule bodies are not included. iptables reads/mutations use bounded `-w 5` waits.
- `app/src/main/java/com/example/voiceapp3/tools/TtlVerify.kt`
  - Parses the registry-derived identity and structured snapshot; a final count mismatch or unreadable snapshot prevents success. Registry chain can be supplied as fallback if output omitted the identity.
- `app/src/main/java/com/example/voiceapp3/tools/NetworkTtl.kt`
  - Carries parsed facts into `TTL_APPLY_RESULT`, including chain/token/generation, ownership basis/reason, counts, signatures, references and read status.
  - `ttlRuleCounts()` reads only the current registry-derived chain; unknown registry returns `(-1,-1)`, absent registry returns `(0,0)`, and legacy `VAPP_TTL` is not treated as the current installation.
  - Boot `rules_restored=yes` now requires the verifier-confirmed final ON result, not positive candidate counts.
- `app/src/main/java/com/example/voiceapp3/tools/TtlRules.kt`
  - Allows boot diagnostic to receive the verified result separately from candidate counts.
- Tests changed/added:
  - `app/src/test/java/com/example/voiceapp3/tools/TtlOwnershipReadbackRegressionTest.kt`
  - `app/src/test/java/com/example/voiceapp3/tools/TtlRunnerConcurrencyTest.kt`
  - `Iter55TtlTest.kt`, `Iter68TtlApplyTraceTest.kt`, `TtlRulesTest.kt`

## Verification

- Final offline TTL harness: `./gradlew -p /tmp/voiceapp3-ttl-tests test --offline --no-daemon` — **116 tests passed, 0 failed**. It compiles the pure-JVM production pieces and runs generated `TtlScript` with fake iptables/ip6tables plus ownership/readback, family conflict, idempotence, runner concurrency, stale-generation and delivery-outcome tests. `NetworkTtl.kt` is used as source text by a few checks, not compiled in this harness.
- Final `git diff --check` passed; branch remains `fix/v2`, and local/remote HEAD are equal at the task-1 commit. TTL changes remain uncommitted.
- `./gradlew :app:compileDebugKotlin --offline --no-daemon` was attempted and stopped during Android project configuration: SDK location not found; `local.properties` points to a missing SDK directory. Therefore Android compilation, full root unit tests, device behavior and real iptables behavior remain **NOT VERIFIED**.
- Next verification step: run `git diff --check`, then use CI or a host with a valid Android SDK to run `:app:compileDebugKotlin` and the app TTL/unit tests. Do not describe that build as passed until it actually runs.

## Scope and safety

- No head-unit install; no tasks 3–5; no commit/push.
- The offline fake-iptables harness is not evidence about the real vehicle kernel or on-device shell/permissions.
- No HVAC, backup/prefs, status-bar or non-TTL source changes are intended.
