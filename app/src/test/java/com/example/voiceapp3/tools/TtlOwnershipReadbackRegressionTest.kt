package com.example.voiceapp3.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Regression coverage for the production iptables -S ownership readback format.
 *
 * The iptables serializer quotes a comment argument in the canonical rule text. The old
 * matcher searched for the token but stripped only the unquoted spelling, so an exact owned
 * rule was repeatedly misclassified as a collision. This test seeds the serialized form, not
 * merely the argv used to create the rule.
 */
class TtlOwnershipReadbackRegressionTest {

    private fun stand() = Iter50Stand().also {
        it.mountinfo.writeText(
            "1 0 8:1 / / rw - ext4 /dev/root rw\n" +
                "2 1 253:0 /local /data rw - f2fs /dev/block/sda1 rw\n"
        )
    }

    private fun ownedScript(st: Iter50Stand, token: String, chain: String, enable: Boolean = true) =
        TtlScript.build(
            enable = enable,
            gen = token,
            ownChain = chain,
            legacyChain = TtlScript.LEGACY_CHAIN,
            guardGen = "41",
            genFile = File(st.dir, "ttl_slot_gen").absolutePath
        )

    private fun seedCreationMarker(st: Iter50Stand, token: String, chain: String, families: String) {
        val stateDir = File(st.dir, "state/ttlstate").apply { mkdirs() }
        File(stateDir, "voiceapp3_ttl_own_$token")
            .writeText("chain=$chain\ngen=$token\ncreated=1\n$families")
    }

    @Test
    fun quotedOwnedRuleReadbackIsRecognizedAndReapplicationIsIdempotentAcrossBothFamilies() {
        val st = stand()
        val token = "e9f8a568"
        val chain = "VAPP_TTL_$token"
        st.seedRule(
            "iptables", chain,
            "-m comment --comment \"voiceapp3:ttl:$token\" -j TTL --ttl-set 65"
        )
        st.seedRule("iptables", "POSTROUTING",
            "-o wlan0 -m comment --comment voiceapp3:ttl:$token -j $chain")
        st.seedRule(
            "ip6tables", chain,
            "-m comment --comment \"voiceapp3:ttl:$token\" -j HL --hl-set 65"
        )
        st.seedRule("ip6tables", "POSTROUTING",
            "-o wlan0 -m comment --comment voiceapp3:ttl:$token -j $chain")

        val (rc, out) = st.exec(ownedScript(st, token, chain), "quoted_readback.sh")

        assertEquals("script completed: $out", 0, rc)
        assertTrue("IPv4 serialized rule is proven ours: $out",
            out.contains("TTL_OWNERSHIP v4=ours v6=ours"))
        assertTrue("both families pass factual readback: $out",
            out.contains("VERIFY_V4=OK") && out.contains("VERIFY_V6=OK"))
        assertTrue("full scoped result is confirmed: $out", out.contains("SCOPED_OK"))
        val parsed = TtlVerify.parse(expected = true, out = out)
        assertEquals("readback, not rc alone, confirms both families", TtlVerify.Verdict.OK, parsed.verdict)
        assertEquals("token-derived chain survives into parser facts", chain, parsed.facts["own_chain"])
        val trace = out.lineSequence().firstOrNull { it.startsWith("TTL_RULE_READBACK phase=final ") }.orEmpty()
        assertTrue("final trace includes chain/token/apply generation: $trace",
            trace.contains("chain=$chain") && trace.contains("token_id=$token") && trace.contains("apply_gen=41"))
        assertTrue("decision and readback are structured: $trace",
            trace.contains("owner_v4=owned") && trace.contains("owner_v6=owned") &&
                trace.contains("owner_basis_v4=registry_marker_exact_rule") &&
                trace.contains("owner_reason_v6=verified_exact_marker_rule") &&
                trace.contains("snapshot_read_v4=ok") && trace.contains("snapshot_read_v6=ok") &&
                trace.contains("rule_count_v4=1") && trace.contains("rule_count_v6=1") &&
                trace.contains("jump_count_v4=1") && trace.contains("jump_count_v6=1") &&
                trace.contains("refs_out_v4=0") && trace.contains("refs_any_v6=1"))
        assertTrue("rule signatures are hashed rather than printed: $trace",
            Regex("rule_sig_v4=[0-9a-f]{64}").containsMatchIn(trace) &&
                Regex("jump_sig_v6=[0-9a-f]{64}").containsMatchIn(trace))
        assertFalse("raw rule body is not included in the structured readback trace: $trace",
            trace.contains("--ttl-set") || trace.contains("--hl-set"))
        assertEquals(
            "v4 contains one exact rule and one exact jump after reapply",
            listOf(
                "$chain -m comment --comment voiceapp3:ttl:$token -j TTL --ttl-set 65",
                "POSTROUTING -o wlan0 -m comment --comment voiceapp3:ttl:$token -j $chain"
            ),
            st.rules("iptables")
        )
        assertEquals(
            "v6 contains one exact rule and one exact jump after reapply",
            listOf(
                "$chain -m comment --comment voiceapp3:ttl:$token -j HL --hl-set 65",
                "POSTROUTING -o wlan0 -m comment --comment voiceapp3:ttl:$token -j $chain"
            ),
            st.rules("ip6tables")
        )

        // A second application must not leave duplicate rules or jumps.
        val (rc2, out2) = st.exec(ownedScript(st, token, chain), "quoted_readback_repeat.sh")
        assertEquals("repeated application completed: $out2", 0, rc2)
        assertTrue("repeat remains verified, not a collision: $out2",
            out2.contains("VERIFY_V4=OK") && out2.contains("VERIFY_V6=OK") &&
                !out2.contains("CHAIN_COLLISION"))
        assertEquals("v4 remains idempotent", 2, st.rules("iptables").size)
        assertEquals("v6 remains idempotent", 2, st.rules("ip6tables").size)
    }

