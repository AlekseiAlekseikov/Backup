package com.example.voiceapp3.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Настоящий тумблер JIT и его связывание с фактом `getprop`.
 *
 * Референс (`w0/r7`): `toggle.setActive(getprop)` — положение берётся из ФАКТА, а не из preference;
 * текст — `master_perf_jit_on/off`. ОТЛИЧИЕ (по требованию владельца): при нечитаемом `getprop`
 * показывается «состояние неизвестно», а не ложное «выключено».
 *
 * Логика фактического положения вынесена в трёхзначный [JitRef.switchPositionOrNull], поэтому
 * `unknown` остаётся нейтральным, а не превращается в preference/default. В самой панели отдельно
 * проверяется, что программное обновление НЕ вызывает обработчик пользовательского клика.
 */
class JitUiStateTest {

    private fun code(rel: String): String =
        listOf(File(rel), File("app/$rel")).first { it.isFile }.readText()

    private fun runtimePosition(confirmed: String): Boolean? {
        val method = JitRef::class.java.methods.firstOrNull {
            it.name == "switchPositionOrNull" && it.parameterCount == 1
        }
        assertNotNull("JIT runtime position is explicitly three-valued", method)
        return method!!.invoke(JitRef, confirmed) as Boolean?
    }

    @Test
    fun confirmedOnWinsOverPreferenceOff() {
        // `getprop=true`, preference=false ⇒ тумблер включён (раньше был выключен — это и был баг).
        assertEquals(true, runtimePosition("on"))
        assertEquals("программное обновление переставляет тумблер",
            true, JitRef.switchUpdate(false, "on"))
    }

    @Test
    fun confirmedOffWinsOverPreferenceOn() {
        assertEquals(false, runtimePosition("off"))
        assertEquals(false, JitRef.switchUpdate(true, "off"))
    }

    @Test
    fun unknownHasNoPositionAndSaysUnknown() {
        assertNull("неизвестное — нейтральное состояние, не preference/default",
            runtimePosition("unknown"))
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
    fun panelProgrammaticUpdateDoesNotFireClickListener() {
        val panel = code("src/main/java/com/example/voiceapp3/ui/ToolsPanel.kt")
        val fn = panel.substring(panel.indexOf("private fun applyJitFact"), panel.indexOf("private fun jitRuntimeLineText"))
        assertTrue("слушатель снимается перед программной установкой",
            fn.contains("setOnCheckedChangeListener(null)"))
        assertTrue("и возвращается после", fn.contains("setOnCheckedChangeListener { _, checked -> listener(checked) }"))
        assertFalse("программное обновление не пишет настройку", fn.contains("addProperty(key"))
        assertFalse(fn.contains("send(\"settings.change\""))
        // Положение JIT строится только из runtime getprop-факта. При `unknown` оно `null`:
        // UI показывает нейтральное выключенное/disabled-положение, без preference/default/last-known.
        assertTrue("позиция строится только из runtime-факта",
            panel.contains("JitRef.switchPositionOrNull(jitConfirmed ?: \"unknown\")"))
        assertFalse("unknown не падает обратно на preference/last-known/default",
            panel.contains("JitRef.switchPosition(jitConfirmed ?: \"unknown\", lastKnown ?: raw ?: def)"))
        assertTrue("unknown не выдаётся за активное бинарное положение",
            panel.contains("jitPosition != null || pend != null"))
        assertTrue(panel.contains("val raw = boolState(key)"))
        assertTrue(panel.contains("состояние ещё не прочитано"))
        assertTrue("подпись про неизвестное состояние есть",
            panel.contains("состояние неизвестно"))
    }

    @Test
    fun panelRunsVerificationOnOpenAndUpdatesBothWidgets() {
        val panel = code("src/main/java/com/example/voiceapp3/ui/ToolsPanel.kt")
        assertTrue("сверка при открытии панели", panel.contains("AppPerformance.verifyJitOnly(activity)"))
        assertTrue("после ответа обновляется строка",
            panel.contains("view.text = jitRuntimeLineText(fresh, gen0)"))
        assertTrue("устаревший ответ (поколение сменилось) не применяется",
            panel.contains("JIT_UI stale_fact skipped generation_changed"))
        assertTrue("и тумблер", panel.contains("applyJitFact(fresh)"))
        assertFalse("новых кнопок JIT нет",
            panel.contains("addButton(\"JIT") || panel.contains("text = \"JIT"))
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
        val factStart = performance.indexOf("fun jitRuntimeFact(context: Context)")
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
