package com.example.voiceapp3.tools

import android.content.Context
import android.content.SharedPreferences
import android.net.wifi.WifiManager

/**
 * iter65 — Android-адаптеры для [JitMech] (механизм референса CentralEXAuto 3.3.9).
 *
 * Здесь нет логики решения: только «куда писать префы», «как спросить Wi-Fi», «через что
 * выполнить команду» и «чем отложить задачу». Вся логика и её тесты — в [JitMech].
 */
object JitMechAndroid {

    private const val TAG = "Desempenho"

    /** Лог не влияет на решение: в JVM-тесте `android.util.Log` — заглушка. */
    internal val log: (String) -> Unit = { line -> runCatching { AppLog.i(TAG, line) } }

    /**
     * Префы поверх ДВУХ хранилищ проекта (`Prefs2.cps` + `Prefs2.dpsOrNull`).
     *
     * Референс пишет три ключа одним `commit()` в одно хранилище. У нас хранилищ два (direct
     * boot), поэтому: запись — в каждое доступное (`commit`), успех = все доступные приняли и
     * хотя бы одно доступно; чтение — CPS, затем DPS (как `getString` у остального проекта);
     * удаление — из обоих. Correlation IDs/generation identify the click; no claim counters or
     * auxiliary marker files are introduced.
     */
    internal class DualPrefs(
        private val cpsProvider: () -> SharedPreferences?,
        private val dpsProvider: () -> SharedPreferences?
    ) : JitMech.Prefs {

        constructor(app: Context) : this(
            { try { Prefs2.cps(app) } catch (t: Throwable) { null } },
            { try { Prefs2.dpsOrNull(app) } catch (t: Throwable) { null } }
        )

        private fun stores(): List<SharedPreferences> =
            listOfNotNull(runCatching { cpsProvider() }.getOrNull(), runCatching { dpsProvider() }.getOrNull())

        private fun writeAll(edit: (SharedPreferences.Editor) -> SharedPreferences.Editor): Boolean {
            val all = stores()
            if (all.isEmpty()) return false
            var ok = true
            for (sp in all) ok = runCatching { edit(sp.edit()).commit() }.getOrDefault(false) && ok
            return ok
        }

        private fun <T> readFirst(key: String, read: (SharedPreferences) -> T?): T? {
            for (sp in stores()) {
                val v = runCatching { if (sp.contains(key)) read(sp) else null }.getOrNull()
                if (v != null) return v
            }
            return null
        }

        override fun putBool(key: String, value: Boolean): Boolean = writeAll { it.putBoolean(key, value) }
        override fun putString(key: String, value: String): Boolean = writeAll { it.putString(key, value) }
        override fun remove(key: String): Boolean = writeAll { it.remove(key) }

        override fun getBool(key: String): Boolean? = readFirst(key) { sp ->
            // Чужой тип под тем же ключом (мусор старых версий) — не значение, а `null`.
            runCatching { sp.getBoolean(key, false) }.getOrNull()
        }

        override fun getString(key: String): String? = readFirst(key) { sp ->
            runCatching { sp.getString(key, null) }.getOrNull()
        }

        override fun contains(key: String): Boolean =
            stores().any { runCatching { it.contains(key) }.getOrDefault(false) }
    }

    /** `WifiManager.isWifiEnabled` / `setWifiEnabled`. Ошибка ⇒ `null`. */
    internal class AndroidWifi(private val app: Context) : JitMech.Wifi {
        private fun wm(): WifiManager? =
            runCatching { app.getSystemService(Context.WIFI_SERVICE) as WifiManager }.getOrNull()

        override fun isEnabled(): Boolean? = runCatching { wm()?.isWifiEnabled }.getOrNull()

        @Suppress("DEPRECATION")
        override fun setEnabled(on: Boolean): Boolean? = runCatching { wm()?.setWifiEnabled(on) }.getOrNull()
    }

    /** Команда — одним `AdbClient.execute` (как `H1(timeout, cmd)` референса), без доставки файлом. */
    internal object AndroidShell : JitMech.Shell {
        override fun exec(command: String, timeoutMs: Int): Pair<Int, String> = runCatching {
            AdbClient.execute(command, timeoutMs)
        }.getOrElse { t -> Pair(1, "ERR_EXCEPTION:${t.javaClass.simpleName}") }

