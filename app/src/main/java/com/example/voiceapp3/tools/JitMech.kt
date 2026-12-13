package com.example.voiceapp3.tools

import java.util.concurrent.atomic.AtomicBoolean

/**
 * iter65 — механизм JIT по референсу CentralEXAuto 3.3.9 (разбор: `docs/agent/JIT_COMPARISON_1.0.65.md`).
 *
 * Три части, как в референсе, и ничего сверх них:
 *  1. [click] — `w0.j9.onClick` + `w0/la.run`: saved intent/request + click correlation, one chain;
 *  2. [watchdogStart] / [restoreNow] — `CentralWatchdogService.onCreate` + `w0/e2`: Wi-Fi restore
 *     after 15 s from one-shot `jit_restaurar`;
 *  3. [verify] — read-only `getprop` is compared with `jit_pedido`; maps activity stays separate.
 *
 * No claim/ownership state machine or persistent system properties are used. PID evidence remains
 * in the Android adapter; correlation IDs/generations identify the explicit user action.
 * Platform services stay behind interfaces so core behavior remains JVM-testable.
 */
object JitMech {

    const val KEY_PEDIDO = "jit_pedido"
    const val KEY_AUTO = "perf_auto_otimizar"
    const val KEY_RESTAURAR = "jit_restaurar"
    /**
     * iter66 — pid zygote ДО клика (one-shot, только для доказательства рестарта; цепочка и
     * сверка его не читают). Это ключ префов приложения, не системное свойство.
     */
    const val KEY_ZYGOTE_ANTES = "jit_zygote_antes"
    const val KEY_OPERATION_ID = "jit_operation_id"
    const val KEY_GENERATION = "jit_generation"
    const val KEY_UI_CLICK_ID = "jit_ui_click_id"

    /** `mainActivity.H1(40000, …)` в `w0/la`. */
    const val CHAIN_TIMEOUT_MS = 40_000

    /** `postDelayed(new e2(…), 15000L)` в `CentralWatchdogService.onCreate`. */
    const val RESTORE_DELAY_MS = 15_000L

    /** `mainActivity2.H1(8000, "getprop dalvik.vm.usejit")` в `w0/bb`. */
    const val GETPROP_TIMEOUT_MS = 8_000

    const val GETPROP_CMD = "getprop dalvik.vm.usejit"

    interface Prefs {
        fun putBool(key: String, value: Boolean): Boolean
        fun getBool(key: String): Boolean?
        fun putString(key: String, value: String): Boolean
        fun getString(key: String): String?
        fun remove(key: String): Boolean
        fun contains(key: String): Boolean
    }

    interface Wifi {
        /** `WifiManager.isWifiEnabled`; исключение у вызывающего — это `null`. */
        fun isEnabled(): Boolean?
        fun setEnabled(on: Boolean): Boolean?
    }

    interface Shell {
        fun exec(command: String, timeoutMs: Int): Pair<Int, String>

        /**
         * 1.0.66: как [exec], но [onSent] вызывается, как только транспорт ДОКАЗАЛ доставку —
         * adbd ответил `OKAY` на `OPEN shell:<цепочка>`, т.е. shell с цепочкой на устройстве запущен.
         * Ответа (`CLSE`) после этого может не быть вовсе: процесс погибает вместе с фреймворком.
         * По умолчанию доказать доставку нечем — [onSent] не вызывается.
         */
        fun execNotify(command: String, timeoutMs: Int, onSent: () -> Unit): Pair<Int, String> =
            exec(command, timeoutMs)
    }

    interface Scheduler {
        fun postDelayed(delayMs: Long, task: () -> Unit)
    }

    // ─────────────────────────── 1. цепочка: литерал `w0/la` ───────────────────────────

