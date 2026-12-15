# TTL ON recovery for a marker-proven empty chain

## Scope and conclusion

This report documents the source fix for repeated desired-ON attempts where IPv4 readback was `empty` while IPv6 was already owned. It is separate from the earlier missing-`POSTROUTING`-jump incident documented in `REPORT_v73_ttl_missing_jumps.md`; that incident's root cause remains unestablished.

**Source-level cause: confirmed. Safe recovery path: implemented and regression-tested. Device acceptance: not performed.** The supplied log does not establish whether the device's empty IPv4 chain had a valid creation marker, so this report does not claim that the original device state is repaired.

- Code commit: `00328dd632f969b67b48a66bf3307dbce894c019` (`Recover marker-owned empty TTL chains`).
- Target branch: `fix/v2`.
- This report/handoff commit also updates `app/buildinfo.properties` so `SOURCE_SHA` points to the code commit above; it does not change the application version.
- No APK was built or installed as part of this fix.

## Evidence and diagnosis

The supplied `voiceapp3-15.12.2026.log` identifies a local v74 build (`versionCode=74`, `versionName=1.0.74`, `commit=1b8de60`). The logged ON gate at generation 1314 was `gate=skip_all`, `gate_reason=family_not_owned`, with uplink `wlan0`. Across the 25 captured desired-ON apply results, IPv4 was reported `chain4=empty`, `owner4=keep`, `owner_reason4=empty_chain_origin_unproven`, while IPv6 was `chain6=ours`, `owner6=owned`. The add-rule/add-jump commands were skipped by the gate; the capture does not show those commands failing.

In the source, `chain_state()` returned `empty` as soon as a chain had no `-A` rules, before consulting the per-family durable creation marker. The ON gate treats `empty` as not owned and skips all changes. That explains the repeated fail-closed path in the source. It does **not** prove whether a valid marker existed on the device or establish the cause of the separate missing-jump incident.

## Implemented behavior

- Added `empty_owned`, returned only when the chain exists, the registry is known, it is not the historical/legacy chain, and the durable marker exactly matches the chain, installation generation, and that same family (`v4=created` or `v6=created`). The family marker is matched as a complete line.
- For ON, a marker-proven empty chain is reused only after removing exact existing app-chain jumps and verifying there are no other references. The empty chain is not flushed or deleted; the normal rule/jump additions then run, and success still requires final factual readback.
- For OFF, a marker-proven empty chain can be removed through the existing cleanup/readback path.
- An empty chain without the matching family marker remains `empty` and untouched. A v6 marker cannot prove v4 ownership; legacy chains remain protected. No success is inferred from the marker alone.

If the original device's marker is missing, stale, or mismatched, the code intentionally continues to fail closed rather than adopting that empty chain. The supplied logs do not show the marker contents, so resolving that specific device condition requires a later app build and readback.

## Regression coverage and verification

`TtlOwnershipReadbackRegressionTest` now covers marker-proven v4-empty/v6-owned recovery, rejection of cross-family proof, protection of the legacy chain, preservation of an unproven empty chain, OFF cleanup of a proven empty chain, and final parser/readback confirmation.

- `git diff --check`: passed.
- A manual JVM harness compiled the production `TtlScript.kt` and `TtlVerify.kt` sources plus the related delivery/attempt helpers and eight focused test classes; **64 tests passed** (`OK (64 tests)`). A test-only stand-in supplied only the Android-backed `TtlOwnership` naming helpers for this harness; it did not replace the modified script or verifier code.
- The Gradle `:app:testDebugUnitTest` task was attempted but could not start: the environment has Java 11 and the Gradle 9.1.0 wrapper requires Java 17 or later. A full Android Gradle build was therefore not verified.
- No device chains were manually changed, and no APK was installed or device acceptance run performed.

## Follow-up

Build an APK from `fix/v2` using the updated `SOURCE_SHA`, install it only when safe, and verify the build identity and fresh TTL readback. If the empty IPv4 chain still has no matching family-specific creation marker, preserve it and continue treating the ON result as unconfirmed; do not manually adopt or delete it based on the IPv6 state.
