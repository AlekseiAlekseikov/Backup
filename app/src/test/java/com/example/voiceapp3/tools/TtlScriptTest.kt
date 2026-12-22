package com.example.voiceapp3.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TTL script contract tests. The old iter33 assertions for `TTL_SANITIZED`, `TTL_ADD_COUNT`, and
 * direct POSTROUTING rules were retired when ownership moved to token-derived chains and final
 * readback. These assertions follow the current generated script and fake-shell behavior.
 */
class TtlScriptTest {

    @Test
    fun enableValueSubstituted() {
        val on = TtlScript.build(true)
        val off = TtlScript.build(false)
        assertTrue("в ON-скрипте должно быть ENABLE=1:\n$on", on.contains("ENABLE=1"))
        assertTrue("в OFF-скрипте должно быть ENABLE=0", off.contains("ENABLE=0"))
        assertFalse("имя переменной не должно попадать в шелл", on.contains("enableBit"))
        assertTrue("условие по ENABLE обязано быть", on.contains("if [ \"\$ENABLE\" = \"1\" ]"))
        assertFalse("старое условие по enableBit запрещено", off.contains("if [ \"\$enableBit\""))
    }

    @Test
    fun resultLinePresent() {
        val s = TtlScript.build(true)
        assertTrue("нужна строка TTL_RESULT:\n$s", s.contains("TTL_RESULT rule_v4="))
        for (f in listOf("rule_v6=", "verify_v4=", "verify_v6=", "wire_v4=not_measured", "enable=", "scoped=", "variant=")) {
            assertTrue("в TTL_RESULT нет поля $f", s.contains(f))
        }
        assertTrue("финальная строка TTL_CHECK обязана остаться", s.contains("TTL_CHECK:"))
    }

    @Test
    fun routeSourceReason() {
        val s = TtlScript.build(true)
        assertTrue("сначала читается маршрут к контрольному адресу", s.contains("ip route get 1.1.1.1"))
        assertTrue("есть fallback на default route", s.contains("ip route show default"))
        assertTrue("при отсутствии uplink печатается причина",
            s.contains("TTL_TRY variant=none") && s.contains("reason=no_uplink"))
        assertTrue("неуспех scope отражает отсутствие uplink",
            s.contains("TTL_SCOPE result=failed") && s.contains("reason=no_uplink"))
    }

    @Test
    fun ownedJumpDeletionUsesValidatedArgumentsWithoutDynamicEval() {
        val off = TtlScript.build(false)
        assertTrue("jump specs are read one line at a time", off.contains("while IFS= read -r spec"))
        assertTrue("only exact marked jumps pass the allowlist parser", off.contains("owned_jump_iface()"))
        assertTrue("deletion uses the dedicated argv-safe helper", off.contains("del_owned_jump()"))
        assertTrue("the parsed interface is constrained before argv construction",
            off.contains("*[!A-Za-z0-9_.:@-]*") && off.contains("[ \"\$1\" = \"-o\" ]"))
        assertTrue("controlled tokenization disables pathname expansion",
            off.contains("set -f") && off.contains("IFS=' '") && off.contains("set -- \$_oj_base"))
        assertTrue("the serialized spec is passed as one quoted helper argument",
            off.contains("del_owned_jump \"\$tool\" \"\$spec\""))
        val executable = off.lineSequence()
            .filterNot { it.trimStart().startsWith("#") }
            .joinToString("\n")
        assertFalse("dynamic shell eval is prohibited",
            Regex("(?m)^\\s*eval\\b").containsMatchIn(executable))
        assertFalse("chain-wide flush/delete commands are prohibited",
            executable.contains(" -F ") || executable.contains(" -X "))
    }

    @Test
    fun scopeIsUplinkOnly() {
        val s = TtlScript.build(true)
        assertTrue("правило ставится с -o uplink", s.contains("-o \$UPLINK"))
        assertFalse("fallback 'всё кроме CarPlay' запрещён", s.contains("! -o \$CP_FIRST"))
        assertFalse("вариант exclude_carplay удалён", s.contains("exclude_carplay"))
        assertFalse("причина no_uplink_no_carplay удалена", s.contains("no_uplink_no_carplay"))
        assertTrue("uplink-CarPlay отбраковывается явно", s.contains("TTL_UPLINK_REJECT"))
        assertTrue("строка TTL_TRY остаётся", s.contains("TTL_TRY variant="))
        assertTrue("строка TTL_SCOPE остаётся", s.contains("TTL_SCOPE result="))
        assertTrue("вердикт учитывает uplink_only", s.contains("SCOPE_UPLINK_ONLY=yes"))
    }