        /** iter66: тот же вызов, плюс [onSent] по `OKAY` adbd на `OPEN` (цепочка запущена на ГУ). */
        override fun execNotify(command: String, timeoutMs: Int, onSent: () -> Unit): Pair<Int, String> = runCatching {
            AdbClient.executeNotifyOpened(command, timeoutMs, onSent)
        }.getOrElse { t -> Pair(1, "ERR_EXCEPTION:${t.javaClass.simpleName}") }
    }

    /** Отложенная задача в фоновом пуле (у референса — `postDelayed` handler-а + `Thread`). */
    internal object AndroidScheduler : JitMech.Scheduler {
        override fun postDelayed(delayMs: Long, task: () -> Unit) {
            BgWorker.postDelayed("JitMech.restore", delayMs, task)
        }
    }

    /** Bounded read of this app process's maps. A partial/read failure remains unknown. */
    internal fun selfMapsRead(): JitArtifactDiagnostics.MapsRead =
        JitArtifactDiagnostics.readMaps(java.io.File("/proc/${android.os.Process.myPid()}/maps"))

    /** Compatibility view of the bounded maps excerpt; callers must not infer global JIT OFF. */
    fun selfMaps(): String? = selfMapsRead().content

    internal fun selfMapsEvidence(): JitArtifactDiagnostics.MapsEvidence =
        JitArtifactDiagnostics.inspectMaps(selfMapsRead())

    // ─────────────────────────── входы ───────────────────────────

    /** Клик тумблера (`w0.j9.onClick` + `w0/la.run`). Только из фонового потока. */
    fun click(
        app: Context,
        want: Boolean,
        operationId: String? = LogKit.currentOp(),
        generation: Long? = null,
        uiClickId: Long? = null,
        isCurrent: () -> Boolean = { true },
        resetAutoRoundDue: Boolean = true,
    ): JitMech.Click {
        if (!runCatching { isCurrent() }.getOrDefault(false)) {
            val id = operationId ?: "unknown"
            log("JIT_CLICK op_id=$id ui_click_id=${uiClickId ?: "unknown"} generation=${generation ?: "unknown"} " +
                "want=$want result=BLOCKED phase=adapter_preflight reason=stale_generation transport=not_sent")
            return JitMech.Click(false, "stale_generation", null, false, null, null,
                operationId = id, generation = generation, uiClickId = uiClickId)
        }
        val evidenceOwner = "explicit_click"
        if (!JitEvidenceGate.tryAcquire(evidenceOwner)) {
            val reason = if (JitMech.busy()) "busy" else "evidence_busy"
            val gateOwner = JitEvidenceGate.currentOwner() ?: "released_before_observation"
            log("JIT_CLICK op_id=${operationId ?: "unknown"} ui_click_id=${uiClickId ?: "unknown"} " +
                "generation=${generation ?: "unknown"} refused=$reason want=$want read=none write=none " +
                "gate_owner=$gateOwner (read-only evidence probe in flight; no JIT property command sent)")
            return JitMech.Click(false, reason, null, false, null, null,
                operationId = operationId, generation = generation, uiClickId = uiClickId)
        }
        return try {
            val prefs = DualPrefs(app)
            // iter66: pid zygote ДО клика — чтобы после рестарта доказать, что zygote сменился.
            // Пишется только после получения gate: property/maps diagnostics не могут race-click.
            if (!JitMech.busy()) {
                val pid = zygotePid()
                val pidWrite = pid?.let { runCatching { prefs.putString(JitMech.KEY_ZYGOTE_ANTES, it.toString()) }.getOrDefault(false) }
                    ?: false
                val pidReadback = runCatching { prefs.getString(JitMech.KEY_ZYGOTE_ANTES) }.getOrNull()
                log("JIT_ZYGOTE before op_id=${operationId ?: "unknown"} generation=${generation ?: "unknown"} " +
                    "ui_click_id=${uiClickId ?: "unknown"} pid=${pid ?: "unknown"} saved=${pidReadback ?: "unknown"} " +
                    "write_ok=$pidWrite readback_ok=${pid != null && pidReadback == pid.toString()} want=$want " +
                    "(родитель процесса приложения = zygote64; его перезапускает ctl.restart zygote)")
            }
            JitMech.click(
                prefs, AndroidWifi(app), AndroidShell, want, log,
                operationId, generation, uiClickId, isCurrent, resetAutoRoundDue,
            )
        } finally {
            JitEvidenceGate.release(evidenceOwner)
        }
    }

