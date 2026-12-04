package com.example.voiceapp3.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** iter67: автоматическое обучение ограничено реальным JIT, профилями, памятью и временем. */
class Iter67JitLearningPolicyTest {

    private fun body(source: String, name: String): String {
        val start = source.indexOf("fun $name(")
        assertTrue("function $name exists", start >= 0)
        val ends = listOf(source.indexOf("\n    fun ", start + 1),
            source.indexOf("\n    private fun ", start + 1)).filter { it >= 0 }
        val end = ends.minOrNull() ?: source.length
        return source.substring(start, end)
    }

    @Test
    fun onlyRunsWhenPreferenceRuntimeAndMemoryAllAgree() {
        val ready = JitLearningPolicy.RuntimeState(useJit = true, useJitProfiles = true)
        assertTrue(JitLearningPolicy.canRunAutoRound(true, ready, 350L * 1024L))
        assertFalse(JitLearningPolicy.canRunAutoRound(false, ready, 500L * 1024L))
        assertFalse(JitLearningPolicy.canRunAutoRound(true,
            JitLearningPolicy.RuntimeState(false, true), 500L * 1024L))
        assertFalse(JitLearningPolicy.canRunAutoRound(true,
            JitLearningPolicy.RuntimeState(true, false), 500L * 1024L))
        assertFalse(JitLearningPolicy.canRunAutoRound(true,
            JitLearningPolicy.RuntimeState(null, true), 500L * 1024L))
        assertFalse(JitLearningPolicy.canRunAutoRound(true, ready, 350L * 1024L - 1))
        assertFalse(JitLearningPolicy.canRunAutoRound(true, ready, null))
    }

    @Test
    fun readsKernelMemAvailableKilobytesPrecisely() {
        val text = "MemTotal: 2048000 kB\nMemFree: 100000 kB\nMemAvailable: 358400 kB\n"
        assertEquals(358400L, JitLearningPolicy.parseMemAvailableKb(text))
        assertNull(JitLearningPolicy.parseMemAvailableKb("MemFree: 500000 kB\n"))
        assertNull(JitLearningPolicy.parseMemAvailableKb("MemAvailable: ? kB"))
    }

    @Test
    fun onlyPackagesWithNonemptyReferenceOrCurrentProfilesAreSelected() {
        val packages = listOf("com.example.one", "com.example.empty", "com.example.cur", "bad;touch /tmp/x")
        val rows = """
            com.example.one|12|0
            com.example.empty|0|0
            com.example.cur|0|64
            bad;touch /tmp/x|999|999
        """.trimIndent()
        assertEquals(listOf("com.example.one", "com.example.cur"),
            JitLearningPolicy.packagesWithProfiles(packages, rows))
    }

    @Test
    fun profileQueryValidatesPackageNamesAndChecksBothAndroidProfileStores() {
        val script = JitLearningPolicy.profileQueryCommand(listOf("com.example.safe", "bad;touch /tmp/x"))!!
        assertTrue(script.contains("/data/misc/profiles/ref/\$p/primary.prof"))
        assertTrue(script.contains("/data/misc/profiles/cur/0/\$p/primary.prof"))
        assertTrue(script.contains("printf '%s|%s|%s\\n'"))
        assertFalse(script.contains("bad;touch"))
        assertNull(JitLearningPolicy.profileQueryCommand(listOf("bad;touch /tmp/x")))
    }

    @Test
    fun firstRoundIsTwoHoursThenDailyAndPastDueRunsImmediately() {
        val now = 1_800_000_000_000L
        val first = JitLearningPolicy.firstDueAt(now, null)
        assertEquals(now + 2L * 60L * 60L * 1000L, first)
        assertEquals(first, JitLearningPolicy.firstDueAt(now, first))
        assertEquals(0L, JitLearningPolicy.delayUntil(first + 1, first))
        assertEquals(24L * 60L * 60L * 1000L, JitLearningPolicy.dailyDueAt(now + 1) - (now + 1))
    }

    @Test
    fun speedProfileCompileIsPerPackageAndNeverForceStops() {
        val cmd = JitLearningPolicy.compileCommand("com.example.safe", "speed-profile")!!
        assertEquals("cmd package compile -m speed-profile com.example.safe", cmd)
        assertFalse(cmd.contains("force-stop"))
        assertNull(JitLearningPolicy.compileCommand("bad;touch /tmp/x", "speed-profile"))
        assertNull(JitLearningPolicy.compileCommand("com.example.safe", "everything"))
    }

    @Test
    fun appPerformanceSchedulesOnlyAfterAnExplicitEnableAndUsesPersistedDueTime() {
        val src = File("app/src/main/java/com/example/voiceapp3/tools/AppPerformance.kt").readText()
        val toggle = body(src, "setAutoOptimize")
        assertTrue(toggle.contains("jitApplyWithZygote(context, enabled)"))
        assertTrue("the click return path schedules without a new button", toggle.contains("scheduleAutoJitRoundAfterClick("))
        assertFalse("the old manual-only skip is gone", toggle.contains("zygote_restart_armed"))
        val afterClick = body(src, "scheduleAutoJitRoundAfterClick")
        assertTrue(afterClick.contains("JIT_VERIFY_INITIAL_DELAY_MS"))
        assertTrue(afterClick.contains("scheduleAutoJitRound("))

        val schedule = body(src, "scheduleAutoJitRound")
        assertTrue(schedule.contains("isAutoOptimizeEnabled"))
        assertTrue(schedule.contains("readJitLearningRuntime"))
        assertTrue(schedule.contains("JitLearningPolicy.firstDueAt"))
        assertTrue(schedule.contains("JitLearningPolicy.NEXT_ROUND_PREF"))
        assertTrue(schedule.contains("scheduleAutoJitRoundTask("))
        assertTrue(body(src, "scheduleAutoJitRoundTask").contains("BgWorker.postDelayed"))
    }

    @Test
    fun automaticRunnerChecksMemoryAndRuntimeAndCompilesOnlyProfiledPackages() {
        val src = File("app/src/main/java/com/example/voiceapp3/tools/AppPerformance.kt").readText()
        val runner = body(src, "runAutoJitRound")
        assertTrue(runner.contains("isAutoOptimizeEnabled"))
        assertTrue(runner.contains("readJitLearningRuntime"))
        assertTrue(runner.contains("readMemAvailableKb"))
        assertTrue(runner.contains("JitLearningPolicy.canRunAutoRound"))
        assertTrue(runner.contains("JitLearningPolicy.profileQueryCommand"))
        assertTrue(runner.contains("JitLearningPolicy.packagesWithProfiles"))
        assertTrue(runner.contains("jitRoundSteps"))
        assertFalse("never force-stop an app", runner.contains("am force-stop"))
        assertTrue("manual and automatic compile share safe package validation",
            body(src, "jitRoundSteps").contains("JitLearningPolicy.compileCommand"))
    }
}