    @Test
    fun duplicateOwnedRulesAndJumpsAreReducedToOneVerifiedScopedInstance() {
        val st = stand()
        val token = "d0b1c2d3"
        val chain = "VAPP_TTL_$token"
        for (family in listOf("iptables", "ip6tables")) {
            val target = if (family == "iptables") "TTL --ttl-set 65" else "HL --hl-set 65"
            val rule = "-m comment --comment voiceapp3:ttl:$token -j $target"
            val jump = "-o wlan0 -m comment --comment voiceapp3:ttl:$token -j $chain"
            repeat(2) {
                st.seedRule(family, chain, rule)
                st.seedRule(family, "POSTROUTING", jump)
            }
        }

        val (rc, out) = st.exec(ownedScript(st, token, chain), "duplicate_owned_state.sh")

        assertEquals("script completed: $out", 0, rc)
        assertTrue("duplicate rules are classified as owned before cleanup: $out",
            out.contains("TTL_OWNERSHIP v4=ours_duplicate v6=ours_duplicate"))
        assertEquals("both duplicate v4 jumps were removed before one was re-added", 2,
            out.lineSequence().count { it == "TTL_DEL family=v4 jump=owned rc=0" })
        assertEquals("both duplicate v6 jumps were removed before one was re-added", 2,
            out.lineSequence().count { it == "TTL_DEL family=v6 jump=owned rc=0" })
        assertTrue("final readback confirms exactly one rule and jump per family: $out",
            out.contains("VERIFY_V4=OK") && out.contains("VERIFY_V6=OK") &&
                out.contains("rule_count_v4=1") && out.contains("jump_count_v4=1") &&
                out.contains("expected_jump_count_v4=1") &&
                out.contains("rule_count_v6=1") && out.contains("jump_count_v6=1") &&
                out.contains("expected_jump_count_v6=1") && out.contains("SCOPED_OK"))
        assertEquals("v4 ends with one rule and one marked jump", 2, st.rules("iptables").size)
        assertEquals("v6 ends with one rule and one marked jump", 2, st.rules("ip6tables").size)
    }

    @Test
    fun invalidUplinkIsRejectedBeforeAnyTableMutation() {
        val st = stand()
        val sentinel = File(st.dir, "invalid_iface_command_ran")
        val injected = "wlan0;touch ${sentinel.absolutePath}"

        val (rc, out) = st.exec(
            TtlScript.build(true), "invalid_uplink.sh", mapOf("UPLINK_IFACE" to injected)
        )

        assertEquals("script terminates safely: $out", 0, rc)
        assertTrue("invalid interface has an explicit rejection reason: $out",
            out.contains("TTL_UPLINK_REJECT reason=invalid_iface") &&
                out.contains("reason=no_uplink"))
        assertFalse("uplink text was never executed as shell: ${sentinel.absolutePath}", sentinel.exists())
        assertFalse("no chain/rule/jump mutation was sent: ${st.argv()}",
            st.argv().any { it.contains("<-N>") || it.contains("<-A>") || it.contains("<-D>") })
        assertFalse("invalid uplink cannot yield applied success: $out", out.contains("SCOPED_OK"))
    }

