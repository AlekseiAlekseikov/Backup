package com.example.voiceapp3.tools

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Task 4 guards: saved intent, direct readback, and process evidence cannot collapse into one state. */
class JitTask4RegressionTest {

    private class MemPrefs(private val values: MutableMap<String, Any>) : JitMech.Prefs {
        override fun putBool(key: String, value: Boolean): Boolean = true.also { values[key] = value }
        override fun getBool(key: String): Boolean? = values[key] as? Boolean
        override fun putString(key: String, value: String): Boolean = true.also { values[key] = value }
        override fun getString(key: String): String? = values[key] as? String
        override fun remove(key: String): Boolean = (values.remove(key) != null)
        override fun contains(key: String): Boolean = values.containsKey(key)
    }

    private class FakeWifi : JitMech.Wifi {
        override fun isEnabled(): Boolean? = true
        override fun setEnabled(on: Boolean): Boolean? = true
    }

    private class FakeShell : JitMech.Shell {
        val commands = mutableListOf<String>()
        override fun exec(command: String, timeoutMs: Int): Pair<Int, String> {
            commands += command
            return 0 to "accepted"
        }
    }

    @Before fun setUp() = JitMech.resetForTest()
    @After fun tearDown() = JitMech.resetForTest()

    private fun source(relativePath: String): String = listOf(
        File(relativePath), File("app/$relativePath"),
    ).first { it.isFile }.readText()

    private fun section(source: String, start: String, end: String): String {
        val from = source.indexOf(start)
        val until = source.indexOf(end, from + 1)
        assertTrue("start marker exists: $start", from >= 0)
        assertTrue("end marker exists: $end", until > from)
        return source.substring(from, until)
    }

    @Test
    fun explicitClickIntentSurvivesProcessRestartAndAppUpdate() {
        val diskLikePreferences = linkedMapOf<String, Any>()
        val beforeRestart = MemPrefs(diskLikePreferences)
        val shell = FakeShell()

        val result = JitMech.click(beforeRestart, FakeWifi(), shell, want = true) {}

        assertTrue(result.sent)
        assertEquals(1, shell.commands.size)
        assertEquals(JitMech.chainScript(true), shell.commands.single())
        assertEquals(true, beforeRestart.getBool(JitMech.KEY_PEDIDO))
        assertEquals(true, beforeRestart.getBool(JitMech.KEY_AUTO))

        // Reusing the durable preference map models process death and restore after an app update.
        val afterProcessRestart = MemPrefs(diskLikePreferences)
        assertEquals(true, afterProcessRestart.getBool(JitMech.KEY_PEDIDO))
        assertEquals(true, afterProcessRestart.getBool(JitMech.KEY_AUTO))
        assertEquals(true, JitRef.intentPositionOrNull("on"))

        // A property mismatch is diagnostic: it leaves the click request and saved intent intact.
        val mismatch = JitMech.verify(afterProcessRestart, object : JitMech.Shell {
            override fun exec(command: String, timeoutMs: Int) = 0 to "false"
        }, {})
        assertEquals(false, mismatch.ok)
        assertTrue(mismatch.notApplied)
        assertTrue(afterProcessRestart.contains(JitMech.KEY_PEDIDO))
        assertEquals(true, afterProcessRestart.getBool(JitMech.KEY_AUTO))

        val matched = JitMech.verify(afterProcessRestart, object : JitMech.Shell {
            override fun exec(command: String, timeoutMs: Int) = 0 to "true"
        }, {})
        assertEquals(true, matched.ok)
        assertFalse(afterProcessRestart.contains(JitMech.KEY_PEDIDO))
        assertEquals("clearing the one-shot request does not clear saved intent",
            true, afterProcessRestart.getBool(JitMech.KEY_AUTO))

        val afterAppUpdate = MemPrefs(diskLikePreferences)
        assertFalse(afterAppUpdate.contains(JitMech.KEY_PEDIDO))
        assertEquals(true, afterAppUpdate.getBool(JitMech.KEY_AUTO))
        assertEquals(true, JitRef.intentPositionOrNull("on"))
        val offStore = linkedMapOf<String, Any>()
        JitMech.click(MemPrefs(offStore), FakeWifi(), FakeShell(), want = false) {}
        assertEquals(false, MemPrefs(offStore).getBool(JitMech.KEY_PEDIDO))
        assertEquals(false, MemPrefs(offStore).getBool(JitMech.KEY_AUTO))

        // The runtime property is a separate read-only fact and can disagree after reboot/update.
        assertEquals(false, JitRef.switchPositionOrNull("off"))
        assertEquals(true, JitRef.intentPositionOrNull("on"))
        assertEquals("unknown", JitRef.confirmedState(
            JitRef.PropFact(JitRef.Prop.UNKNOWN, "", 137, "rc_nonzero"),
        ))
    }