    @Test
    fun noUplinkIsHonestFail() {
        val s = TtlScript.build(true)
        assertTrue("нужна попытка с variant=none", s.contains("TTL_TRY variant=none"))
        assertTrue("причина — no_uplink", s.contains("reason=no_uplink"))
        assertTrue("скоуп печатает failed при отсутствии uplink", s.contains("TTL_SCOPE result=failed"))
    }

    @Test
    fun foreignRulesAreReportedWithoutLeakingOrMutatingTheirSpec() {
        val st = Iter50Stand()
        st.seedRule("iptables", "POSTROUTING", "-o wlan0 -j TTL --ttl-set 64")
        val before4 = st.rules("iptables")

        val (rc, out) = st.exec(TtlScript.build(false), "foreign_off.sh")

        assertEquals("foreign rule is handled safely", 0, rc)
        assertTrue("foreign rule is diagnosed", out.contains("TTL_FOREIGN family=v4 read=ok rules=1"))
        assertEquals("foreign rule stays byte-for-byte intact", before4, st.rules("iptables"))
        val trace = out.lineSequence().firstOrNull { it.startsWith("TTL_RULE_READBACK phase=final ") }.orEmpty()
        assertTrue("final snapshot is available", trace.contains("snapshot_read_v4=ok"))
        assertFalse("structured final trace does not leak raw rules", trace.contains("--ttl-set 64"))
    }

    @Test
    fun offVerdictNeedsNoForeignRules() {
        val st = Iter50Stand()
        st.seedRule("iptables", "POSTROUTING", "-o wlan0 -j TTL --ttl-set 64")
        val before4 = st.rules("iptables")

        val (rc, out) = st.exec(TtlScript.build(false), "off_foreign.sh")

        assertEquals(0, rc)
        val offLine = out.lineSequence().firstOrNull { it.startsWith("TTL_OFF ") }.orEmpty()
        assertTrue("foreign TTL rule means partial, not successful OFF: $offLine",
            offLine.contains("result=PARTIAL reason=foreign_rules_remain"))
        assertFalse("foreign rule cannot be reported as removed", offLine.contains("result=OK"))
        assertEquals("OFF never mutates the foreign rule", before4, st.rules("iptables"))
    }

    @Test
    fun onKeepsSingleRule() {
        val st = Iter50Stand()
        val script = TtlScript.build(true)

        val (rc1, out1) = st.exec(script, "on.sh")
        assertEquals("first apply completes: $out1", 0, rc1)
        assertTrue("first apply is read back for both families: $out1",
            out1.contains("VERIFY_V4=OK") && out1.contains("VERIFY_V6=OK"))

        val (rc2, out2) = st.exec(script, "on_repeat.sh")
        assertEquals("reapply completes: $out2", 0, rc2)
        assertTrue("reapply remains verified and is not a collision: $out2",
            out2.contains("VERIFY_V4=OK") && out2.contains("VERIFY_V6=OK") &&
                !out2.contains("CHAIN_COLLISION"))
        assertEquals("one v4 chain rule and one marked uplink jump remain", listOf(
            "VAPP_TTL -m comment --comment voiceapp3:ttl:default -j TTL --ttl-set 65",
            "POSTROUTING -o wlan0 -m comment --comment voiceapp3:ttl:default -j VAPP_TTL"
        ), st.rules("iptables"))
        assertEquals("one v6 chain rule and one marked uplink jump remain", listOf(
            "VAPP_TTL -m comment --comment voiceapp3:ttl:default -j HL --hl-set 65",
            "POSTROUTING -o wlan0 -m comment --comment voiceapp3:ttl:default -j VAPP_TTL"
        ), st.rules("ip6tables"))
    }

    @Test
    fun offMessageIsOkOnlyAfterEmptyReadback() {
        val st = Iter50Stand()

        val (rc, out) = st.exec(TtlScript.build(false), "off_empty.sh")

        assertEquals("empty-table OFF completes", 0, rc)
        val offLine = out.lineSequence().firstOrNull { it.startsWith("TTL_OFF ") }.orEmpty()
        assertTrue("empty readback is explicitly confirmed: $offLine", offLine.contains("result=OK"))
        assertTrue("both supported families are verified empty",
            out.contains("VERIFY_V4=OFF_OK") && out.contains("VERIFY_V6=OFF_OK"))
        assertTrue("final summary confirms OFF", out.contains("→ OFF_OK"))
        assertEquals(emptyList<String>(), st.rules("iptables"))
        assertEquals(emptyList<String>(), st.rules("ip6tables"))
    }
}