    /** `CentralWatchdogService.onCreate` → 15 с → `w0/e2`. Возвращается сразу. */
    fun watchdogStart(app: Context, alive: () -> Boolean): JitMech.Restaurar? {
        val prefs = DualPrefs(app)
        val r = JitMech.watchdogStart(prefs, AndroidWifi(app), AndroidScheduler, alive, log)
        if (r != null) {
            // iter66: доказательство рестарта (zygote_pid сменился) — без shell, по getppid.
            val operationId = prefs.getString(JitMech.KEY_OPERATION_ID) ?: "unknown"
            val generation = prefs.getString(JitMech.KEY_GENERATION) ?: "unknown"
            val uiClickId = prefs.getString(JitMech.KEY_UI_CLICK_ID) ?: "unknown"
            val antes = prefs.getString(JitMech.KEY_ZYGOTE_ANTES)
            val pidRemoved = prefs.remove(JitMech.KEY_ZYGOTE_ANTES)
            val now = zygotePid()
            log("JIT_ZYGOTE after op_id=$operationId generation=$generation ui_click_id=$uiClickId " +
                "pid=${now ?: "unknown"} before=${antes ?: "unknown"} before_removed=$pidRemoved " +
                "restarted=${JitMech.zygoteRestarted(antes, now) ?: "unknown"}")
            // Строка `wifi agora=` пишется сразу после setWifiEnabled(true), когда Wi-Fi ещё
            // включается (как в референсе) — поэтому отдельное подтверждение через 10 с, только чтение.
            if (r.wifi) {
                AndroidScheduler.postDelayed(JitMech.RESTORE_DELAY_MS + 10_000L) {
                    log("JIT_WIFI_CONFIRM wifi_now=${AndroidWifi(app).isEnabled()} " +
                        "(через 10 с после возврата; только чтение)")
                }
            }
        }
        return r
    }

    /** iter66: pid zygote, из которого запущен этот процесс (`getppid`, без shell). */
    fun zygotePid(): Int? = runCatching { android.system.Os.getppid() }.getOrNull()?.takeIf { it > 1 }

    /** Read-only confirmation of an explicit click; the bounded property probe is single-flight. */
    fun verify(app: Context): JitMech.Verify {
        val prefs = DualPrefs(app)
        if (!prefs.contains(JitMech.KEY_PEDIDO)) return JitMech.verify(prefs, AndroidShell, log)
        val evidenceOwner = "verify_property"
        if (!JitEvidenceGate.tryAcquire(evidenceOwner)) {
            val pedido = prefs.getBool(JitMech.KEY_PEDIDO)
            val operationId = prefs.getString(JitMech.KEY_OPERATION_ID)
            val generation = prefs.getString(JitMech.KEY_GENERATION)
            val uiClickId = prefs.getString(JitMech.KEY_UI_CLICK_ID)
            val gateOwner = JitEvidenceGate.currentOwner() ?: "released_before_observation"
            log("JIT_VERIFY op_id=${operationId ?: "unknown"} generation=${generation ?: "unknown"} " +
                "ui_click_id=${uiClickId ?: "unknown"} skipped reason=evidence_busy read=none " +
                "gate_owner=$gateOwner pedido=${pedido ?: "unknown"} pending_preserved=true write=none")
            return JitMech.Verify(
                getprop = null,
                pedido = pedido,
                ok = null,
                notApplied = false,
                pedidoRemoved = false,
                skipped = "evidence_busy",
                operationId = operationId,
                generation = generation,
                uiClickId = uiClickId,
            )
        }
        return try {
            JitMech.verify(prefs, AndroidShell, log)
        } finally {
            JitEvidenceGate.release(evidenceOwner)
        }
    }

    /** Есть ли `jit_pedido` — локально, без shell. */
    fun hasPedido(app: Context): Boolean = DualPrefs(app).contains(JitMech.KEY_PEDIDO)
}
