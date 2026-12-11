package com.example.voiceapp3.tools

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * iter33n-fix1 §3.1 — окно debounce тумблера TTL.
 *
 * Лог 08.11 (`voiceapp3 (26).log`, 20:12): первый клик честно упал (`нет uplink`, правило не
 * поставлено), второй клик через 13 с получил `✗ skipped: debounce 13424ms` — окно 30 с съело
 * нормальный повтор. Требование: повтор ON — не дольше 3 с, OFF — не блокируется вовсе.
 */
class TtlDebounceTest {

    private fun netTtl(): String = listOf(
        File("src/main/java/com/example/voiceapp3/tools/NetworkTtl.kt"),
        File("app/src/main/java/com/example/voiceapp3/tools/NetworkTtl.kt")
    ).first { it.isFile }.readText()

    // 1. Окно ON ровно 3 с.
    @Test
    fun onWindowIsThreeSeconds() {
        val s = netTtl()
        assertTrue("нет константы TTL_ON_DEBOUNCE_MS = 3_000L",
            s.contains("TTL_ON_DEBOUNCE_MS = 3_000L"))
    }

    // 2. OFF не блокируется: окно обнуляется при enabled=false.
    @Test
    fun offIsNeverDebounced() {
        val s = netTtl()
        assertTrue("окно должно зависеть от enabled",
            s.contains("val debounceMs = if (enabled) TTL_ON_DEBOUNCE_MS else 0L"))
        assertTrue("условие пропуска обязано проверять debounceMs > 0",
            s.contains("if (debounceMs > 0L && sinceLast in 0 until debounceMs)"))
    }

    // 3. Прежнее окно 30 с в тумблере не осталось (в приёмнике сети оно своё и не проверяется).
    @Test
    fun toggleNoLongerUsesThirtySeconds() {
        val s = netTtl()
        val toggle = s.substringAfter("fun setTtl65Active").substringBefore("synchronized(this)")
        assertTrue("в тумблере осталось окно 30 000 мс", !toggle.contains("30_000L"))
    }

    // 4. iter33o §2.2 — повтор детекта uplink (только для ON) при «нет uplink».
    @Test
    fun uplinkRetryOnNoUplink() {
        val s = netTtl()
        assertTrue("нужно 2 повтора детекта", s.contains("TTL_UPLINK_RETRIES = 2"))
        assertTrue("база backoff — 3 с", s.contains("TTL_UPLINK_RETRY_BASE_MS = 3_000L"))
        assertTrue("backoff ограничен 6 с", s.contains("TTL_UPLINK_RETRY_MAX_MS = 6_000L"))
        val retryBlock = s.substringAfter("var lastFinishedPath = prep.evidencePath")
            .substringBefore("markAttempt(lastFinishedPath, want, desire.generation, TtlState.Phase.TERMINAL")
        assertTrue("повтор только для ON", retryBlock.contains("if (want) {"))
        assertTrue("повтор зависит от типизированного исхода",
            retryBlock.contains("TtlAttempt.decide(current, output, attempt, TTL_UPLINK_RETRIES)"))
        assertTrue("задержка вычисляется по экспоненциальному backoff",
            retryBlock.contains("TtlAttempt.retryDelayMs(") && retryBlock.contains("Thread.sleep(pauseMs)"))
        // Детект причины: обе формы строки из лога 09.11.
        assertTrue(NetworkTtl.isNoUplink("TTL_TRY variant=none scope=\"\" v4=0 v6=0 reason=no_uplink"))
        assertTrue(NetworkTtl.isNoUplink("uplink=none v4=0 v6=0"))
        assertTrue("успешный прогон не повторяем",
            !NetworkTtl.isNoUplink("TTL_TRY variant=uplink scope=\"-o wlan0\" carplay=p2p0,usb0"))
        // Скрипт TTL не менялся: правила/санация/dedupe на месте (файл TtlScript.kt).
        val script = listOf(
            File("src/main/java/com/example/voiceapp3/tools/TtlScript.kt"),
            File("app/src/main/java/com/example/voiceapp3/tools/TtlScript.kt")
        ).first { it.isFile }.readText()
        assertTrue("dedupe на месте", script.contains("TTL_ADD_COUNT") && script.contains("dedupe()"))
    }
}