    /**
     * Безопасная click-chain: DEX-порядок шагов сохранён; iter67 добавляет runtime-свойство
     * `usejitprofiles` рядом с `usejit`, только внутри явного клика, до единственного рестарта.
     * Никаких persist-записей, `/system`-изменений или boot-time применения.
     */
    fun chainScript(want: Boolean): String {
        val value = if (want) "true" else "false"
        return """
            svc wifi disable
            _n=0
            while [ ${'$'}_n -lt 20 ]; do
              [ "${'$'}(ip rule show | grep -c 'oif wlan0')" = "0" ] && break
              sleep 1; _n=${'$'}(( _n + 1 ))
            done
            for _m in ${'$'}(grep ' /data/app/' /proc/mounts | awk '{print ${'$'}2}'); do
              umount -l "${'$'}_m" 2>/dev/null
            done
            _jit_out=${'$'}(setprop dalvik.vm.usejit $value 2>&1); _jit_rc=${'$'}?
            _jit_actual=${'$'}(getprop dalvik.vm.usejit 2>&1); _jit_read_rc=${'$'}?
            _jit_out_safe=${'$'}(printf '%s' "${'$'}_jit_out" | tr '\n\r' '  ' | cut -c1-80)
            _jit_actual_safe=${'$'}(printf '%s' "${'$'}_jit_actual" | tr '\n\r ' '___' | cut -c1-32)
            [ -n "${'$'}_jit_out_safe" ] || _jit_out_safe=none
            [ -n "${'$'}_jit_actual_safe" ] || _jit_actual_safe=empty
            if [ "${'$'}_jit_rc" -eq 0 ] && [ "${'$'}_jit_read_rc" -eq 0 ] && [ "${'$'}_jit_actual" = "$value" ]; then _jit_ok=1; else _jit_ok=0; fi
            printf 'JIT_STEP name=usejit setprop_rc=%s readback_rc=%s readback=%s output=%s\n' "${'$'}_jit_rc" "${'$'}_jit_read_rc" "${'$'}_jit_actual_safe" "${'$'}_jit_out_safe"
            _prof_out=${'$'}(setprop dalvik.vm.usejitprofiles $value 2>&1); _prof_rc=${'$'}?
            _prof_actual=${'$'}(getprop dalvik.vm.usejitprofiles 2>&1); _prof_read_rc=${'$'}?
            _prof_out_safe=${'$'}(printf '%s' "${'$'}_prof_out" | tr '\n\r' '  ' | cut -c1-80)
            _prof_actual_safe=${'$'}(printf '%s' "${'$'}_prof_actual" | tr '\n\r ' '___' | cut -c1-32)
            [ -n "${'$'}_prof_out_safe" ] || _prof_out_safe=none
            [ -n "${'$'}_prof_actual_safe" ] || _prof_actual_safe=empty
            if [ "${'$'}_prof_rc" -eq 0 ] && [ "${'$'}_prof_read_rc" -eq 0 ] && [ "${'$'}_prof_actual" = "$value" ]; then _prof_ok=1; else _prof_ok=0; fi
            printf 'JIT_STEP name=usejitprofiles setprop_rc=%s readback_rc=%s readback=%s output=%s\n' "${'$'}_prof_rc" "${'$'}_prof_read_rc" "${'$'}_prof_actual_safe" "${'$'}_prof_out_safe"
            if [ "${'$'}_jit_ok" -eq 1 ] && [ "${'$'}_prof_ok" -eq 1 ]; then
              printf 'JIT_RESTART_REQUEST target=zygote status=sent\n'
              _restart_out=${'$'}(setprop ctl.restart zygote 2>&1); _restart_rc=${'$'}?
              _restart_out_safe=${'$'}(printf '%s' "${'$'}_restart_out" | tr '\n\r' '  ' | cut -c1-80)
              [ -n "${'$'}_restart_out_safe" ] || _restart_out_safe=none
              printf 'JIT_RESTART_RESULT rc=%s output=%s\n' "${'$'}_restart_rc" "${'$'}_restart_out_safe"
            else
              printf 'JIT_RESTART_REQUEST target=zygote status=skipped reason=property_readback_gate\n'
              printf 'JIT_RESTART_RESULT rc=1 output=skipped_property_readback_gate\n'
            fi
        """.trimIndent()
    }


    // ─────────────────────────── снимок сети ───────────────────────────

    data class Restaurar(val wifi: Boolean)

    /** Значение `jit_restaurar`: строго `wifi=0` / `wifi=1` (AP в JIT не переносится — решение владельца). */
    fun restaurarValue(wifiOn: Boolean): String = "wifi=" + (if (wifiOn) "1" else "0")

    /**
     * Разбор `jit_restaurar`. Референс: `^wifi=([01]),ap=([01])$`; у нас пишется `wifi=X`, а формат
     * референса принимается с игнорированием `ap`. Всё прочее — `null` (ключ не трогается, как в DEX).
     */
    fun parseRestaurar(raw: String?): Restaurar? {
        val m = RESTAURAR_RX.matchEntire(raw ?: return null) ?: return null
        return Restaurar(wifi = m.groupValues[1] == "1")
    }

