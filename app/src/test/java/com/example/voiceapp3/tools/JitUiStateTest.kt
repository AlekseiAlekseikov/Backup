package com.example.voiceapp3.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Regression coverage for the JIT user-intent toggle and separate read-only property/activity facts. */
class JitUiStateTest {

    private fun code(rel: String): String =
        listOf(File(rel), File("app/$rel")).first { it.isFile }.readText()

    private fun intentPosition(intent: String): Boolean? {
        val method = JitRef::class.java.methods.firstOrNull {
            it.name == "intentPositionOrNull" && it.parameterCount == 1
        }
        assertNotNull("saved JIT intent is explicitly three-valued", method)
        return method!!.invoke(JitRef, intent) as Boolean?
    }

    private fun runtimePosition(propertyState: String): Boolean? {
        val method = JitRef::class.java.methods.firstOrNull {
            it.name == "switchPositionOrNull" && it.parameterCount == 1
        }
        assertNotNull("property state is explicitly three-valued", method)
        return method!!.invoke(JitRef, propertyState) as Boolean?
    }

    @Test
    fun savedOnIntentStaysOnWhenReadOnlyPropertyIsFalse() {
        assertEquals(true, intentPosition("on"))
        assertEquals("actual property can disagree without moving the toggle", true, intentPosition("on"))
        assertEquals(false, runtimePosition("off"))
    }

    @Test
    fun savedOffIntentStaysOffWhenReadOnlyPropertyIsTrue() {
        assertEquals(false, intentPosition("off"))
        assertEquals(true, runtimePosition("on"))
    }

    @Test
    fun unknownHasNoPositionAndSaysUnknown() {
        assertNull("unknown saved intent stays neutral", intentPosition("unknown"))
        assertNull("unknown property readback stays neutral", runtimePosition("unknown"))
        assertNull("неизвестное не переставляется программно", JitRef.switchUpdate(true, "unknown"))
        assertNull(JitRef.switchUpdate(false, "unknown"))
        assertEquals("unknown", JitRef.confirmedState(null))
        assertEquals("unknown",
            JitRef.confirmedState(JitRef.PropFact(JitRef.Prop.UNKNOWN, "", 137, "rc_nonzero")))
    }

    @Test
    fun noRedrawWhenFactMatchesCurrentPosition() {
        assertNull(JitRef.switchUpdate(true, "on"))
        assertNull(JitRef.switchUpdate(false, "off"))
    }

    @Test
    fun panelPositionsToggleFromSavedIntentAndNeverFromPropertyReadback() {
        val panel = code("src/main/java/com/example/voiceapp3/ui/ToolsPanel.kt")
        val start = panel.indexOf("private fun addToggle(")
        val end = panel.indexOf("private fun addAppliedNote(", start)
        assertTrue("addToggle body found", start >= 0 && end > start)
        val toggle = panel.substring(start, end)
        assertTrue(toggle.contains("strState(\"perfJitPreferenceState\")"))
        assertTrue(toggle.contains("JitRef.intentPositionOrNull(jitIntent ?: \"unknown\")"))
        assertFalse(toggle.contains("JitRef.switchPositionOrNull"))
        assertTrue("unknown intent stays neutral and disabled unless click is pending",
            toggle.contains("jitPosition ?: false") && toggle.contains("jitPosition != null || pend != null"))
        assertTrue(toggle.contains("val raw = boolState(key)"))
        assertTrue(toggle.contains("намерение неизвестно"))

        val line = panel.substring(panel.indexOf("private fun addJitRuntimeLine"),
            panel.indexOf("private fun addText(", panel.indexOf("private fun addJitRuntimeLine")))
        assertTrue("property response refreshes diagnostics only", line.contains("jitRuntimeView?.text = jitRuntimeLineText(fresh, gen0)"))
        assertFalse("property response never moves the saved-intent toggle", line.contains("isChecked"))
        assertFalse("property response never posts a preference write", line.contains("settings.change"))
    }

    @Test
    fun panelRunsVerificationOnOpenAndUpdatesDiagnosticLineOnly() {
        val panel = code("src/main/java/com/example/voiceapp3/ui/ToolsPanel.kt")
        assertTrue("verification is invoked from the panel", panel.contains("AppPerformance.verifyJitOnly(activity)"))
        assertTrue("property refresh updates the read-only line",
            panel.contains("jitRuntimeView?.text = jitRuntimeLineText(fresh, gen0)"))
        assertTrue("late property data is discarded after an explicit click",
            panel.contains("JIT_UI stale_diagnostic skipped generation_changed"))
        assertFalse("readback does not reposition the user-intent toggle", panel.contains("applyJitFact(fresh)"))
        assertTrue("runtime evidence text is explicit", panel.contains("runtime activity:"))
        assertTrue("saved ON exposes a separate explicit re-apply action",
            panel.contains("Повторно применить JIT ON…") && panel.contains("confirmJitApplyOn()"))
    }

    @Test
    fun verificationIsReachableAndNotPerTick() {
        val app = code("src/main/java/com/example/voiceapp3/tools/AppPerformance.kt")
        assertTrue("сверка проверяет наличие намерения до shell",
            app.contains("JitMechAndroid.hasPedido(app)"))   // iter65: проверка намерения — JitMechAndroid
        assertTrue("и честно пишет, что снимает ключ",
            app.contains("pedido_removed="))                // iter65: поле лога JitMech.verify
        val svc = code("src/main/java/com/example/voiceapp3/VoiceAssistantService.kt")
        assertTrue("watchdog зовёт сверку только внутри ветки тяжёлых тиков",
            svc.contains("AppPerformance.verifyJitOnly(app)"))
    }

