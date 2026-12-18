package com.example.voiceapp3.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/** Guarded automatic profile rounds: explicit intent, confirmed runtime/mode and bounded candidates. */
class Iter67JitLearningPolicyTest {

    private fun source(relative: String): String = listOf(
        File(relative), File("app/$relative"),
    ).first { it.isFile }.readText()

    private fun section(source: String, start: String, end: String): String {
        val from = source.indexOf(start)
        val until = source.indexOf(end, from + 1)
        assertTrue("start marker exists: $start", from >= 0)
        assertTrue("end marker exists: $end", until > from)
        return source.substring(from, until)
    }

    private fun readyRuntime() = JitLearningPolicy.RuntimeState(
        useJit = true,
        useJitProfiles = true,
        installDexoptMode = "speed-profile",
        bgDexoptMode = "speed-profile",
    )

    @Test
    fun runtimeAndResourceGateRequiresPositiveReadbacksAtInclusiveThresholds() {
        val ready = readyRuntime()
        assertEquals(JitLearningPolicy.Gate.READY, JitLearningPolicy.runtimeGate(true, ready))
        assertEquals(JitLearningPolicy.Gate.CANCEL, JitLearningPolicy.runtimeGate(false, ready))
        assertEquals(JitLearningPolicy.Gate.DEFER, JitLearningPolicy.runtimeGate(null, ready))
        assertEquals(JitLearningPolicy.Gate.DEFER, JitLearningPolicy.runtimeGate(true, null))
        assertEquals(JitLearningPolicy.Gate.CANCEL,
            JitLearningPolicy.runtimeGate(true, ready.copy(useJit = false)))
        assertEquals(JitLearningPolicy.Gate.DEFER,
            JitLearningPolicy.runtimeGate(true, ready.copy(useJit = null)))
        assertEquals(JitLearningPolicy.Gate.DEFER,
            JitLearningPolicy.runtimeGate(true, ready.copy(useJitProfiles = false)))
        assertEquals(JitLearningPolicy.Gate.DEFER,
            JitLearningPolicy.runtimeGate(true, ready.copy(installDexoptMode = null)))
        assertEquals(JitLearningPolicy.Gate.DEFER,
            JitLearningPolicy.runtimeGate(true, ready.copy(bgDexoptMode = "speed")))

        assertTrue(JitLearningPolicy.canRunAutoRound(
            true, ready, JitLearningPolicy.MIN_MEM_AVAILABLE_KB, JitLearningPolicy.MIN_DATA_FREE_BYTES,
        ))
        assertFalse(JitLearningPolicy.canRunAutoRound(
            true, ready, JitLearningPolicy.MIN_MEM_AVAILABLE_KB - 1L, JitLearningPolicy.MIN_DATA_FREE_BYTES,
        ))
        assertFalse(JitLearningPolicy.canRunAutoRound(
            true, ready, JitLearningPolicy.MIN_MEM_AVAILABLE_KB, JitLearningPolicy.MIN_DATA_FREE_BYTES - 1L,
        ))
        assertFalse(JitLearningPolicy.canRunAutoRound(true, ready, null, JitLearningPolicy.MIN_DATA_FREE_BYTES))
        assertFalse(JitLearningPolicy.canRunAutoRound(true, ready, JitLearningPolicy.MIN_MEM_AVAILABLE_KB, null))
    }

    @Test
    fun evidenceGateContentionDefersWithoutCompilingUntilFreshRuntimeRead() {
        val gate = JitEvidenceGate
        val now = 1_800_000_000_000L
        val storedDue = now + 17L * 60L * 1_000L
        assertEquals(storedDue, JitLearningPolicy.firstDueAt(now, storedDue))
        assertEquals(15L * 60L * 1_000L, JitLearningPolicy.DEFER_RETRY_DELAY_MS)

        assertTrue(gate.tryAcquire("verify_property"))
        var compileCalls = 0
        try {
            val runtimeReadAcquired = gate.tryAcquire("runtime_config:fact_retry")
            assertFalse("runtime-config read must fail closed rather than wait or reuse cached facts", runtimeReadAcquired)
            assertEquals("verify_property", gate.currentOwner())
            val runtimeReadPerformed = runtimeReadAcquired
            val runtime = if (runtimeReadPerformed) readyRuntime() else null
            val gateDecision = JitLearningPolicy.runtimeGate(true, runtime)
            assertEquals(JitLearningPolicy.Gate.DEFER, gateDecision)
            if (runtimeReadPerformed && gateDecision == JitLearningPolicy.Gate.READY) compileCalls++
            assertEquals("no compile before a fresh runtime read succeeds", 0, compileCalls)
            assertEquals("defer must preserve the already-saved due timestamp", storedDue,
                JitLearningPolicy.firstDueAt(now + 1L, storedDue))
        } finally {
            assertTrue(gate.release("verify_property"))
        }

        assertTrue("retry can acquire and perform a fresh read after release",
            gate.tryAcquire("runtime_config:fact_retry"))
        try {
            val freshRuntime = readyRuntime()
            assertEquals(JitLearningPolicy.Gate.READY, JitLearningPolicy.runtimeGate(true, freshRuntime))
            compileCalls++
        } finally {
            assertTrue(gate.release("runtime_config:fact_retry"))
        }
        assertEquals("compile is allowed only after the fresh ready read", 1, compileCalls)
    }

