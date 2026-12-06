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
        // Положение при построении — из подтверждённого факта.
        // §4 iter45: значение берётся один раз в `raw` — и `null` («не прочитано») больше
        // НЕ выдаётся за OFF (в заголовке появляется «состояние ещё не прочитано»).
        // iter54 §10: при `unknown` сначала ПОСЛЕДНЕЕ ИЗВЕСТНОЕ, и только затем значение из
        // снимка/дефолт — иначе подставленный default выглядел как подтверждённый факт.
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
}
