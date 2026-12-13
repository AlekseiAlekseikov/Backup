package com.example.voiceapp3.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Regression guards for the process-level, read-only JIT runtime sampler. */
class JitPeriodicRuntimeProbeTest {

    private fun source(relativePath: String): String =
        listOf(File(relativePath), File("app/$relativePath"))
            .firstOrNull { it.isFile }
            ?.readText()
            ?: error("Source not found: $relativePath from ${File(".").absolutePath}")

    private fun section(source: String, start: String, end: String): String {
        val from = source.indexOf(start)
        val until = source.indexOf(end, from + 1)
        assertTrue("missing start marker: $start", from >= 0)
        assertTrue("missing end marker: $end", until > from)
        return source.substring(from, until)
    }

    @Test
    fun applicationStartsTheTimerWithoutOpeningTheToolsPanel() {
        val app = source("src/main/java/com/example/voiceapp3/App.kt")
        assertTrue(
            "Application.onCreate starts the periodic sampler",
            app.contains("AppPerformance.startPeriodicJitRuntimeProbe(") &&
                app.contains("source = \"application_onCreate\""),
        )

        val performance = source("src/main/java/com/example/voiceapp3/tools/AppPerformance.kt")
        assertTrue(performance.contains("JIT_RUNTIME_PROBE_INTERVAL_MS = 60_000L"))
        assertTrue(performance.contains("first_delay_ms=\$JIT_RUNTIME_PROBE_INTERVAL_MS"))
        assertTrue(performance.contains("interval_ms=\$JIT_RUNTIME_PROBE_INTERVAL_MS"))
    }

    @Test
    fun timerIsIdempotentAndSamplesOnFixedDelayInBackground() {
        val performance = source("src/main/java/com/example/voiceapp3/tools/AppPerformance.kt")
        val start = section(
            performance,
            "fun startPeriodicJitRuntimeProbe(",
            "private fun scheduleNextJitRuntimeProbe(",
        )
        assertTrue(start.contains("jitRuntimePeriodicStarted.compareAndSet(false, true)"))
        assertTrue(start.contains("scheduleNextJitRuntimeProbe(app, source)"))

        val schedule = section(
            performance,
            "private fun scheduleNextJitRuntimeProbe(",
            "private fun runPeriodicJitRuntimeProbe(",
        )
        assertTrue(schedule.contains("BgWorker.postDelayed("))
        assertTrue(schedule.contains("JIT_RUNTIME_PROBE_INTERVAL_MS"))

        val periodic = section(
            performance,
            "private fun runPeriodicJitRuntimeProbe(",
            "private fun scheduleJitFactRetry(",
        )
        assertTrue(periodic.contains("jitRuntimeFact(app, source = \"periodic\")"))
        assertTrue(periodic.contains("source = \"periodic\""))
        assertTrue(periodic.contains("logJitRuntimeFact("))
        assertTrue(periodic.contains("logJitArtifactDiagnostics("))
        val finallyBody = periodic.substringAfter("finally {", missingDelimiterValue = "")
            .substringBefore("\n        }")
        assertTrue("next tick is scheduled only after this probe finishes", finallyBody.contains("scheduleNextJitRuntimeProbe(app, startedFrom)"))
        assertEquals(
            "exactly one next tick is scheduled per completed probe",
            1,
            Regex("scheduleNextJitRuntimeProbe\\(app, startedFrom\\)").findAll(periodic).count(),
        )
        for (forbidden in listOf(
            "setprop ",
            "jitApplyWithZygote(",
            "verifyJitOnly(",
            "jitPendingVerify(",
            "checkPendingZygoteVerify(",
            "scheduleJitFactRetry(",
            "scheduleAutoJitRound(",
            "JitMechAndroid.hasPedido(",
        )) {
            assertFalse("periodic sampling must be read-only; found $forbidden", periodic.contains(forbidden))
        }
    }

    @Test
    fun factAndArtifactLogsCarryTheRequestedEvidenceAndPaths() {
        val performance = source("src/main/java/com/example/voiceapp3/tools/AppPerformance.kt")
        val factLog = section(
            performance,
            "private fun logJitRuntimeFact(",
            "private fun logJitArtifactDiagnostics(",
        )
        for (field in listOf(
            "timestamp_ms=",
            "elapsed_ms=",
            "read_ms=",
            "rc=",
            "raw=",
            "value=",
            "reason=",
            "write=none",
        )) {
            assertTrue("JIT_RUNTIME_FACT includes $field", factLog.contains(field))
        }

        val artifacts = section(
            performance,
            "private fun logJitArtifactDiagnostics(",
            "fun refreshJitRuntimeAsync(",
        )
        for (evidence in listOf(
            "maps_path=/proc/",
            "maps_status=",
            "dalvik_cache_path=/data/dalvik-cache/",
            "oat_arm64_path=",
            "jit_cache_exec_sample=",
            "jit_cache_map_samples=",
            "runtime_activity=",
            "ashmem_path=/dev/ashmem",
            "jit_cache_ashmem_maps=",
            "jit_cache_memfd_maps=",
            "odex=",
            "vdex=",
            "oat=",
            "art=",
        )) {
            assertTrue("JIT_ARTIFACTS includes $evidence", artifacts.contains(evidence))
        }
    }
}