    @Test
    fun runtimeAndResourceParsersAreStrictAndOverflowSafe() {
        val runtime = JitLearningPolicy.parseRuntimeState(
            "JIT=true\nPROFILES=true\nINSTALL=speed-profile\nBG_DEXOPT=speed-profile\n",
        )
        assertEquals(readyRuntime(), runtime)
        assertNull(JitLearningPolicy.parseRuntimeState("unrelated=unknown\n"))
        assertEquals(358_400L, JitLearningPolicy.parseMemAvailableKb(
            "MemTotal: 2048000 kB\nMemFree: 100000 kB\nMemAvailable: 358400 kB\n",
        ))
        assertNull(JitLearningPolicy.parseMemAvailableKb("MemFree: 500000 kB\n"))
        assertNull(JitLearningPolicy.parseMemAvailableKb("MemAvailable: ? kB"))

        val df = "Filesystem 1024-blocks Used Available Capacity Mounted on\n" +
            "/dev/block/dm-4 2097152 900000 1197152 43% /data\n"
        assertEquals(1_225_883_648L, JitLearningPolicy.parseDataFreeBytes(df))
        assertNull(JitLearningPolicy.parseDataFreeBytes("Filesystem blocks used avail cap mounted\n"))
        assertNull(JitLearningPolicy.parseDataFreeBytes("/dev/dm 1 0 9223372036854775807 0% /data"))
    }

    @Test
    fun profileFilesDistinguishNonemptyEmptyAndUnknownAndCandidateState() {
        val output = """
            com.example.one|read|12|missing|0|extract|idle
            com.example.cur|missing|0|read|64|extract|idle
            com.example.empty|missing|0|missing|0|extract|idle
            com.example.unknown|unknown|0|unknown|0|extract|idle
            com.example.running|read|99|missing|0|extract|running
            com.example.done|read|99|missing|0|speed-profile|idle
            bad;touch /tmp/x|read|99|missing|0|extract|idle
        """.trimIndent()
        val parsed = JitLearningPolicy.parsePackageEvidence(output)
        assertEquals(6, parsed.size)
        assertEquals(JitLearningPolicy.CandidateState.READY,
            JitLearningPolicy.candidateState(parsed["com.example.one"]))
        assertEquals(JitLearningPolicy.CandidateState.READY,
            JitLearningPolicy.candidateState(parsed["com.example.cur"]))
        assertEquals(JitLearningPolicy.CandidateState.EMPTY_PROFILE,
            JitLearningPolicy.candidateState(parsed["com.example.empty"]))
        assertEquals(JitLearningPolicy.CandidateState.UNKNOWN,
            JitLearningPolicy.candidateState(parsed["com.example.unknown"]))
        assertEquals(JitLearningPolicy.CandidateState.RUNNING,
            JitLearningPolicy.candidateState(parsed["com.example.running"]))
        assertEquals(JitLearningPolicy.CandidateState.ALREADY_PROFILE_COMPILED,
            JitLearningPolicy.candidateState(parsed["com.example.done"]))
        assertEquals(listOf("com.example.one", "com.example.cur"),
            JitLearningPolicy.packagesWithProfiles(
                listOf("com.example.one", "com.example.empty", "com.example.cur", "bad;touch /tmp/x"),
                output,
            ))
    }