    @Test
    fun clickAndReadOnlyEvidenceShareOneNonBlockingGate() {
        val adapter = source("src/main/java/com/example/voiceapp3/tools/JitMechAndroid.kt")
        val click = section(
            adapter,
            "fun click(",
            "fun watchdogStart(",
        )
        assertTrue(click.contains("val evidenceOwner = \"explicit_click\""))
        assertTrue(click.contains("JitEvidenceGate.tryAcquire(evidenceOwner)"))
        assertTrue(click.contains("JitMech.click("))
        assertTrue(click.contains("operationId, generation, uiClickId, isCurrent, resetAutoRoundDue"))
        assertTrue(click.contains("finally") && click.contains("JitEvidenceGate.release(evidenceOwner)"))
        assertTrue("a read contention refuses the click before any property chain is sent",
            click.contains("no JIT property command sent"))

        val diagnostics = source("src/main/java/com/example/voiceapp3/tools/AppPerformance.kt")
        assertTrue(diagnostics.contains("!JitEvidenceGate.tryAcquire(evidenceOwner)"))
        assertTrue(diagnostics.contains("JIT_RUNTIME_READ"))
    }

    // Existing opt-in speed-profile maintenance is separate; this guards JIT property application.
    @Test
    fun bootAndPeriodicProbesDoNotWriteSystemJitPropertiesOrSendTheClickChain() {
        val performance = source("src/main/java/com/example/voiceapp3/tools/AppPerformance.kt")
        val boot = section(
            performance,
            "fun jitBootProbe(context: Context)",
            "fun startPeriodicJitRuntimeProbe(",
        )
        val periodic = section(
            performance,
            "private fun runPeriodicJitRuntimeProbe(",
            "private fun scheduleJitFactRetry(",
        )
        for ((name, body) in listOf("boot" to boot, "periodic" to periodic)) {
            assertTrue("$name probes the read-only property", body.contains("jitRuntimeFact"))
            assertTrue("$name emits diagnostics", body.contains("logJitRuntimeFact") || body.contains("JIT_RUNTIME_FACT"))
            for (forbidden in listOf(
                "jitApplyWithZygote(",
                "JitMechAndroid.click(",
                "setprop dalvik.vm.usejit ",
                "setprop dalvik.vm.usejitprofiles ",
                "setprop persist.dalvik.vm.usejit",
                "setprop ctl.restart zygote",
            )) {
                assertFalse("$name must not apply JIT: $forbidden", body.contains(forbidden))
            }
        }
        assertTrue("periodic diagnostics are fixed-delay and non-overlapping",
            periodic.contains("scheduleNextJitRuntimeProbe(app, startedFrom)"))
    }

    @Test
    fun artifactDiagnosticsAreBoundedSerializedAndSideEffectFree() {
        val performance = source("src/main/java/com/example/voiceapp3/tools/AppPerformance.kt")
        val diagnostics = section(
            performance,
            "private fun logJitArtifactDiagnostics(",
            "fun refreshJitRuntimeAsync(",
        )
        assertTrue(diagnostics.contains("JitEvidenceGate.tryAcquire(evidenceOwner)"))
        assertTrue(diagnostics.contains("JitEvidenceGate.release(evidenceOwner)"))
        assertTrue(diagnostics.contains("JitMechAndroid.selfMapsEvidence()"))
        assertTrue(diagnostics.contains("inspectOatArm64"))
        assertTrue(diagnostics.contains("runtime_activity=${evidence.activity}"))
        assertTrue(diagnostics.contains("maps_reason=${maps.reason}"))
        assertTrue(diagnostics.contains("oat_truncated=${oat.truncated}"))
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
            assertFalse("diagnostic helper must remain read-only: $forbidden", diagnostics.contains(forbidden))
        }
    }
}