    @Test
    fun rcZeroWithoutTableChangeFailsReadbackAndRollsBackOtherFamily() {
        val st = stand()
        val token = "c0ffee42"
        val chain = "VAPP_TTL_$token"
        st.noApply("iptables")

        val (rc, out) = st.exec(ownedScript(st, token, chain), "rc_zero_mismatched_readback.sh")

        assertEquals("script completed with a factual terminal report: $out", 0, rc)
        assertTrue("the command returned zero even though its state did not change: $out",
            out.contains("TTL_ADD family=v4 chain=$chain marker=1 rc=0") &&
                out.lineSequence().any { it.startsWith("TTL_ADD family=v4 jump ") && it.endsWith("rc=0") })
        assertTrue("the mismatch triggers rollback, not an applied verdict: $out",
            out.contains("TTL_ROLLBACK result=proved") &&
                out.contains("TTL_CHECK:") && out.contains("APPLY_FAILED") &&
                !out.contains("SCOPED_OK"))
        assertTrue("final readback proves no v4 rule/jump survived: $out",
            out.contains("rule_count_v4=0") && out.contains("jump_count_v4=0") &&
                out.contains("VERIFY_V4=FAIL"))
        assertTrue("the v6 half is also rolled back to an empty readback: $out",
            out.contains("VERIFY_V6=FAIL") && out.contains("rule_count_v6=0") &&
                out.contains("jump_count_v6=0"))
        assertTrue("no rule or jump survives either family",
            st.rules("iptables").isEmpty() && st.rules("ip6tables").isEmpty())
        assertEquals("parser rejects rc=0 without final applied readback", TtlVerify.Verdict.FAILED,
            TtlVerify.parse(expected = true, out = out, registryChain = chain).verdict)
    }

    @Test
    fun partialIpv6ApplyDoesNotLeaveIpv4HalfApplied() {
        val st = stand()
        val token = "faceb00c"
        val chain = "VAPP_TTL_$token"
        st.failAdd("ip6tables")

        val (rc, out) = st.exec(ownedScript(st, token, chain), "family_partial_rollback.sh")

        assertEquals("script completes with a final readback report: $out", 0, rc)
        assertTrue("IPv6 add failure is recorded per family: $out",
            out.contains("TTL_ADD family=v6 chain=$chain marker=1 rc=4"))
        assertTrue("partial apply triggers a verified rollback: $out",
            out.contains("TTL_ROLLBACK result=proved") && out.contains("APPLY_FAILED") &&
                !out.contains("SCOPED_OK"))
        assertTrue("neither family is left with a rule or jump: $out",
            out.contains("VERIFY_V4=FAIL") && out.contains("VERIFY_V6=FAIL") &&
                out.contains("rule_count_v4=0") && out.contains("jump_count_v4=0") &&
                out.contains("rule_count_v6=0") && out.contains("jump_count_v6=0"))
        assertTrue("both tables are empty after rollback",
            st.rules("iptables").isEmpty() && st.rules("ip6tables").isEmpty())
    }

    @Test
    fun scriptPhaseTraceKeepsOnlyAllowlistedGateUplinkAndRcFacts() {
        val chain = "VAPP_TTL_e9f8a568"
        val output = listOf(
            "TTL_TRY variant=uplink scope=-o_rmnet_data0 carplay=none",
            "TTL_ADD family=v4 chain=$chain marker=1 rc=0",
            "TTL_ADD family=v4 jump scope=-o_rmnet_data0 rc=4",
            "TTL_ADD family=v6 chain=$chain marker=1 rc=0",
            "TTL_ADD family=v6 jump scope=-o_rmnet_data0 rc=0",
            "TTL_ROLLBACK reason=incomplete rc4=0/4 rc6=0/4",
            "TTL_ROLLBACK family=v4 jump_del_rc=1 chain_flush_rc=4 chain_del_rc=2",
            "TTL_ROLLBACK family=v6 jump_del_rc=1 chain_flush_rc=0 chain_del_rc=0",
            "TTL_ROLLBACK_VERIFY v4_chain=ours v4_jumps=0 v4_read_rc=0 " +
                "v6_chain=absent v6_jumps=0 v6_read_rc=0",
            "TTL_ROLLBACK result=unproven v4_chain=$chain v4_jumps=1",
            "TTL_SCOPE result=unscoped scoped=no uplink_only=no " +
                "uplink=rmnet_data0 rule=do_not_log"
        ).joinToString("\n")

        val facts = TtlVerify.parse(expected = true, out = output, registryChain = chain).facts

        assertEquals("uplink", facts["script_gate"])
        assertEquals("none", facts["script_gate_reason"])
        assertEquals("rmnet_data0", facts["script_uplink"])
        assertEquals("unscoped", facts["script_scope_result"])
        assertEquals("no", facts["script_scope_uplink_only"])
        assertEquals("0", facts["script_add_rule_v4_rc"])
        assertEquals("4", facts["script_add_jump_v4_rc"])
        assertEquals("0", facts["script_add_rule_v6_rc"])
        assertEquals("0", facts["script_add_jump_v6_rc"])
        assertEquals("incomplete", facts["script_rollback_reason"])
        assertEquals("unproven", facts["script_rollback_result"])
        assertEquals("4", facts["script_rollback_v4_flush_rc"])
        assertEquals("2", facts["script_rollback_v4_chain_del_rc"])
        assertEquals("ours", facts["script_rollback_v4_chain"])
        assertEquals("0", facts["script_rollback_v4_jumps"])
        assertEquals("0", facts["script_rollback_v6_read_rc"])

        val traceValues = facts.filterKeys { it.startsWith("script_") }.values
        assertFalse("raw chain/rule text is excluded from trace facts: $traceValues",
            traceValues.any { chain in it || "--ttl-set" in it || "--hl-set" in it || "rule=" in it })

        val unsafeUplink = TtlVerify.parse(
            expected = true,
            out = "TTL_SCOPE result=failed scoped=no uplink_only=no " +
                "uplink=rmnet_data0;touch"
        ).facts["script_uplink"]
        assertEquals("unsafe interface tokens are not copied into logs", "unknown", unsafeUplink)

        val noRoute = TtlVerify.parse(
            expected = true,
            out = "TTL_TRY variant=none reason=no_uplink\n" +
                "TTL_SCOPE result=failed scoped=no uplink_only=no uplink=none"
        ).facts
        assertEquals("no_uplink", noRoute["script_gate"])
        assertEquals("no_uplink", noRoute["script_gate_reason"])
        assertEquals("none", noRoute["script_uplink"])

        val superseded = TtlVerify.parse(
            expected = true,
            out = "VAPP_TTL_SUPERSEDED gen=41 file=/data/private/ttl_slot_gen cur=42"
        ).facts
        assertEquals("superseded", superseded["script_generation_gate"])
        assertEquals("superseded", superseded["script_gate"])
        assertFalse("generation file path is not copied into the trace",
            superseded.filterKeys { it.startsWith("script_") }.values.any { "/data/" in it })
    }