    @Test
    fun generatedProfileEvidenceShellRunsAndEmitsParsableSevenFieldRows() {
        val script = JitLearningPolicy.profileQueryCommand(listOf(
            "com.example.ready", "com.example.empty", "com.example.unknown", "com.example.running",
            "bad;touch /tmp/x",
        ))!!
        assertTrue(script.contains("/data/misc/profiles/ref/\$p/primary.prof"))
        assertTrue(script.contains("/data/misc/profiles/cur/0/\$p/primary.prof"))
        assertTrue(script.contains("sed -n 's/.*\\(status="))
        assertTrue(script.contains("printf '%s|%s|%s|%s|%s|%s|%s\\n'"))
        assertFalse(script.contains("bad;touch"))
        assertNull(JitLearningPolicy.profileQueryCommand(listOf("bad;touch /tmp/x")))

        val dir = File.createTempFile("jit-profile", "").let { it.delete(); it.mkdirs(); it }
        try {
            fun stub(name: String, body: String) {
                val file = File(dir, name)
                file.writeText("#!/bin/sh\n$body\n")
                file.setExecutable(true)
            }
            stub("stat", """
                case "${'$'}3" in
                  *com.example.empty/*) echo "stat: ${'$'}3: No such file or directory" >&2; exit 1 ;;
                  *com.example.unknown/*) echo "stat: ${'$'}3: Permission denied" >&2; exit 1 ;;
                  */ref/*) echo 128 ;;
                  */cur/*) echo 0 ;;
                  *) exit 1 ;;
                esac
            """.trimIndent())
            stub("dumpsys", """
                case "${'$'}2" in
                  com.example.already) echo 'status=speed-profile' ;;
                  *) echo 'status=extract' ;;
                esac
            """.trimIndent())
            stub("pidof", """
                if [ "${'$'}1" = "com.example.running" ]; then echo 4321; else exit 1; fi
            """.trimIndent())
            val file = File(dir, "profile-query.sh").apply { writeText(script) }
            val process = ProcessBuilder("/bin/sh", file.absolutePath).apply {
                environment()["PATH"] = dir.absolutePath + ":" + (System.getenv("PATH") ?: "/usr/bin:/bin")
                redirectErrorStream(true)
            }.start()
            val output = process.inputStream.bufferedReader().readText()
            assertTrue("shell query timed out", process.waitFor(10, TimeUnit.SECONDS))
            assertEquals(output, 0, process.exitValue())
            val evidence = JitLearningPolicy.parsePackageEvidence(output)
            assertEquals(4, evidence.size)
            assertEquals(JitLearningPolicy.CandidateState.READY,
                JitLearningPolicy.candidateState(evidence["com.example.ready"]))
            assertEquals(JitLearningPolicy.CandidateState.EMPTY_PROFILE,
                JitLearningPolicy.candidateState(evidence["com.example.empty"]))
            assertEquals(JitLearningPolicy.CandidateState.UNKNOWN,
                JitLearningPolicy.candidateState(evidence["com.example.unknown"]))
            assertEquals(JitLearningPolicy.CandidateState.RUNNING,
                JitLearningPolicy.candidateState(evidence["com.example.running"]))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun compileCommandsArePerPackageAndNeverForceOrSweepAllPackages() {
        assertEquals(
            "cmd package compile -m speed-profile com.example.safe",
            JitLearningPolicy.compileCommand("com.example.safe", "speed-profile"),
        )
        assertEquals("cmd package compile -m speed com.example.safe",
            JitLearningPolicy.compileCommand("com.example.safe", "speed"))
        val automatic = JitLearningPolicy.compileCommand("com.example.safe", "speed-profile")!!
        assertFalse(automatic.contains("-f"))
        assertFalse(automatic.contains("-a"))
        assertFalse(automatic.contains("force-stop"))
        assertNull(JitLearningPolicy.compileCommand("bad;touch /tmp/x", "speed-profile"))
        assertNull(JitLearningPolicy.compileCommand("com.example.safe", "everything"))
        assertEquals(2, JitLearningPolicy.MAX_PACKAGES_PER_ROUND)
        assertEquals(90_000L, JitLearningPolicy.INTER_PACKAGE_DELAY_MS)
    }

    @Test
    fun firstRoundAccumulatesForTwoHoursThenSchedulesDailyAndPreservesDueEvidence() {
        val now = 1_800_000_000_000L
        val first = JitLearningPolicy.firstDueAt(now, null)
        assertEquals(now + 2L * 60L * 60L * 1_000L, first)
        assertEquals(first, JitLearningPolicy.firstDueAt(now, first))
        assertEquals(0L, JitLearningPolicy.delayUntil(first + 1L, first))
        assertEquals(24L * 60L * 60L * 1_000L,
            JitLearningPolicy.dailyDueAt(now + 1L) - (now + 1L))

        val mech = source("src/main/java/com/example/voiceapp3/tools/JitMech.kt")
        val click = section(mech, "internal fun click(", "// ─────────────────────────── 2. возврат сети")
        assertTrue(click.contains("if (want && resetAutoRoundDue)"))
        assertTrue(click.contains("round_due_policy="))
        assertFalse("OFF must not remove persisted due-time evidence",
            click.contains("prefs.remove(JitLearningPolicy.NEXT_ROUND_PREF)"))
        assertTrue(click.contains("round_due_at=\$dueLabel"))

        val performance = source("src/main/java/com/example/voiceapp3/tools/AppPerformance.kt")
        val toggle = section(performance, "fun setAutoOptimize(", "fun applyJitOn(")
        assertTrue(toggle.contains("jitApplyWithZygote(app, enabled, actionGeneration"))
        assertTrue(toggle.contains("scheduleJitPostClickReconcile"))
        val postClick = section(
            performance,
            "private fun scheduleJitPostClickReconcile(",
            "/**\n     * Оптимизация видео",
        )
        val propertyProbe = postClick.indexOf("val propertyFact = runCatching")
        val staleAfterProperty = postClick.indexOf("reason=stale_generation_after_property_probe")
        val runtimeProbe = postClick.indexOf("val read = readJitLearningRuntime(source = \"post_click\")")
        val staleAfterRuntime = postClick.indexOf("reason=stale_generation_after_runtime_probe")
        val intentRead = postClick.indexOf("val intent = jitIntentState(app)")
        val staleAfterIntent = postClick.indexOf("reason=stale_generation_after_intent_read")
        assertTrue("stale UI generation after property probe skips later runtime reads",
            propertyProbe >= 0 && staleAfterProperty > propertyProbe && staleAfterProperty < runtimeProbe)
        assertTrue("stale UI generation after runtime probe skips intent reconciliation",
            runtimeProbe >= 0 && staleAfterRuntime > runtimeProbe && staleAfterRuntime < intentRead)
        assertTrue("stale UI generation after intent read skips scheduling",
            intentRead >= 0 && staleAfterIntent > intentRead)
        assertFalse("obsolete click-return scheduler must stay removed",
            performance.contains("scheduleAutoJitRoundAfterClick"))
        val schedule = section(performance, "private fun scheduleAutoJitRound(", "private fun scheduleAutoJitRoundTask(")
        assertTrue(schedule.contains("JitLearningPolicy.firstDueAt"))
        assertTrue(schedule.contains("JitLearningPolicy.NEXT_ROUND_PREF"))
        assertTrue(schedule.contains("readProfileRuntimeGate"))
        assertTrue(schedule.contains("DEFER_RETRY_DELAY_MS"))
        assertTrue(schedule.contains("due=preserved"))
    }

    @Test
    fun runtimeReadContentionIsLoggedAndAutoRetryKeepsDueWithoutCompiling() {
        val performance = source("src/main/java/com/example/voiceapp3/tools/AppPerformance.kt")
        val runtimeReader = section(
            performance,
            "private data class JitRuntimeConfigRead(",
            "fun recoverAdbd(reason: String)",
        )
        assertTrue(runtimeReader.contains("tryAcquire(evidenceOwner)"))
        assertTrue(runtimeReader.contains("AdbClient.execute(command, 5_000)"))
        assertFalse("runtime gate must not substitute LAST_JIT_FACT for a fresh four-property read",
            runtimeReader.contains("LAST_JIT_FACT"))
        assertTrue(runtimeReader.contains("released_before_observation"))
        assertTrue(runtimeReader.contains("read_in_flight"))
        assertTrue(runtimeReader.contains("gate_owner="))
        assertTrue(runtimeReader.contains("\"timeout\""))
        assertTrue(runtimeReader.contains("root_channel_unavailable"))
        assertTrue(runtimeReader.contains("parse_unknown"))

        val profileGate = section(
            performance,
            "private fun readProfileRuntimeGate(",
            "private fun readProfileCompileGate(",
        )
        assertTrue(profileGate.contains("runtimeRead.reason"))
        assertTrue(profileGate.contains("runtimeConfigReason = runtimeRead.reason"))
        assertTrue(profileGate.contains("runtimeConfigGateOwner = runtimeRead.gateOwner"))

        val schedule = section(
            performance,
            "private fun scheduleAutoJitRound(",
            "private fun scheduleAutoJitRoundTask(",
        )
        assertTrue(schedule.contains("runtime_config_reason="))
        assertTrue(schedule.contains("runtime_config_gate_owner="))
        assertTrue(schedule.contains("retry_ms="))
        assertTrue(schedule.contains("due=preserved due_at="))
        assertTrue(schedule.contains("compile=not_started"))
        val scheduleDefer = schedule.substringAfter("JitLearningPolicy.Gate.DEFER -> {")
            .substringBefore("JitLearningPolicy.Gate.READY -> {")
        assertFalse("defer must not rewrite the saved due timestamp", scheduleDefer.contains("Prefs2.putString"))

        val runner = section(
            performance,
            "private fun runAutoJitRound(",
            "private fun runProfileRoundLocked(",
        )
        assertTrue(runner.contains("runtime_config_reason="))
        assertTrue(runner.contains("runtime_config_gate_owner="))
        assertTrue(runner.contains("due=preserved"))
        assertTrue(runner.contains("compile=not_started"))
        val runnerDefer = runner.substringAfter("JitLearningPolicy.Gate.DEFER -> {")
            .substringBefore("JitLearningPolicy.Gate.READY -> Unit")
        assertFalse("defer must not rewrite the saved due timestamp", runnerDefer.contains("Prefs2.putString"))
        assertTrue("defer schedules only the fixed retry", runnerDefer.contains("DEFER_RETRY_DELAY_MS"))
        assertFalse("unknown runtime config cannot fall through to profile compilation",
            runner.substringBefore("JitLearningPolicy.Gate.READY -> Unit").contains("compileStep("))

        val retry = section(
            performance,
            "private fun scheduleJitFactRetry(",
            "private fun reportLegacyAvasSnapshot(",
        )
        assertTrue(retry.contains("lastFactSource = \"cache\""))
        assertTrue(retry.contains("lastFactSource = \"shell\""))
        assertTrue(retry.contains("fact_source="))
        assertTrue(retry.contains("fact_rc="))
        assertTrue(retry.contains("fact_reason="))
    }

    @Test
    fun autoAndManualProfileSweepsShareLockAndDoNotEnterFullSpeedHelper() {
        val performance = source("app/src/main/java/com/example/voiceapp3/tools/AppPerformance.kt")
        val manual = section(performance, "fun jitRound(", "private fun invalidateJitAutoRoundSchedule(")
        val automatic = section(performance, "private fun runAutoJitRound(", "private fun runProfileRoundLocked(")
        val runner = section(performance, "private fun runProfileRoundLocked(", "private fun packageApproval(")
        val legacy = section(performance, "internal fun jitRoundSteps(", "/** Confirmed manual speed-profile sweep")
        assertTrue(manual.contains("confirmed"))
        assertTrue(manual.contains("acquireJitCompileRunner(owner)"))
        assertTrue(manual.contains("runProfileRoundLocked"))
        assertTrue(automatic.contains("acquireJitCompileRunner(owner)"))
        assertTrue(automatic.contains("runProfileRoundLocked"))
        assertTrue(runner.contains("MAX_PACKAGES_PER_ROUND"))
        assertTrue(runner.contains("readProfileCompileGate"))
        assertTrue(runner.contains("candidateState"))
        assertTrue(runner.contains("INTER_PACKAGE_DELAY_MS"))
        assertTrue(runner.contains("generation changed immediately before compile") ||
            runner.contains("immediately before compile"))
        assertTrue(legacy.contains("mode == JIT_ROUND_MODE"))
        assertTrue(legacy.contains("acquireJitCompileRunner(owner)"))
        assertFalse("automatic runner never force-stops a target", runner.contains("am force-stop"))
        assertFalse("automatic runner never forces recompilation", runner.contains("-f"))
        assertFalse("automatic runner never invokes all-package mode", runner.contains("-a"))
        assertTrue(performance.contains("private fun compileStep("))
        assertTrue(performance.contains("readbackCompiled != true"))
        assertTrue("terminal compile success requires a readable nonempty profile",
            performance.contains("readbackProfileReady = requireProfileReadback") &&
                performance.contains("profile_nonempty="))
        assertTrue(performance.contains("jitAutoRoundTaskSequence.incrementAndGet()"))
        val mark = section(performance, "fun markJitClick()", "private fun bumpJitGeneration()")
        assertTrue("new JIT intent synchronously invalidates a pending profile pass",
            mark.contains("invalidateJitAutoRoundSchedule(\"jit_ui_click\")"))
    }
}