    private val RESTAURAR_RX = Regex("^wifi=([01])(?:,ap=[01])?$")

    // ─────────────────────────── 1. клик ───────────────────────────

    /** Клик в полёте в ЭТОМ процессе. Пока он идёт, сверка не трогает `jit_pedido` (см. [verify]). */
    private val busy = AtomicBoolean(false)

    fun busy(): Boolean = busy.get()

    internal fun resetForTest() = busy.set(false)

    data class Click(
        val sent: Boolean,
        val refused: String?,
        val restaurar: String?,
        val prefsOk: Boolean,
        val rc: Int?,
        val out: String?,
        /** Transport proved `OPEN OKAY`; delivery is not proof of command success. */
        val delivered: Boolean = false,
        val operationId: String? = null,
        val generation: Long? = null,
        val uiClickId: Long? = null,
    )

    data class ChainStepEvidence(
        val name: String,
        val setpropRc: Int?,
        val readbackRc: Int?,
        val readback: String?,
        val output: String?,
    )

    private val CHAIN_STEP_RX = Regex(
        """^JIT_STEP name=(usejit|usejitprofiles) setprop_rc=(-?\d+) readback_rc=(-?\d+) readback=([^ ]*) output=(.*)$"""
    )

    /** Parse only markers actually returned by the remote shell; missing output stays unknown. */
    fun parseChainStepEvidence(output: String): Map<String, ChainStepEvidence> =
        output.lineSequence().mapNotNull { raw ->
            val line = raw.trim()
            val match = CHAIN_STEP_RX.matchEntire(line) ?: return@mapNotNull null
            val values = match.groupValues
            values[1] to ChainStepEvidence(
                name = values[1],
                setpropRc = values[2].toIntOrNull(),
                readbackRc = values[3].toIntOrNull(),
                readback = values[4].takeIf { it.isNotEmpty() && it != "empty" },
                output = values[5].takeIf { it.isNotEmpty() && it != "none" },
            )
        }.toMap()

    fun chainStepVerdict(step: ChainStepEvidence?, expected: Boolean): String = when {
        step == null -> "unknown_output_missing"
        step.setpropRc != 0 -> "setprop_failed"
        step.readbackRc != 0 -> "readback_failed"
        step.readback == expected.toString() -> "confirmed"
        else -> "readback_mismatch"
    }

    fun chainTransportDisposition(rc: Int, output: String, delivered: Boolean): String = when {
        rc == 137 || output.contains("ERR_ADB_TIMEOUT", ignoreCase = true) ||
            output.contains("timeout", ignoreCase = true) -> "timeout"
        !delivered -> "not_delivered"
        rc != 0 && (output.contains("ERR_ADB_IO", ignoreCase = true) ||
            output.contains("transport", ignoreCase = true) || output.contains("eof", ignoreCase = true)) -> "transport_loss"
        rc != 0 -> "transport_error"
        else -> "returned"
    }

