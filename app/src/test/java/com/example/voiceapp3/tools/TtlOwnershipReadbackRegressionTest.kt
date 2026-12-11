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

    @Test
    fun quotedOwnedRuleReadbackIsRecognizedAndReapplicationIsIdempotentAcrossBothFamilies() {
        val st = stand()
        val token = "e9f8a568"
        val chain = "VAPP_TTL_$token"
        st.seedRule(
            "iptables", chain,
            "-m comment --comment \"voiceapp3:ttl:$token\" -j TTL --ttl-set 65"
        )
        st.seedRule("iptables", "POSTROUTING", "-o wlan0 -j $chain")
        st.seedRule(
            "ip6tables", chain,
            "-m comment --comment \"voiceapp3:ttl:$token\" -j HL --hl-set 65"
        )
        st.seedRule("ip6tables", "POSTROUTING", "-o wlan0 -j $chain")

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
                "POSTROUTING -o wlan0 -j $chain"
            ),
            st.rules("iptables")
        )
        assertEquals(
            "v6 contains one exact rule and one exact jump after reapply",
            listOf(
                "$chain -m comment --comment voiceapp3:ttl:$token -j HL --hl-set 65",
                "POSTROUTING -o wlan0 -j $chain"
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
    fun quotedRuleWithWrongTtlIsStillForeignAndNeverMutated() {
        val st = stand()
        val token = "e9f8a568"
        val chain = "VAPP_TTL_$token"
        st.seedRule(
            "iptables", chain,
            "-m comment --comment \"voiceapp3:ttl:$token\" -j TTL --ttl-set 64"
        )
        st.seedRule("iptables", "POSTROUTING", "-o wlan0 -j $chain")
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
        st.seedRule("iptables", "POSTROUTING", "-o wlan0 -j $chain")
        st.seedRule("ip6tables", chain,
            "-m comment --comment \"voiceapp3:ttl:$token\" -j HL --hl-set 64")
        st.seedRule("ip6tables", "POSTROUTING", "-o wlan0 -j $chain")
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
