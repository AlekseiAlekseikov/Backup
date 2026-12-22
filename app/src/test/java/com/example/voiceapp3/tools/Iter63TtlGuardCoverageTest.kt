package com.example.voiceapp3.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * iter63 generation-guard coverage for the actual production script.
 *
 * Direct `-N`/`-A` mutations must have a nearby generation guard. Owned jump/rule deletion is
 * routed through dedicated helpers, so those helpers are checked for an in-function guard and
 * exact ownership parsing. Chain-wide flush/delete operations are prohibited by the TTL safety
 * contract and are not treated as a valid rollback mechanism.
 */
class Iter63TtlGuardCoverageTest {

    private val script: String = TtlScript.build(enable = true, gen = "g63", guardGen = "g63", genFile = "/tmp/gen63")

    /** Строки-мутации: меняют таблицу, а не читают её. */
    private fun mutations(text: String): List<Pair<Int, String>> =
        text.lineSequence().withIndex()
            .map { (i, line) -> (i + 1) to line }
            .filter { (_, line) ->
                val l = line.trim()
                !l.startsWith("#") &&
                    Regex("\\b(ip6?tables)\\b").containsMatchIn(l) &&
                    Regex("(-A|-D|-F|-X|-N|-I|-R)\\s").containsMatchIn(l) &&
                    !Regex("-S\\s").containsMatchIn(l) &&
                    // откат (`ROLLBACK`) и диагностика входят сюда же: это те же мутации
                    true
            }
            .toList()

    @Test
    fun everyMutationIsPrecededByGenerationGuard() {
        val lines = script.lines()
        val missed = mutableListOf<String>()
        for ((n, line) in mutations(script)) {
            val window = (maxOf(0, n - 4) until n - 1).map { lines[it] }
            if (window.none { it.contains("_gen_ok") }) missed += "$n: ${line.trim()}"
        }
        assertTrue("мутации без guard поколения:\n" + missed.joinToString("\n"), missed.isEmpty())
    }

    @Test
    fun deletionHelpersAreGuardedAndNoChainWideMutationExists() {
        val delJump = script.substringAfter("del_owned_jump() {").substringBefore("\n}")
        assertTrue("owned jump deletion checks generation inside the helper: $delJump",
            delJump.contains("_gen_ok || exit 90"))
        assertTrue("jump deletion first requires exact ownership proof: $delJump",
            delJump.contains("owned_jump_iface"))

        val delRule = script.substringAfter("del_owned_rule() {").substringBefore("\n}")
        assertTrue("owned rule deletion checks generation inside the mutation loop: $delRule",
            delRule.contains("_gen_ok || exit 90"))
        assertTrue("rule deletion is limited to the exact owned rule helper: $delRule",
            delRule.contains("-D \"\$OUR\""))

        val dropFamily = script.substringAfter("drop_family() {").substringBefore("\nCS_V4=")
        assertTrue("cleanup delegates to exact owned-jump deletion", dropFamily.contains("del_owned_jump"))
        assertTrue("cleanup delegates to exact owned-rule deletion", dropFamily.contains("del_owned_rule"))
        assertFalse("cleanup never flushes or deletes a chain",
            dropFamily.contains(" -F ") || dropFamily.contains(" -X "))

        val legacy = script.substringAfter("legacy_chain_report() {").substringBefore("\nreport_foreign_family()")
        assertFalse("legacy reporting never calls a mutation helper",
            legacy.contains("drop_family") || legacy.contains("del_owned_jump") ||
                legacy.contains("del_owned_rule"))

        val executable = script.lineSequence()
            .filterNot { it.trimStart().startsWith("#") }
            .joinToString("\n")
        assertFalse("production TTL script contains no chain-wide flush/delete argv",
            executable.contains(" -F ") || executable.contains(" -X "))
    }

    @Test
    fun guardIsPresentInEveryModeOfTheScript() {
        // OFF-режим тоже мутирует таблицу (снятие своих правил) — guard обязан быть и там.
        val off = TtlScript.build(enable = false, gen = "g63", guardGen = "g63", genFile = "/tmp/gen63")
        assertTrue("OFF-скрипт без guard: поздний OFF снял бы правила после смены поколения",
            off.contains("_gen_ok || exit 90"))
    }
}