    @Test
    fun confirmedOwnedRulesWithoutPostroutingJumpsAreRepairedScopedAndIdempotent() {
        val st = stand()
        val token = "e9f8a568"
        val chain = "VAPP_TTL_$token"
        val uplink = "rmnet_data0"
        val foreignChain = "VENDOR_CHAIN"
        val foreignRule4 = "$foreignChain -m comment --comment vendor:rule -j RETURN"
        val foreignJump4 = "POSTROUTING -o eth0 -j $foreignChain"
        val foreignRule6 = "$foreignChain -m comment --comment vendor:rule -j RETURN"
        val foreignJump6 = "POSTROUTING -o eth0 -j $foreignChain"

        // Match the observed failure shape: token-owned TTL/HL rules exist, but neither family
        // has a POSTROUTING jump. The unrelated chain and its reference must survive unchanged.
        st.seedRule(
            "iptables", chain,
            "-m comment --comment \"voiceapp3:ttl:$token\" -j TTL --ttl-set 65"
        )
        st.seedRule("ip6tables", chain,
            "-m comment --comment \"voiceapp3:ttl:$token\" -j HL --hl-set 65")
        st.seedRule("iptables", foreignChain, "-m comment --comment vendor:rule -j RETURN")
        st.seedRule("iptables", "POSTROUTING", "-o eth0 -j $foreignChain")
        st.seedRule("ip6tables", foreignChain, "-m comment --comment vendor:rule -j RETURN")
        st.seedRule("ip6tables", "POSTROUTING", "-o eth0 -j $foreignChain")
        assertFalse("fixture starts with no v4 jump to our chain",
            st.rules("iptables").any { "-j $chain" in it || "-g $chain" in it })
        assertFalse("fixture starts with no v6 jump to our chain",
            st.rules("ip6tables").any { "-j $chain" in it || "-g $chain" in it })
        val foreign4Before = st.rules("iptables").filter { foreignChain in it }
        val foreign6Before = st.rules("ip6tables").filter { foreignChain in it }
        assertEquals(listOf(foreignRule4, foreignJump4), foreign4Before)
        assertEquals(listOf(foreignRule6, foreignJump6), foreign6Before)

        fun assertForeignStateUnchanged() {
            assertEquals("foreign v4 chain/reference is preserved", foreign4Before,
                st.rules("iptables").filter { foreignChain in it })
            assertEquals("foreign v6 chain/reference is preserved", foreign6Before,
                st.rules("ip6tables").filter { foreignChain in it })
            assertFalse("no flush/delete/remove is issued for the foreign chain: ${st.argv()}",
                st.argv().any { call ->
                    call.contains(" <-F> <$foreignChain>") ||
                        call.contains(" <-X> <$foreignChain>") ||
                        call.contains(" <-D> <$foreignChain>")
                })
        }

        val env = mapOf("UPLINK_IFACE" to uplink)
        val (rc, out) = st.exec(ownedScript(st, token, chain), "missing_jump_repair.sh", env)

        assertEquals("repair script completed: $out", 0, rc)
        assertTrue("ownership/generation gate accepted only the confirmed owned chains: $out",
            out.contains("TTL_OWNERSHIP v4=ours v6=ours v6_supported=1") &&
                out.contains("VAPP_TTL_GEN_INIT gen=41") &&
                out.contains("chain=$chain token_id=$token apply_gen=41"))
        assertTrue("selected uplink is used for this apply: $out",
            out.contains("TTL_TRY variant=uplink scope=\"-o $uplink\""))
        assertTrue("both jump-add commands report their own rc=0: $out",
            out.contains("TTL_ADD family=v4 jump scope=\"-o $uplink\" rc=0") &&
                out.contains("TTL_ADD family=v6 jump scope=\"-o $uplink\" rc=0"))
        assertTrue("both supported families pass final verification: $out",
            out.contains("VERIFY_V4=OK") && out.contains("VERIFY_V6=OK") &&
                out.contains("TTL_CHECK:") && out.contains("SCOPED_OK"))
        assertTrue("final structured readback proves one rule and one scoped jump per family: $out",
            out.contains("TTL_RULE_READBACK phase=final chain=$chain token_id=$token apply_gen=41") &&
                out.contains("snapshot_read_v4=ok") && out.contains("rule_count_v4=1") &&
                out.contains("jump_count_v4=1") && out.contains("refs_out_v4=0") &&
                out.contains("snapshot_read_v6=ok") && out.contains("rule_count_v6=1") &&
                out.contains("jump_count_v6=1") && out.contains("refs_out_v6=0") &&
                out.contains("owner_v4=owned") && out.contains("owner_v6=owned"))
        assertTrue("scope readback names the selected uplink: $out",
            out.contains("TTL_SCOPE result=scoped scoped=yes uplink_only=yes uplink=$uplink"))
        val parsed = TtlVerify.parse(expected = true, out = out, registryChain = chain)
        assertEquals("readback/parser verdict, not shell rc alone", TtlVerify.Verdict.OK,
            parsed.verdict)
        assertEquals(chain, parsed.facts["own_chain"])
        assertEquals("1", parsed.facts["rule_count_v4"])
        assertEquals("1", parsed.facts["jump_count_v4"])
        assertEquals("1", parsed.facts["rule_count_v6"])
        assertEquals("1", parsed.facts["jump_count_v6"])

        val expected4 = listOf(
            foreignRule4,
            foreignJump4,
            "$chain -m comment --comment voiceapp3:ttl:$token -j TTL --ttl-set 65",
            "POSTROUTING -o $uplink -m comment --comment voiceapp3:ttl:$token -j $chain"
        )
        val expected6 = listOf(
            foreignRule6,
            foreignJump6,
            "$chain -m comment --comment voiceapp3:ttl:$token -j HL --hl-set 65",
            "POSTROUTING -o $uplink -m comment --comment voiceapp3:ttl:$token -j $chain"
        )
        assertEquals("v4 ends with exactly one own rule/jump plus untouched foreign state",
            expected4, st.rules("iptables"))
        assertEquals("v6 ends with exactly one own rule/jump plus untouched foreign state",
            expected6, st.rules("ip6tables"))
        assertForeignStateUnchanged()

        val expectedJump4Call =
            "ME=iptables <-w> <5> <-t> <mangle> <-A> <POSTROUTING> <-o> <$uplink> <-m> <comment> " +
                "<--comment> <voiceapp3:ttl:$token> <-j> <$chain>"
        val expectedJump6Call =
            "ME=ip6tables <-w> <5> <-t> <mangle> <-A> <POSTROUTING> <-o> <$uplink> <-m> <comment> " +
                "<--comment> <voiceapp3:ttl:$token> <-j> <$chain>"
        val firstTrace = st.argv()
        assertEquals("first v4 jump add uses separate argv and the selected uplink", 1,
            firstTrace.count { it == expectedJump4Call })
        assertEquals("first v6 jump add uses separate argv and the selected uplink", 1,
            firstTrace.count { it == expectedJump6Call })

        val (rc2, out2) = st.exec(ownedScript(st, token, chain), "missing_jump_repeat.sh", env)
        assertEquals("repeat completes: $out2", 0, rc2)
        assertTrue("repeat is verified for both supported families: $out2",
            out2.contains("VERIFY_V4=OK") && out2.contains("VERIFY_V6=OK") &&
                out2.contains("SCOPED_OK") && !out2.contains("CHAIN_COLLISION"))
        assertEquals("repeat keeps v4 state idempotent", expected4, st.rules("iptables"))
        assertEquals("repeat keeps v6 state idempotent", expected6, st.rules("ip6tables"))
        assertEquals("one expected v4 jump add per apply", 2,
            st.argv().count { it == expectedJump4Call })
        assertEquals("one expected v6 jump add per apply", 2,
            st.argv().count { it == expectedJump6Call })
        assertForeignStateUnchanged()
    }