    @Test
    fun backendRefreshesRuntimeFactBeforeExposingItToUi() {
        val backend = code("src/main/java/com/example/voiceapp3/tools/ToolsBackend.kt")
        val runtimeRead = backend.indexOf("AppPerformance.jitRuntimeFact(appContext)")
        val runtimeState = backend.indexOf("addProperty(\"perfJitState\"")
        assertTrue("state() reads getprop before serializing the runtime UI state",
            runtimeRead >= 0 && runtimeState > runtimeRead)
        assertTrue("saved intent remains a separate compatibility property",
            backend.contains("addProperty(\"perfJit\", AppPerformance.isAutoOptimizeEnabled(appContext))"))
        assertTrue("saved intent certainty is exported separately",
            backend.contains("addProperty(\"perfJitIntentState\""))
        assertTrue("process-local runtime activity is exported separately",
            backend.contains("addProperty(\"perfJitRuntimeActivity\""))
        assertTrue("maps/OAT evidence carries its own sample identity",
            backend.contains("perfJitEvidencePid") && backend.contains("perfJitEvidenceTimestampMs"))
        assertTrue("snapshot keeps the exact fact returned by its own getprop read",
            backend.contains("val jitFact = AppPerformance.jitRuntimeFact(appContext)"))
        assertTrue("runtime state is derived from that local fact, not the shared cache",
            backend.contains("JitRef.confirmedState(jitFact)"))
        assertFalse("snapshot does not re-read a cache another concurrent probe can replace",
            backend.contains("AppPerformance.jitRuntimeFactCached()"))

        val bridge = code("src/main/java/com/example/voiceapp3/ui/UiBridge.kt")
        assertTrue("snapshot pushes request background state construction",
            bridge.contains("requestToolsState(\"push\", refreshTheme = true)"))
        assertTrue("state snapshots are constructed by BgWorker",
            bridge.contains("BgWorker.run(\"UiBridge.toolsState/"))
    }

    @Test
    fun openingToolsPanelRequestsRuntimeFactSeparatelyFromPedidoVerification() {
        val panel = code("src/main/java/com/example/voiceapp3/ui/ToolsPanel.kt")
        val showStart = panel.indexOf("private fun show()")
        val hideStart = panel.indexOf("private fun hide()", showStart)
        assertTrue("show() body can be located", showStart >= 0 && hideStart > showStart)
        val show = panel.substring(showStart, hideStart)
        assertTrue("cold panel open requests a state snapshot", show.contains("onNeedState(\"panel_open\")"))
        assertTrue("reopening the panel also refreshes the snapshot",
            show.contains("onNeedState(\"panel_open_refresh\")"))
        assertTrue("the performance page has its own read-only runtime refresh",
            panel.contains("AppPerformance.refreshJitRuntimeAsync(activity)"))

        val activity = code("src/main/java/com/example/voiceapp3/MainActivity.kt")
        assertTrue("the panel-open callback reaches UiBridge.requestToolsState",
            activity.contains("{ reason -> bridge.requestToolsState(reason) }"))

        val bridge = code("src/main/java/com/example/voiceapp3/ui/UiBridge.kt")
        assertTrue("requested snapshots are built off the UI thread",
            bridge.contains("BgWorker.run(\"UiBridge.toolsState/\$reason\""))
        assertTrue("the requested snapshot is delivered back to the native panel",
            bridge.contains("toolsPanel?.onToolsState(snapshot)"))

        // `no_pedido` gates the verification operation only; it must not gate the independent
        // read-only runtime fact that ToolsBackend.state() requests for the panel snapshot.
        val performance = code("src/main/java/com/example/voiceapp3/tools/AppPerformance.kt")
        val factStart = performance.indexOf("fun jitRuntimeFact(context: Context, source: String = \"read_only\")")
        val factEnd = performance.indexOf("fun jitRuntimeFactCached()", factStart)
        assertTrue("runtime fact reader can be located", factStart >= 0 && factEnd > factStart)
        val factReader = performance.substring(factStart, factEnd)
        assertTrue("runtime fact reader executes getprop directly",
            factReader.contains("JitMechAndroid.AndroidShell.exec(JitMech.GETPROP_CMD"))
        assertFalse("runtime getprop reader does not require a saved pedido",
            factReader.contains("hasPedido"))
        val verifyStart = performance.indexOf("fun verifyJitOnly(context: Context)")
        val verifyEnd = performance.indexOf("private fun runSuCommand(", verifyStart)
        assertTrue("verification body can be located", verifyStart >= 0 && verifyEnd > verifyStart)
        val verify = performance.substring(verifyStart, verifyEnd)
        assertTrue("no_pedido skip belongs to the separate verify path",
            verify.contains("JIT_PROBE skipped reason=no_pedido"))
        val pedidoCheck = verify.indexOf("JitMechAndroid.hasPedido(app)")
        val verifyCall = verify.indexOf("JitMechAndroid.verify(app)")
        assertTrue("verify checks pedido before its separate shell operation",
            pedidoCheck >= 0 && verifyCall > pedidoCheck)
    }
}
