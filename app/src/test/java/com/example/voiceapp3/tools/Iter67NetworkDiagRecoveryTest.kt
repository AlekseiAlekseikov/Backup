package com.example.voiceapp3.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v67: defer the startup wlan0 snapshot until after watchdog Wi-Fi restore and link settling. */
class Iter67NetworkDiagRecoveryTest {

    @Test
    fun startupDiagnosticDelayIncludesRestoreAndAssociationWindow() {
        assertEquals("watchdog waits 15 s before restoring Wi-Fi", 15_000L, JitMech.RESTORE_DELAY_MS)
        assertEquals("allow another 15 s for wlan0 association", 15_000L,
            JitNet.WIFI_RESTORE_SETTLE_DELAY_MS)
        assertEquals("snapshot is scheduled after restore plus settle", 30_000L,
            JitNet.STARTUP_DIAG_AFTER_WIFI_RESTORE_DELAY_MS)
    }

    @Test
    fun serviceStartsWifiWatchdogBeforeSchedulingDelayedReadOnlyDiagnostic() {
        val candidates = listOf(
            File("app/src/main/java/com/example/voiceapp3/VoiceAssistantService.kt"),
            File("src/main/java/com/example/voiceapp3/VoiceAssistantService.kt")
        )
        val src = candidates.firstOrNull { it.isFile }?.readText()
            ?: error("VoiceAssistantService.kt not found from ${File(".").absolutePath}")

        val watchdog = src.indexOf("JitWatchdogService.start(this, \"service.onCreate\")")
        assertTrue("service starts the Wi-Fi recovery watchdog", watchdog >= 0)
        val diag = src.indexOf("JitNet.requestDiagOnce(", watchdog)
        assertTrue("startup network diagnostic is scheduled after the watchdog", diag > watchdog)
        val end = src.indexOf("// iter33e A2", diag)
        assertTrue("diagnostic call block is present", end > diag)
        val call = src.substring(diag, end)
        assertTrue("uses the restore-plus-settle delay",
            call.contains("delayMs = com.example.voiceapp3.tools.JitNet.STARTUP_DIAG_AFTER_WIFI_RESTORE_DELAY_MS"))
        assertTrue("still supplies the read-only Android network adapter",
            call.contains("netInfo = com.example.voiceapp3.tools.NetInfoAndroid(applicationContext)"))
        assertFalse("old 20-second startup timing is gone", call.contains("20_000L"))
    }

    @Test
    fun duplicateStartupRequestsScheduleOnlyOneDiagnosticRunner() {
        val gate = JitRef.DiagRequestGate()
        val scheduled = mutableListOf<String>()

        assertTrue("first startup request is accepted", gate.submit { scheduled += "first" })
        assertFalse("duplicate request is rejected even before collection completes",
            gate.submit { scheduled += "duplicate" })
        assertEquals("duplicate must not enqueue another runner", listOf("first"), scheduled)

        val candidates = listOf(
            File("app/src/main/java/com/example/voiceapp3/tools/JitNet.kt"),
            File("src/main/java/com/example/voiceapp3/tools/JitNet.kt")
        )
        val src = candidates.firstOrNull { it.isFile }?.readText()
            ?: error("JitNet.kt not found from ${File(".").absolutePath}")
        val entryStart = src.indexOf("fun requestDiagOnce(")
        val setupStart = src.indexOf("private fun scheduleDiagOnce(", entryStart)
        assertTrue("request entry point is present", entryStart >= 0)
        assertTrue("scheduler setup is separate from the entry point", setupStart > entryStart)
        val entry = src.substring(entryStart, setupStart)
        assertTrue("production entry uses the tested single-shot gate",
            entry.contains("diagRequestGate.submit"))
        assertTrue("duplicate before completion has an explicit reason",
            entry.contains("duplicate_request"))
        assertTrue("accepted request alone constructs the runner",
            entry.contains("scheduleDiagOnce(app, source, delayMs, netInfo)"))
    }
}