    @Test
    fun quotedRuleWithWrongTtlIsStillForeignAndNeverMutated() {
        val st = stand()
        val token = "e9f8a568"
        val chain = "VAPP_TTL_$token"
        st.seedRule(
            "iptables", chain,
            "-m comment --comment \"voiceapp3:ttl:$token\" -j TTL --ttl-set 64"
        )
        st.seedRule("iptables", "POSTROUTING",
            "-o wlan0 -m comment --comment voiceapp3:ttl:$token -j $chain")
        val before4 = st.rules("iptables")
        val before6 = st.rules("ip6tables")

        val (rc, out) = st.exec(ownedScript(st, token, chain), "quoted_foreign_rule.sh")

        assertEquals("script exits safely: $out", 0, rc)
        assertTrue("the non-exact rule remains a collision: $out",
            out.contains("CHAIN4=collision") && out.contains("reason=family_not_owned"))
        assertFalse("foreign-chain mutation was not attempted: ${st.argv()}",
            st.argv().any {
                it.contains("<$chain>") &&
                    (it.contains("<-F>") || it.contains("<-X>") || it.contains("<-D>"))
            })
        assertEquals("foreign IPv4 rules are byte-for-byte preserved", before4, st.rules("iptables"))
        assertEquals("IPv6 is not partially installed after a v4 conflict", before6, st.rules("ip6tables"))
    }

