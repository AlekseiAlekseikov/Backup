package com.example.voiceapp3.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class JitArtifactDiagnosticsWiringTest {

    private fun source(fileName: String): String {
        val path = "com/example/voiceapp3/tools/$fileName"
        return listOf(
            File("src/main/java/$path"),
            File("app/src/main/java/$path"),
        ).first { it.isFile }.readText()
    }

    private fun section(source: String, start: String, end: String): String {
        val from = source.indexOf(start)
        val until = source.indexOf(end, from + 1)
        assertTrue("start marker exists: $start", from >= 0)
        assertTrue("end marker exists: $end", until > from)
        return source.substring(from, until)
    }

    @Test
    fun startupAndExistingVerificationEmitTheSnapshot() {
        val appPerformance = source("AppPerformance.kt")
        val boot = section(
            appPerformance,
            "fun jitBootProbe(context: Context)",
            "private fun scheduleJitFactRetry(",
        )
        val verify = section(
            appPerformance,
            "fun verifyJitOnly(context: Context)",
            "private fun runSuCommand(",
        )
        assertTrue(boot.contains("source = \"boot\""))
        assertTrue(verify.contains("source = \"verify\""))
    }

    @Test
    fun snapshotDoesNotAddShellCommandsWritesTimersOrZygoteRestart() {
        val appPerformance = source("AppPerformance.kt")
        val snapshot = section(
            appPerformance,
            "private fun logJitArtifactDiagnostics(",
            "fun refreshJitRuntimeAsync(",
        )
        assertTrue(snapshot.contains("JitMechAndroid.selfMaps()"))
        assertTrue(snapshot.contains("context.applicationInfo.sourceDir"))
        assertTrue(snapshot.contains("inspectOatArm64"))
        for (forbidden in listOf(
            "AndroidShell.exec",
            "AdbClient.execute",
            "setprop ",
            "ctl.restart zygote",
            "postDelayed(",
            ".delete(",
            "writeText(",
            "FileOutputStream",
        )) {
            assertFalse("diagnostic helper must not contain $forbidden", snapshot.contains(forbidden))
        }
    }
}
