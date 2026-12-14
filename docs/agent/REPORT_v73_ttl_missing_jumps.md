# v73 follow-up — missing IPv4/IPv6 POSTROUTING jumps

## Scope and conclusion

This is the Task 4 follow-up for the incident where owned TTL/HL chains were present but the expected `POSTROUTING` jumps were absent. It is separate from `REPORT_v73_task4_jit.md`.

**Incident final state: confirmed from the supplied log. Root cause: NOT ESTABLISHED. Production iptables behavior: NOT CHANGED. Diagnostic instrumentation and regression coverage were added, but tests, Android build, and device acceptance remain NOT VERIFIED.** The new trace is intended to identify the failed phase on a fresh run; it is not evidence about the earlier device execution.

- Code commit: `1b8de60142fa9e27498bbb23f7c655c91221d2e3` (`Add TTL apply phase trace diagnostics`).
- Build-marker commit: `a552c6763d53a36c5e65e661475f2725259e1190` (`Mark TTL diagnostic source SHA`); `app/buildinfo.properties` points `SOURCE_SHA` at the code commit above.
- Both commits were pushed to `origin/fix/v2`; the remote tip was verified at `a552c67`.
- `versionCode=73` / `versionName=1.0.73` were not changed.

## What the incident establishes

The main log `/home/user/uploads/voiceapp3-12.12.2026.log` identifies run `4dfd8f47`, version 73, `commit=97b8088`. It contains seven `TTL_APPLY_RESULT` records for generations 936–942. They report `want=true`, owned IPv4/IPv6 chains and rules, successful readback, zero expected jumps, `rc=0`, `ok=false`, and failed verification because final readback did not match the desired state.

This proves the final observed mismatch, **not** whether either jump-add command ran, returned an error, or was later undone by rollback. The verbose capture `/home/user/uploads/voiceapp3-verbose-12.12.2026.log` contains no matching TTL, iptables, `POSTROUTING`, script, or `VAPP_TTL` trace that resolves that uncertainty.

Source at `97b8088` contains v4/v6 `POSTROUTING` jump-add commands and verification predicates that require the expected `-o <UPLINK> -j <OUR_CHAIN>` jump. Current `TtlScript.kt` also selects an uplink, records add return codes, rolls back incomplete applies, and verifies the final ON state. This is intended source behavior, **not proof of what happened on the device**.

Source attribution for the old APK is also inconclusive: `ae6a54a` introduced the enhanced apply-result format, while `e9222f6` and `ae6a54a` carry `SOURCE_SHA=97b8088`. That marker alone does not fingerprint the packaged APK.

## Changes in this follow-up

- `TtlVerify.kt` extracts a bounded set of `script_*` facts from structured script output: generation gate/reason, apply branch, validated uplink/scope, v4/v6 rule and jump return codes, and rollback return codes/readback. Arbitrary rule text, file paths, and unsafe interface tokens are excluded.
- `NetworkTtl.kt` emits these facts as `TTL_SCRIPT_TRACE` immediately before `TTL_APPLY_RESULT`, keyed by operation and generation. It does not log the full shell output.
- `TtlOwnershipReadbackRegressionTest.kt` adds parser/sanitization assertions and a fake-shell scenario with owned v4/v6 rules but no jumps. The scenario expects the current script to repair the jumps, verify one uplink-scoped jump per family, preserve unrelated rules, and remain idempotent.
- `Iter68TtlApplyTraceTest.kt` checks the trace logging assertion.

The missing-jump test is a regression scenario, not a device result or a proven production fix. No jump-generation or iptables mutation code was changed.

## Verification status

- `git diff --check`: passed before commits.
- JUnit tests and Android Gradle build: not run. The environment has Java 11; the Gradle wrapper is 9.1.0 and requires Java 17+, and a usable Android SDK was not available. `/home/user/runtests.sh` targets `/home/user/w`, not this checkout.
- Device install/reproduction/readback: not performed.
- Therefore there is no verified root cause, production fix, or device acceptance claim in this report.

## Data to collect on the next device run

After a successful `Build APK` workflow on `fix/v2`, verify that the installed app logs `BUILD: versionCode=73 versionName=1.0.73 commit=1b8de60`. The workflow builds the debug APK; it does not run unit tests.

Start capture before opening the app or triggering a retry:

```sh
adb logcat -v threadtime -s App:I CENTRAL_NetworkTtl:I CENTRAL_TTL:I > task4-ttl-logcat.txt
```

Reproduce the same failed ON/apply condition once, then stop capture with Ctrl+C. Do not clear logcat, uninstall the app, clear its data, or repeatedly toggle TTL before saving the log; the app README notes that firewall rules may survive app removal until reboot. If a controlled OFF→ON retry is necessary, do it only when temporarily changing TTL is safe, and record the action and time.

Send the `BUILD` line, every `TTL_SCRIPT_TRACE` and its matching `TTL_APPLY_RESULT` (same `op`/`gen`), plus nearby state lines and the trigger time. The app log is also available at `/sdcard/Android/data/com.example.voiceapp3/files/voiceapp3.log` via `adb pull` or MTP. Record whether TTL was already ON and which network route was active. Preserve `unknown` values; they may indicate a missing phase or a trace/parser mismatch.

The next decision should be based on those fresh records: identify whether execution was gated, whether jump-add returned nonzero, whether rollback ran, or whether final readback differed despite successful add return codes. Only then decide whether a production logic change is justified, and verify it with the regression test plus a device run.