    @Test
    fun emptyV4ChainWithMatchingCreationMarkerIsRecoveredWithoutDeletingTheChain() {
        val st = stand()
        val token = "e9f8a568"
        val chain = "VAPP_TTL_$token"
        // The IPv4 chain exists but is empty. Its durable, family-specific creation marker is
        // the only proof that lets the app reuse it; IPv6 is already owned by the rule marker.
        File(st.dir, "state/chains.iptables").writeText("$chain\n")
        st.seedRule(
            "ip6tables", chain,
            "-m comment --comment \"voiceapp3:ttl:$token\" -j HL --hl-set 65"
        )
        st.seedRule("ip6tables", "POSTROUTING",
            "-o wlan0 -m comment --comment voiceapp3:ttl:$token -j $chain")
        seedCreationMarker(st, token, chain, "v4=created\nv6=created\n")

        val (rc, out) = st.exec(ownedScript(st, token, chain), "empty_owned_recovery.sh")

        assertEquals("script completed: $out", 0, rc)
        assertTrue("creation marker proves the empty v4 chain: $out",
            out.contains("TTL_OWNERSHIP v4=empty_owned v6=ours"))
        assertTrue("empty chain is reused only after reference checks: $out",
            out.contains("TTL_ADD family=v4 chain=$chain action=reuse " +
                "reason=verified_empty_chain_creation_marker state=empty_owned"))
        assertFalse("the owned v6 family is no longer blocked by the v4 empty chain: $out",
            out.contains("reason=family_not_owned"))
        assertTrue("both families pass factual readback: $out",
            out.contains("VERIFY_V4=OK") && out.contains("VERIFY_V6=OK") &&
                out.contains("SCOPED_OK"))
        assertEquals("v4 gets exactly one marked TTL rule and one uplink jump",
            listOf(
                "$chain -m comment --comment voiceapp3:ttl:$token -j TTL --ttl-set 65",
                "POSTROUTING -o wlan0 -m comment --comment voiceapp3:ttl:$token -j $chain"
            ), st.rules("iptables"))
        assertEquals("v6 remains idempotent with one rule and one jump", 2, st.rules("ip6tables").size)
        assertFalse("recovery does not flush or delete even the proven empty chain: ${st.argv()}",
            st.argv().any {
                it.contains("ME=iptables") && it.contains("<$chain>") &&
                    (it.contains("<-F>") || it.contains("<-X>"))
            })
        assertEquals("parser only reports success after final readback", TtlVerify.Verdict.OK,
            TtlVerify.parse(expected = true, out = out, registryChain = chain).verdict)
    }

    @Test
    fun offRetainsProvenEmptyChainWithoutChainWideMutation() {
        val st = stand()
        val token = "e9f8a568"
        val chain = "VAPP_TTL_$token"
        File(st.dir, "state/chains.iptables").writeText("$chain\n")
        seedCreationMarker(st, token, chain, "v4=created\n")

        val (rc, out) = st.exec(ownedScript(st, token, chain, enable = false), "empty_owned_off.sh")

        assertEquals("script completed: $out", 0, rc)
        assertTrue("OFF confirms the empty owned chain and its readback: $out",
            out.contains("TTL_OWN family=v4 state=empty_owned action=keep_empty") &&
                out.contains("VERIFY_V4=OFF_OK") && out.contains("TTL_OFF own_v4=0 own_v6=0") &&
                out.contains("result=OK"))
        assertTrue("the proven empty chain remains in place",
            File(st.dir, "state/chains.iptables").readLines().contains(chain))
        assertFalse("no rule remains in the empty chain",
            st.rules("iptables").any { it.startsWith("$chain ") })
        assertTrue("the durable family marker remains available for restart ownership",
            File(st.dir, "state/ttlstate/voiceapp3_ttl_own_$token").exists())
        assertFalse("OFF never flushes or deletes even a proven empty chain: ${st.argv()}",
            st.argv().any { it.contains("<$chain>") &&
                (it.contains("<-F>") || it.contains("<-X>")) })
        assertEquals("OFF parser requires the same confirmed readback", TtlVerify.Verdict.OK,
            TtlVerify.parse(expected = false, out = out, registryChain = chain).verdict)
    }