    private fun shellLogValue(raw: String, limit: Int = 160): String = raw
        .replace("\\", "\\\\")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\"", "_")
        .replace(" ", "_")
        .replace("=", ":")
        .take(limit)

    /** Backwards-compatible entry used by the pure mechanism tests. */
    fun click(prefs: Prefs, wifi: Wifi, shell: Shell, want: Boolean, log: (String) -> Unit): Click =
        click(prefs, wifi, shell, want, log, null, null, null, isCurrent = { true })

    /**
     * `w0.j9.onClick` + `w0/la.run`. The generation check is repeated immediately before transport;
     * after `OPEN OKAY`, the operation is treated as in flight until readback.
     */
    internal fun click(
        prefs: Prefs,
        wifi: Wifi,
        shell: Shell,
        want: Boolean,
        log: (String) -> Unit,
        operationId: String?,
        generation: Long?,
        uiClickId: Long?,
        isCurrent: () -> Boolean,
        resetAutoRoundDue: Boolean = true,
    ): Click {
        val effectiveOperationId = operationId?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,48}")) }
            ?: "jit-${java.lang.Long.toHexString(System.nanoTime())}"
        if (!runCatching { isCurrent() }.getOrDefault(false)) {
            log("JIT_CLICK op_id=$effectiveOperationId ui_click_id=${uiClickId ?: "unknown"} " +
                "generation=${generation ?: "unknown"} want=$want result=BLOCKED phase=preflight reason=stale_generation transport=not_sent")
            return Click(false, "stale_generation", null, false, null, null,
                operationId = effectiveOperationId, generation = generation, uiClickId = uiClickId)
        }
        if (!busy.compareAndSet(false, true)) {
            log("JIT_CLICK op_id=$effectiveOperationId ui_click_id=${uiClickId ?: "unknown"} " +
                "generation=${generation ?: "unknown"} want=$want result=BLOCKED phase=preflight reason=busy transport=not_sent")
            return Click(false, "busy", null, false, null, null,
                operationId = effectiveOperationId, generation = generation, uiClickId = uiClickId)
        }
        try {
            if (!runCatching { isCurrent() }.getOrDefault(false)) {
                log("JIT_CLICK op_id=$effectiveOperationId ui_click_id=${uiClickId ?: "unknown"} " +
                    "generation=${generation ?: "unknown"} want=$want result=BLOCKED phase=preference_gate reason=stale_generation transport=not_sent")
                return Click(false, "stale_generation", null, false, null, null,
                    operationId = effectiveOperationId, generation = generation, uiClickId = uiClickId)
            }
            // j9: `isWifiEnabled()`, исключение ⇒ 0.
            val wifiNow = runCatching { wifi.isEnabled() }.getOrNull() ?: false
            val restaurar = restaurarValue(wifiNow)
            val okPedido = runCatching { prefs.putBool(KEY_PEDIDO, want) }.getOrDefault(false)
            val okAuto = runCatching { prefs.putBool(KEY_AUTO, want) }.getOrDefault(false)
            val okRest = runCatching { prefs.putString(KEY_RESTAURAR, restaurar) }.getOrDefault(false)
            val roundDueAt = if (want && resetAutoRoundDue)
                JitLearningPolicy.firstDueAt(System.currentTimeMillis(), null) else null
            // A newly enabled intent starts a fresh accumulation window; re-apply ON keeps its due time.
            // OFF and explicit re-apply do not erase or move existing due evidence.
            val okRound = if (roundDueAt != null)
                runCatching { prefs.putString(JitLearningPolicy.NEXT_ROUND_PREF, roundDueAt.toString()) }.getOrDefault(false)
            else true
            val storedGeneration = generation?.toString() ?: "unknown"
            val storedClickId = uiClickId?.toString() ?: "unknown"
            val okOperationId = runCatching { prefs.putString(KEY_OPERATION_ID, effectiveOperationId) }.getOrDefault(false)
            val okGeneration = runCatching { prefs.putString(KEY_GENERATION, storedGeneration) }.getOrDefault(false)
            val okClickId = runCatching { prefs.putString(KEY_UI_CLICK_ID, storedClickId) }.getOrDefault(false)
            val pedidoReadback = runCatching { prefs.getBool(KEY_PEDIDO) }.getOrNull()
            val autoReadback = runCatching { prefs.getBool(KEY_AUTO) }.getOrNull()
            val restReadback = runCatching { prefs.getString(KEY_RESTAURAR) }.getOrNull()
            val operationReadback = runCatching { prefs.getString(KEY_OPERATION_ID) }.getOrNull()
            val generationReadback = runCatching { prefs.getString(KEY_GENERATION) }.getOrNull()
            val clickReadback = runCatching { prefs.getString(KEY_UI_CLICK_ID) }.getOrNull()
            val prefsOk = okPedido && okAuto && okRest && okRound && okOperationId && okGeneration && okClickId &&
                pedidoReadback == want && autoReadback == want && restReadback == restaurar &&
                operationReadback == effectiveOperationId && generationReadback == storedGeneration && clickReadback == storedClickId
            val dueLabel = roundDueAt?.toString()
                ?: runCatching { prefs.getString(JitLearningPolicy.NEXT_ROUND_PREF) }.getOrNull()?.let { "preserved:$it" }
                ?: "preserved:absent"
            log("JIT_INTENT op_id=$effectiveOperationId ui_click_id=$storedClickId generation=$storedGeneration " +
                "source=explicit_user_action want=${if (want) "on" else "off"} " +
                "round_due_policy=${if (want && resetAutoRoundDue) "reset_accumulation_window" else "preserve"} " +
                "write_ok=${okPedido && okAuto} readback=${pedidoReadback ?: "unknown"}/${autoReadback ?: "unknown"} " +
                "prefs=${if (prefsOk) "confirmed" else "not_confirmed"}")
            log("JIT_CLICK op_id=$effectiveOperationId ui_click_id=$storedClickId generation=$storedGeneration want=$want " +
                "$KEY_PEDIDO=$pedidoReadback/$okPedido $KEY_AUTO=$autoReadback/$okAuto " +
                "$KEY_RESTAURAR=$restReadback/$okRest round_due_at=$dueLabel " +
                "readback_op=${operationReadback ?: "unknown"} readback_generation=${generationReadback ?: "unknown"} " +
                "readback_click_id=${clickReadback ?: "unknown"} prefs=${if (prefsOk) "confirmed" else "partial"}")
            if (!prefsOk) {
                log("JIT_CLICK op_id=$effectiveOperationId ui_click_id=$storedClickId generation=$storedGeneration " +
                    "result=BLOCKED phase=prefs reason=write_or_readback_failed transport=not_sent")
                return Click(false, "prefs_write_or_readback_failed", restaurar, false, null, null,
                    operationId = effectiveOperationId, generation = generation, uiClickId = uiClickId)
            }
            if (!runCatching { isCurrent() }.getOrDefault(false)) {
                if (runCatching { prefs.getString(KEY_OPERATION_ID) }.getOrNull() == effectiveOperationId) {
                    runCatching { prefs.remove(KEY_PEDIDO) }
                    runCatching { prefs.remove(KEY_OPERATION_ID) }
                    runCatching { prefs.remove(KEY_GENERATION) }
                    runCatching { prefs.remove(KEY_UI_CLICK_ID) }
                }
                log("JIT_CLICK op_id=$effectiveOperationId ui_click_id=$storedClickId generation=$storedGeneration " +
                    "result=BLOCKED phase=pre_transport reason=stale_generation transport=not_sent")
                return Click(false, "stale_generation", restaurar, false, null, null,
                    operationId = effectiveOperationId, generation = generation, uiClickId = uiClickId)
            }
            log("JIT_CLICK op_id=$effectiveOperationId generation=$storedGeneration want=$want " +
                "source=explicit_user_action expected=usejit:${if (want) "true" else "false"}," +
                "usejitprofiles:${if (want) "true" else "false"}; restart=zygote")
            val delivered = java.util.concurrent.atomic.AtomicBoolean(false)
            val (rc, out) = runCatching {
                shell.execNotify(chainScript(want), CHAIN_TIMEOUT_MS) {
                    if (delivered.compareAndSet(false, true)) {
                        log("JIT_CHAIN_SENT op_id=$effectiveOperationId ui_click_id=$storedClickId " +
                            "generation=$storedGeneration want=$want transport=open_okay " +
                            "meaning=remote_shell_started_not_success")
                    }
                }
            }.getOrElse { t -> -1 to "ERR_${t.javaClass.simpleName}" }
            val output = out ?: ""
            val delivery = delivered.get()
            val disposition = chainTransportDisposition(rc, output, delivery)
            val evidence = parseChainStepEvidence(output)
            for ((name, expected) in listOf("usejit" to want, "usejitprofiles" to want)) {
                val step = evidence[name]
                log("JIT_CHAIN_STEP op_id=$effectiveOperationId generation=$storedGeneration step=$name " +
                    "sent=${if (step == null) "unknown" else "true"} " +
                    "setprop_rc=${step?.setpropRc ?: "unknown"} readback_rc=${step?.readbackRc ?: "unknown"} " +
                    "expected=$expected readback=${step?.readback ?: "unknown"} " +
                    "result=${chainStepVerdict(step, expected)} output=${shellLogValue(step?.output.orEmpty())}")
            }
            val restartRequested = output.contains("JIT_RESTART_REQUEST target=zygote status=sent")
            val restartSkipped = output.contains("JIT_RESTART_REQUEST target=zygote status=skipped")
            val restartMatch = Regex("(?m)^JIT_RESTART_RESULT rc=(-?\\d+) output=(.*)$")
                .find(output.lineSequence().map { it.trim() }.joinToString("\n"))
            val restartRc = restartMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
            val restartOutput = restartMatch?.groupValues?.getOrNull(2)
            log("JIT_RESTART op_id=$effectiveOperationId generation=$storedGeneration " +
                "request=${when { restartRequested -> "sent"; restartSkipped -> "skipped"; else -> "unknown" }} target=zygote " +
                "rc=${restartRc ?: "unknown"} result=${when {
                    restartSkipped -> "not_sent_property_readback_gate"
                    restartRc == null -> "unknown_after_transport_return"
                    restartRc == 0 -> "request_accepted_not_restart_proof"
                    else -> "request_failed"
                }} output=${shellLogValue(restartOutput.orEmpty())}")
            log("JIT_CHAIN_RETURNED op_id=$effectiveOperationId ui_click_id=$storedClickId " +
                "generation=$storedGeneration want=$want rc=$rc delivered=$delivery " +
                "transport=$disposition result=not_confirmed raw=${shellLogValue(output)} " +
                "note=property_readback_after_restart_is_separate")
            return Click(true, null, restaurar, prefsOk, rc, output, delivery,
                effectiveOperationId, generation, uiClickId)
        } finally {
            busy.set(false)
        }
    }


    // ─────────────────────────── 2. возврат сети ───────────────────────────

    /**
     * `CentralWatchdogService.onCreate`: прочитать `jit_restaurar`, при совпадении формата удалить
     * ключ (one-shot) и через 15 с, если сервис ещё жив, вернуть Wi-Fi ([restoreNow]).
     * @return разобранный снимок или `null`, если ключа нет / формат не тот.
     */
    fun watchdogStart(
        prefs: Prefs,
        wifi: Wifi,
        scheduler: Scheduler,
        alive: () -> Boolean,
        log: (String) -> Unit
    ): Restaurar? {
        val raw = prefs.getString(KEY_RESTAURAR) ?: return null
        val r = parseRestaurar(raw)
        if (r == null) {
            log("JIT_WATCHDOG $KEY_RESTAURAR=«${raw.take(40)}» format=invalid action=none")
            return null
        }
        val removed = prefs.remove(KEY_RESTAURAR)
        log("JIT_WATCHDOG $KEY_RESTAURAR=${restaurarValue(r.wifi)} removed=$removed " +
            "restore_in_ms=$RESTORE_DELAY_MS")
        scheduler.postDelayed(RESTORE_DELAY_MS) {
            if (alive()) restoreNow(r, wifi, log)
            else log("JIT_WATCHDOG restore=skipped reason=service_destroyed (как `T2=false` в референсе)")
        }
        return r
    }

    /**
     * iter66 — сменился ли zygote: pid до клика ([KEY_ZYGOTE_ANTES]) против pid родителя нового
     * процесса. `null` — сравнивать нечего (ключа нет, мусор, pid не прочитан).
     */
    fun zygoteRestarted(antes: String?, now: Int?): Boolean? {
        val a = antes?.trim()?.toIntOrNull()?.takeIf { it > 1 } ?: return null
        val n = now?.takeIf { it > 1 } ?: return null
        return a != n
    }

    /** `w0/e2` case 1 (без AP — решение владельца). */
    fun restoreNow(r: Restaurar, wifi: Wifi, log: (String) -> Unit) {
        if (r.wifi && wifi.isEnabled() == false) runCatching { wifi.setEnabled(true) }
        log("JIT: restaurado após o restart (wifi=${r.wifi}); wifi agora=${wifi.isEnabled()}")
    }

    // ─────────────────────────── 3. сверка ───────────────────────────

    /**
     * Process-local `/proc/<pid>/maps` sample: `true` if an executable named JIT mapping was
     * observed, `false` if named mappings were non-executable in this sample, and `null` if no
     * named mapping/read was available. `false` is not evidence that JIT is globally OFF.
     */
    fun cacheExecutable(maps: String?): Boolean? {
        val lines = (maps ?: return null).lineSequence()
            .filter { it.contains("jit-cache") || it.contains("dalvik-jit-code-cache") }
            .filter { it.isNotBlank() }
            .toList()
        if (lines.isEmpty()) return null
        return lines.any { EXEC_RX.containsMatchIn(it) }
    }

    private val EXEC_RX = Regex("\\br[-w]x[ps]\\b")

    /** iter66: паузы повторного чтения неизвестного факта getprop (после загрузки канал ADB ещё поднимается). */
    val FACT_RETRY_DELAYS_MS: List<Long> = listOf(5_000L, 15_000L, 30_000L, 60_000L)

    /**
     * iter66 — повтор ЧТЕНИЯ `getprop dalvik.vm.usejit`, пока факт неизвестен: не больше
     * [FACT_RETRY_DELAYS_MS] попыток, без циклов и без записи. На первом известном значении —
     * [onKnown] и стоп. У референса этого нет (`r7` читает при открытии настроек); здесь нужно,
     * потому что тумблер не должен часами висеть в «состояние неизвестно» из-за одного таймаута.
     */
    fun retryFact(
        scheduler: Scheduler,
        read: () -> Boolean?,
        onKnown: (Boolean) -> Unit,
        log: (String) -> Unit,
        attempt: Int = 0
    ) {
        val total = FACT_RETRY_DELAYS_MS.size
        if (attempt >= total) {
            log("JIT_FACT_RETRY gave_up attempts=$attempt (факт остаётся неизвестным до открытия панели)")
            return
        }
        scheduler.postDelayed(FACT_RETRY_DELAYS_MS[attempt]) {
            val v = runCatching { read() }.getOrNull()
            log("JIT_FACT_RETRY attempt=${attempt + 1}/$total getprop=${v ?: "unknown"}")
            if (v != null) onKnown(v) else retryFact(scheduler, read, onKnown, log, attempt + 1)
        }
    }

    /** Only the direct read-only property can confirm whether the explicit click matched. */
    fun verdictOk(pedido: Boolean, getprop: Boolean): Boolean = pedido == getprop

    /** `getprop` прочитан: rc 0 и ровно `true`/`false`. Иначе — `null` (не «false»). */
    fun parseGetprop(rc: Int, out: String): Boolean? = when {
        rc != 0 -> null
        out.trim() == "true" -> true
        out.trim() == "false" -> false
        else -> null
    }

    data class Verify(
        val getprop: Boolean?,
        val pedido: Boolean?,
        val ok: Boolean?,
        /** Only a direct property mismatch is a confirmed non-application. */
        val notApplied: Boolean,
        val pedidoRemoved: Boolean,
        val skipped: String?,
        val propertyFact: JitRef.PropFact? = null,
        val operationId: String? = null,
        val generation: String? = null,
        val uiClickId: String? = null,
        val operationIdRemoved: Boolean = false,
    )

    /** Текст о подтверждённом расхождении user intent и read-only system-property факта. */
    fun notAppliedHint(v: Verify): String? = when {
        !v.notApplied -> null
        v.getprop != v.pedido -> "JIT не применился: dalvik.vm.usejit=${v.getprop}, запрошено ${v.pedido}"
        else -> null
    }

    /**
     * Read-only confirmation of the explicit click request. An executable cache map is process-local
     * runtime-activity evidence and is logged separately; one absent/non-executable sample cannot
     * prove global JIT OFF or veto a matching property readback. With no `jit_pedido`, no shell
     * command is sent. The request is removed only after the direct property matches it.
     */
    fun verify(prefs: Prefs, shell: Shell, log: (String) -> Unit): Verify {
        val operationId = runCatching { prefs.getString(KEY_OPERATION_ID) }.getOrNull()
        val generation = runCatching { prefs.getString(KEY_GENERATION) }.getOrNull()
        val uiClickId = runCatching { prefs.getString(KEY_UI_CLICK_ID) }.getOrNull()
        val correlation = "op_id=${operationId ?: "unknown"} generation=${generation ?: "unknown"} " +
            "ui_click_id=${uiClickId ?: "unknown"}"
        if (!prefs.contains(KEY_PEDIDO)) {
            log("JIT_VERIFY $correlation skipped reason=no_pedido read=none write=none")
            return Verify(null, null, null, false, false, "no_pedido",
                operationId = operationId, generation = generation, uiClickId = uiClickId)
        }
        if (busy()) {
            log("JIT_VERIFY $correlation skipped reason=click_in_flight read=none ($KEY_PEDIDO не трогается)")
            return Verify(null, prefs.getBool(KEY_PEDIDO), null, false, false, "click_in_flight",
                operationId = operationId, generation = generation, uiClickId = uiClickId)
        }
        val pedido = prefs.getBool(KEY_PEDIDO)
        if (pedido == null) {
            log("JIT_VERIFY $correlation skipped reason=pedido_unread read=none ($KEY_PEDIDO остаётся до чтения)")
            return Verify(null, null, null, false, false, "pedido_unread",
                operationId = operationId, generation = generation, uiClickId = uiClickId)
        }

        val readStartedNs = System.nanoTime()
        val (rc, out) = runCatching { shell.exec(GETPROP_CMD, GETPROP_TIMEOUT_MS) }
            .getOrElse { t -> -1 to "ERR_${t.javaClass.simpleName}" }
        val readMs = (System.nanoTime() - readStartedNs) / 1_000_000L
        val propertyFact = JitRef.parseProp(rc, out)
        val raw = propertyFact.raw
            .replace("\\", "\\\\")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\"", "\\\"")
        val getprop = when (propertyFact.value) {
            JitRef.Prop.TRUE -> true
            JitRef.Prop.FALSE -> false
            JitRef.Prop.UNKNOWN -> null
        }
        if (getprop == null) {
            log("JIT_VERIFY $correlation skipped reason=getprop_unread property=dalvik.vm.usejit rc=$rc raw=\"$raw\" " +
                "value=unknown property_reason=${propertyFact.reason} read_ms=$readMs " +
                "($KEY_PEDIDO остаётся до чтения)")
            return Verify(null, pedido, null, false, false, "getprop_unread", propertyFact,
                operationId, generation, uiClickId)
        }

        val currentPedido = runCatching { prefs.getBool(KEY_PEDIDO) }.getOrNull()
        val currentOperationId = runCatching { prefs.getString(KEY_OPERATION_ID) }.getOrNull()
        val currentGeneration = runCatching { prefs.getString(KEY_GENERATION) }.getOrNull()
        val currentUiClickId = runCatching { prefs.getString(KEY_UI_CLICK_ID) }.getOrNull()
        val requestStillCurrent = currentPedido == pedido && currentOperationId == operationId &&
            currentGeneration == generation && currentUiClickId == uiClickId
        if (busy() || !requestStillCurrent) {
            val reason = if (busy()) "click_in_flight" else "stale_request"
            log("JIT_VERIFY $correlation result=SKIP reason=$reason property=dalvik.vm.usejit:$getprop " +
                "property_rc=$rc current_pedido=${currentPedido ?: "unknown"} " +
                "current_op_id=${currentOperationId ?: "unknown"} current_generation=${currentGeneration ?: "unknown"} " +
                "current_ui_click_id=${currentUiClickId ?: "unknown"} pending_preserved=true write=none")
            return Verify(getprop, pedido, null, false, false, reason, propertyFact,
                operationId, generation, uiClickId)
        }

        val ok = verdictOk(pedido, getprop)
        val removeAttempted = ok && runCatching { prefs.remove(KEY_PEDIDO) }.getOrDefault(false)
        val removed = removeAttempted && !runCatching { prefs.contains(KEY_PEDIDO) }.getOrDefault(true)
        val operationIdRemoved = if (ok && removed) {
            val idRemoved = runCatching { prefs.remove(KEY_OPERATION_ID) }.getOrDefault(false)
            val generationRemoved = runCatching { prefs.remove(KEY_GENERATION) }.getOrDefault(false)
            val clickRemoved = runCatching { prefs.remove(KEY_UI_CLICK_ID) }.getOrDefault(false)
            log("JIT_VERIFY_CORRELATION_REMOVED op_id=${operationId ?: "unknown"} " +
                "generation=${generation ?: "unknown"} ui_click_id=${uiClickId ?: "unknown"} " +
                "op_removed=$idRemoved generation_removed=$generationRemoved click_removed=$clickRemoved")
            idRemoved
        } else false
        val notApplied = !ok && pedido
        log("JIT_VERIFY $correlation pedido=$pedido property=dalvik.vm.usejit:$getprop property_rc=$rc " +
            "property_raw=\"$raw\" property_reason=${propertyFact.reason} read_ms=$readMs " +
            "ok=$ok not_applied=$notApplied pedido_remove_attempted=$removeAttempted pedido_removed=$removed " +
            "operation_id_removed=$operationIdRemoved pedido_retained=${!removed} " +
            "maps_not_used_for_property_verdict=yes " +
            "write=${if (ok) "remove_pending_request_attempt" else "none"}")
        return Verify(getprop, pedido, ok && removed, notApplied, removed, null, propertyFact,
            operationId, generation, uiClickId, operationIdRemoved)
    }
}
