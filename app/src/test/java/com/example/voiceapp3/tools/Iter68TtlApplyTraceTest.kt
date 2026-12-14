package com.example.voiceapp3.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Task 4 — regression coverage for the TTL chain-collision -> apply-log -> durable-state path.
 * The collision remains read-only: a foreign VAPP_TTL chain is reported as failure, not applied.
 */
class Iter68TtlApplyTraceTest {

    private fun source(path: String): String = listOf(
        File(path),
        File("app/$path")
    ).first { it.isFile }.readText()

    private val collisionOutput = listOf(
        "TTL_TRY action=skip_all reason=family_not_owned v4=collision v6=collision",
        "TTL_OWN family=v4 state=collision action=keep reason=chain_content_not_ours",
        "TTL_OWN family=v6 state=collision action=keep reason=chain_content_not_ours",
        "TTL_V4=0 TTL_V6=0 VERIFY_V4=COLLISION VERIFY_V6=COLLISION " +
            "CHAIN4=collision CHAIN6=collision READ_V4=ok READ_V6=ok v6_supported=1",
        "TTL_CHECK: rule_v4=-1 real=UNKNOWN → CHAIN_COLLISION"
    ).joinToString("\n")

    private val successfulOutput = listOf(
        "TTL_TRY variant=uplink scope=\"-o wlan0\" carplay=none",
        "TTL_V4=1 TTL_V6=1 VERIFY_V4=OK VERIFY_V6=OK CHAIN4=ours CHAIN6=ours " +
            "READ_V4=ok READ_V6=ok v6_supported=1",
        "TTL_SCOPE result=scoped scoped=yes uplink_only=yes uplink=wlan0",
        "TTL_CHECK: rule_v4=65 rule_v6=65 real=UNKNOWN → SCOPED_OK"
    ).joinToString("\n")

    private class AppliedStore : TtlRunner.Store {
        var desiredValue: Boolean? = null
        var generation = 0L
        var state = "pending"
        var reason = ""

        override fun desired(): Boolean? = desiredValue
        override fun intentGen(): Long = generation

        override fun beginIntent(want: Boolean): Long {
            desiredValue = want
            generation++
            state = "pending"
            return generation
        }

        override fun markApplied(ok: Boolean, want: Boolean, gen: Long, current: Boolean, reason: String) {
            state = if (current) Toggles45.appliedOutcome(want, ok) else "pending"
            this.reason = reason
        }
    }

    private fun runThroughRunner(output: String, expected: Boolean): Pair<TtlRunner.Result, AppliedStore> {
        val parsed = TtlVerify.parse(expected, output)
        val store = AppliedStore()
        val runner = TtlRunner(
            transport = object : TtlRunner.Transport {
                override fun apply(want: Boolean) = TtlRunner.Outcome(
                    confirmed = parsed.verdict == TtlVerify.Verdict.OK,
                    reason = parsed.reason.orEmpty(),
                    detail = parsed.detail
                )
            },
            store = store,
            log = {}
        )
        return runner.request(expected, "ttl_apply_trace") to store
    }

    @Test
    fun collisionIsAnExplicitFailureAndNeverAConfirmedApply() {
        val parsed = TtlVerify.parse(expected = true, out = collisionOutput)
        assertEquals(TtlVerify.Verdict.FAILED, parsed.verdict)
        assertEquals("collision", parsed.facts["chain_v4"])
        assertEquals("collision", parsed.facts["chain_v6"])
        assertTrue(parsed.detail.contains("не нами"))

        val (result, store) = runThroughRunner(collisionOutput, expected = true)
        assertFalse("коллизия не должна стать подтверждённым ON", result.confirmed)
        assertEquals("pending", store.state)
    }

    @Test
    fun successfulVerificationPromotesPendingToAppliedTrue() {
        assertEquals(TtlVerify.Verdict.OK, TtlVerify.parse(true, successfulOutput).verdict)
        val (result, store) = runThroughRunner(successfulOutput, expected = true)

        assertTrue("runner подтверждает проверенное состояние", result.confirmed)
        assertEquals("applied", store.state)
        assertEquals("true", Toggles45.appliedLogValue(store.state))
    }

    @Test
    fun applyLogCarriesChainStatesAndAllRequestedDiagnostics() {
        val network = source("src/main/java/com/example/voiceapp3/tools/NetworkTtl.kt")
        assertTrue(network.contains("TtlVerify.Verdict.FAILED -> ToolsStep.Status.FAILED"))
        assertTrue(network.contains("val ok = status == ToolsStep.Status.OK || ownOffReached"))
        assertTrue(network.contains("chain4 = p.facts[\"chain_v4\"] ?: \"?\""))
        assertTrue(network.contains("chain6 = p.facts[\"chain_v6\"] ?: \"?\""))
        assertTrue(network.contains("val p = TtlVerify.parse(expected, out, registryChain)"))
        assertTrue(network.contains("val verify = parseVerifyResult(want, output, reg.chain)"))
        assertTrue(network.contains("chain4=\${verify.chain4} chain6=\${verify.chain6}"))
        assertTrue(network.contains("owner_basis4=\${facts[\"owner_basis_v4\"] ?: \"?\"}"))
        assertTrue(network.contains("owner_basis6=\${facts[\"owner_basis_v6\"] ?: \"?\"}"))
        assertTrue(network.contains("val verifiedOn = res?.let { it.want && it.confirmed } == true"))
        assertTrue(network.contains("TtlRules.bootLine(after.first, after.second, verifiedOn)"))
        assertTrue(network.contains("rc=\$exitCode ok=\$ok"))
        assertTrue(network.contains("own_off_reached=\$ownOffReached"))
        assertTrue(network.contains("gen_file=«\$genFile» gen_seen=«"))
        assertTrue("phase trace exposes only branch/uplink/rc/readback facts",
            network.contains("TTL_SCRIPT_TRACE op=") && network.contains("generation_gate=") &&
                network.contains("gate_reason=") && network.contains("add_jump_v4_rc=") &&
                network.contains("rollback_v4_read_rc="))
        assertTrue(network.contains("applied=\${Toggles45.appliedLogValue(verifiedState)} state=\$verifiedState"))

        // Durable `applied` is written only after the verified outcome passes the runner's
        // current-generation and saved-intent gates.
        val runner = source("src/main/java/com/example/voiceapp3/tools/TtlRunner.kt")
        assertTrue(runner.contains("val ok = outcome.confirmed && current && intentSaved"))
        assertTrue(runner.contains("store.markApplied(outcome.confirmed && intentSaved, curWant, curGen, current"))
        assertTrue(network.contains("markAppliedInternal(c, ok, reason, gen)"))
        assertTrue(network.contains("Toggles45.appliedOutcome(isTtl65Active(context), applied)"))
        assertTrue(network.contains("PREF_TTL_65_APPLIED_GEN, gen"))
        assertTrue(network.contains("PREF_TTL_65_APPLIED_BOOT, bootCount(context).toLong()"))
    }
}