    @Test
    fun emptyLegacyChainIsNeverReusedEvenWithACreationMarker() {
        val st = stand()
        val token = "e9f8a568"
        val chain = TtlScript.LEGACY_CHAIN
        File(st.dir, "state/chains.iptables").writeText("$chain\n")
        seedCreationMarker(st, token, chain, "v4=created\n")
        val before4 = st.rules("iptables")
        val before6 = st.rules("ip6tables")

        val (rc, out) = st.exec(
            TtlScript.build(true, gen = token, ownChain = chain, legacyChain = chain),
            "empty_legacy_marker.sh"
        )

        assertEquals("script exits safely: $out", 0, rc)
        assertTrue("legacy empty chain remains unowned: $out",
            out.contains("TTL_OWNERSHIP v4=empty") && out.contains("reason=family_not_owned"))
        assertEquals("legacy chain state is untouched", before4, st.rules("iptables"))
        assertEquals("IPv6 remains untouched after the gate", before6, st.rules("ip6tables"))
        assertFalse("creation marker does not authorize legacy-chain adoption: ${st.argv()}",
            st.argv().any {
                it.contains("ME=iptables") && it.contains("<$chain>") &&
                    (it.contains("<-F>") || it.contains("<-X>") || it.contains("<-A>"))
            })
    }

    @Test
    fun emptyV4ChainCannotBorrowTheV6CreationMarker() {
        val st = stand()
        val token = "e9f8a568"
        val chain = "VAPP_TTL_$token"
        File(st.dir, "state/chains.iptables").writeText("$chain\n")
        st.seedRule(
            "ip6tables", chain,
            "-m comment --comment \"voiceapp3:ttl:$token\" -j HL --hl-set 65"
        )
        st.seedRule("ip6tables", "POSTROUTING",
            "-o wlan0 -m comment --comment voiceapp3:ttl:$token -j $chain")
        // The marker proves only v6 creation, not v4 creation.
        seedCreationMarker(st, token, chain, "v6=created\n")
        val before4 = st.rules("iptables")
        val before6 = st.rules("ip6tables")

        val (rc, out) = st.exec(ownedScript(st, token, chain), "empty_v4_wrong_family_marker.sh")

        assertEquals("script exits safely: $out", 0, rc)
        assertTrue("v4 remains an unproven empty chain: $out",
            out.contains("TTL_OWNERSHIP v4=empty v6=ours") &&
                out.contains("owner_reason_v4=empty_chain_origin_unproven"))
        assertTrue("no half-apply occurs: $out", out.contains("reason=family_not_owned"))
        assertEquals("unproven v4 chain stays untouched", before4, st.rules("iptables"))
        assertEquals("owned v6 is not changed during fail-closed skip", before6, st.rules("ip6tables"))
        assertFalse("no v4 flush/delete is attempted: ${st.argv()}",
            st.argv().any {
                it.contains("ME=iptables") && it.contains("<$chain>") &&
                    (it.contains("<-F>") || it.contains("<-X>"))
            })
    }

    @Test
    fun emptyTokenDerivedChainIsKeptAndReportedInsteadOfAdopted() {
        val st = stand()
        val token = "e9f8a568"
        val chain = "VAPP_TTL_$token"
        File(st.dir, "state/chains.iptables").writeText("$chain\n")
        val before4 = st.rules("iptables")
        val before6 = st.rules("ip6tables")

        val (rc, out) = st.exec(ownedScript(st, token, chain), "empty_chain.sh")

        assertEquals("script exits safely: $out", 0, rc)
        assertTrue("empty chain is explicitly unowned: $out", out.contains("TTL_OWNERSHIP v4=empty"))
        assertTrue("empty chain is preserved: $out", out.contains("empty_chain_origin_unproven"))
        assertFalse("empty chain is not flushed/deleted: ${st.argv()}",
            st.argv().any { it.contains("<$chain>") &&
                (it.contains("<-F>") || it.contains("<-X>") || it.contains("<-D>")) })
        assertEquals("v4 chain state is untouched", before4, st.rules("iptables"))
        assertEquals("no partial v6 apply after empty v4", before6, st.rules("ip6tables"))
    }

    @Test
    fun conflictInOneFamilyDoesNotChangeTheOtherFamiliesOwnedRules() {
        val st = stand()
        val token = "e9f8a568"
        val chain = "VAPP_TTL_$token"
        st.seedRule("iptables", chain,
            "-m comment --comment \"voiceapp3:ttl:$token\" -j TTL --ttl-set 65")
        st.seedRule("iptables", "POSTROUTING",
            "-o wlan0 -m comment --comment voiceapp3:ttl:$token -j $chain")
        st.seedRule("ip6tables", chain,
            "-m comment --comment \"voiceapp3:ttl:$token\" -j HL --hl-set 64")
        st.seedRule("ip6tables", "POSTROUTING",
            "-o wlan0 -m comment --comment voiceapp3:ttl:$token -j $chain")
        val before4 = st.rules("iptables")
        val before6 = st.rules("ip6tables")

        val (rc, out) = st.exec(ownedScript(st, token, chain), "family_conflict.sh")

        assertEquals("script exits safely: $out", 0, rc)
        assertTrue("v4 ownership and v6 collision are both named: $out",
            out.contains("TTL_OWNERSHIP v4=ours v6=collision"))
        assertTrue("all families are skipped rather than partially changed: $out",
            out.contains("reason=family_not_owned"))
        assertEquals("proven v4 rules are preserved when v6 conflicts", before4, st.rules("iptables"))
        assertEquals("foreign v6 rules are preserved", before6, st.rules("ip6tables"))
    }

    @Test
    fun mismatchedFinalSnapshotOverridesAnEarlierVerifySuccess() {
        val chain = "VAPP_TTL_e9f8a568"
        val output = listOf(
            "TTL_TRY variant=uplink scope=\"-o wlan0\"",
            "TTL_V4=1 TTL_V6=1 VERIFY_V4=OK VERIFY_V6=OK CHAIN4=ours CHAIN6=ours " +
                "READ_V4=ok READ_V6=ok v6_supported=1",
            "TTL_SCOPE result=scoped scoped=yes uplink_only=yes uplink=wlan0",
            "TTL_RULE_READBACK phase=final chain=$chain token_id=e9f8a568 apply_gen=41 " +
                "state_v4=ours state_v6=ours owner_v4=owned owner_v6=owned " +
                "snapshot_read_v4=ok rule_count_v4=2 jump_count_v4=1 " +
                "snapshot_read_v6=ok rule_count_v6=1 jump_count_v6=1",
            "TTL_CHECK: rule_v4=65 rule_v6=65 → SCOPED_OK",
            "TTL_RESULT own_chain=$chain own_token=e9f8a568"
        ).joinToString("\n")

        val parsed = TtlVerify.parse(expected = true, out = output)

        assertEquals("final readback overrides the earlier success line", TtlVerify.Verdict.FAILED,
            parsed.verdict)
        assertTrue("failure explains the readback mismatch: ${parsed.detail}",
            parsed.detail.contains("финальный readback не совпал") && parsed.detail.contains(chain))
    }

    @Test
    fun verifyMessageUsesTheRegistryDerivedChainRatherThanTheLegacyDefault() {
        val chain = "VAPP_TTL_e9f8a568"
        val output = listOf(
            "TTL_V4=0 TTL_V6=0 VERIFY_V4=COLLISION VERIFY_V6=COLLISION " +
                "CHAIN4=collision CHAIN6=collision READ_V4=ok READ_V6=ok v6_supported=1",
            "TTL_RESULT own_chain=$chain own_token=e9f8a568",
            "TTL_CHECK: chain_v4=collision chain_v6=collision → CHAIN_COLLISION"
        ).joinToString("\n")

        val parsed = TtlVerify.parse(expected = true, out = output)

        assertEquals(TtlVerify.Verdict.FAILED, parsed.verdict)
        assertEquals(chain, parsed.facts["own_chain"])
        assertTrue("diagnosis names the actual token-derived chain: ${parsed.detail}",
            parsed.detail.contains(chain))
        assertFalse("diagnosis does not mislabel it as only the legacy name: ${parsed.detail}",
            parsed.detail.contains("цепочка VAPP_TTL занята"))

        // A truncated script response may omit TTL_RESULT identity; production still has the
        // registry chain and passes it to the parser as a safe fallback.
        val withoutResultChain = output.replace("own_chain=$chain ", "")
        val fallbackParsed = TtlVerify.parse(expected = true, out = withoutResultChain,
            registryChain = chain)
        assertTrue("registry fallback also keeps diagnostics dynamic: ${fallbackParsed.detail}",
            fallbackParsed.detail.contains(chain) && !fallbackParsed.detail.contains("цепочка VAPP_TTL занята"))
    }
}
