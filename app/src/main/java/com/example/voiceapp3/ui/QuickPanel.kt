package com.example.voiceapp3.ui

import android.app.Activity
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.example.voiceapp3.R
import com.example.voiceapp3.car.HvacPanelState
import com.example.voiceapp3.car.HvacReadContext
import com.example.voiceapp3.handlers.VehicleModeModel
import com.example.voiceapp3.handlers.VehicleModePreferences
import com.example.voiceapp3.nav.NavTheme
import com.example.voiceapp3.tools.AppLog
import com.google.gson.JsonObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Нативная вкладка «Быстрый доступ» (замена HTML-панели `quick` в index.html).
 *
 * Статика (заголовок, подписи секций, контейнеры) — в `view_quick_panel.xml`.
 * Здесь строятся кнопки: режимы, рекуперация, обдув с рециркуляцией, обогрев
 * и сиденья. Вид повторяет CSS прежней панели; палитра — из [NavTheme] плюс
 * `--sel`/`--onsel` по теме (в NavTheme их нет, значения взяты из CSS шелла).
 *
 * Каждое нажатие отправляет действие через JS-мост. Режим движения и
 * рекуперация показывают сохранённые подтверждённые значения и обновляются из prefs,
 * пока панель видима; HVAC-плитки отображают только readback VHAL/props. Для лобового
 * запрос пользователя показывается отдельным pending-маркером до совпадающего readback
 * или ограниченного timeout и никогда не подменяет факт. Если readback отсутствует,
 * нечитаем или конфликтует, статус неизвестен; панель перечитывает состояние, пока видима.
 *
 * Геометрию накрытия задаёт JS (`quick.frame`) по прямоугольнику #content.
 */
class QuickPanel(
    private val activity: Activity,
    private val readHvacState: (HvacReadContext) -> HvacPanelState,
    /** Отправка события в JS-мост, как у JS-вызова GeelyNative.onEvent. */
    private val send: (name: String, json: String) -> Unit,
) {
    private val view: ScrollView = activity.findViewById(R.id.quickPanel)
    private val modesBox: LinearLayout = activity.findViewById(R.id.quickModes)
    private val recupBox: LinearLayout = activity.findViewById(R.id.quickRecup)
    private val airBox: LinearLayout = activity.findViewById(R.id.quickAir)
    private val heatBox: LinearLayout = activity.findViewById(R.id.quickHeat)
    private val title: TextView = activity.findViewById(R.id.quickTitle)
    private val subtitle: TextView = activity.findViewById(R.id.quickSubtitle)
    private val airStatus: TextView = activity.findViewById(R.id.quickAirStatus)
    private val heatStatus: TextView = activity.findViewById(R.id.quickHeatStatus)
    private val sections: List<TextView> = listOf(
        R.id.quickSectMode, R.id.quickSectRecup, R.id.quickSectAir, R.id.quickSectHeat,
    ).map { activity.findViewById(it) }

    private val density = activity.resources.displayMetrics.density

    /** Команды и readback идут в фоне, чтобы не блокировать UI-поток. */
    private val out = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "quick-hvac-bridge").apply { isDaemon = true }
    }
    private var hvacPolling: ScheduledFuture<*>? = null
    private var pendingWindshieldHeatTimeout: ScheduledFuture<*>? = null
    private val hvacPollSequence = AtomicLong(0L)
    private val windshieldActionSequence = AtomicLong(0L)
    @Volatile private var panelSessionId = 0L

    private data class PendingWindshieldHeatRequest(
        val sequence: Long,
        val requestedOn: Boolean,
        val startedElapsedRealtimeMillis: Long,
    )

    private var pendingWindshieldHeatRequest: PendingWindshieldHeatRequest? = null
    private var lastSnapshotFailureSignature: String? = null
    private var lastSnapshotFailureElapsedRealtimeMillis: Long? = null

    private var palette: NavTheme = NavTheme.byId(null)
    private var selBg: Int = SEL_SEPIA.first
    private var selFg: Int = SEL_SEPIA.second
    @Volatile private var visible = false

    // null означает, что ещё нет подтверждённого сохранённого режима; UI не придумывает default.
    private var modeSel: String? = null
    private var recupSel: String? = null
    // Нативная панель не хранит намерение HVAC; null = достоверного текущего readback-факта нет.
    private var hvacState = HvacPanelState()

    init {
        view.visibility = View.GONE
        applyPalette()
    }

    /** Тема шелла (ui.theme): палитра и перерисовка видимой панели. */
    fun setTheme(id: String?) {
        palette = NavTheme.byId(id)
        val pair = SEL_BY_THEME[palette.id] ?: SEL_SEPIA
        selBg = pair.first
        selFg = pair.second
        applyPalette()
        if (visible) rebuild()
    }

    /**
     * Геометрия из JS (`quick.frame`): активна ли вкладка и прямоугольник
     * #content в физических пикселях. [fresh] обновляет только сохранённые
     * режим движения/рекуперацию; HVAC перечитывается из VHAL независимо.
     */
    fun onFrame(active: Boolean, x: Float, y: Float, w: Float, h: Float, fresh: Boolean) {
        if (!active) {
            hide()
            return
        }
        if (!visible) show()
        else if (fresh) {
            resetState()
            rebuild()
        }
        if (w >= 1f && h >= 1f) {
            val lp = view.layoutParams as? FrameLayout.LayoutParams
                ?: FrameLayout.LayoutParams(0, 0)
            lp.width = w.roundToInt()
            lp.height = h.roundToInt()
            lp.leftMargin = x.roundToInt()
            lp.topMargin = y.roundToInt()
            view.layoutParams = lp
        }
    }

    private fun show() {
        panelSessionId += 1L
        visible = true
        resetState()
        rebuild()
        view.visibility = View.VISIBLE
        view.scrollTo(0, 0)
        view.bringToFront()
        startHvacPolling()
    }

    private fun hide() {
        if (!visible) return
        visible = false
        hvacPolling?.cancel(false)
        hvacPolling = null
        // Как в v69, скрытие панели очищает readback: следующая сессия начнётся с «нет данных».
        hvacState = HvacPanelState()
        view.visibility = View.GONE
    }

    fun dispose() {
        visible = false
        hvacPolling?.cancel(false)
        hvacPolling = null
        pendingWindshieldHeatTimeout?.cancel(false)
        pendingWindshieldHeatTimeout = null
        out.shutdownNow()
    }

    private fun startHvacPolling() {
        if (hvacPolling != null || out.isShutdown) return
        out.execute { refreshHvacSnapshot("panel_open") }
        hvacPolling = out.scheduleWithFixedDelay(
            { refreshHvacSnapshot("poll") },
            HVAC_REFRESH_MS,
            HVAC_REFRESH_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun refreshHvacSoon() {
        if (!visible || out.isShutdown) return
        out.schedule(
            { refreshHvacSnapshot("post_action") },
            HVAC_ACTION_READBACK_DELAY_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    /** Читаем prefs/VHAL вне UI-потока, затем обновляем видимую панель только по фактам. */
    private fun refreshHvacSnapshot(trigger: String) {
        if (!visible) return
        val modes = runCatching {
            VehicleModeModel.driveLabel(VehicleModePreferences.savedDrive(activity)) to
                VehicleModeModel.recupLabel(VehicleModePreferences.savedRecup(activity))
        }.onFailure {
            Log.w(TAG, "mode prefs read failed; retaining last displayed confirmed selection", it)
        }.getOrNull()
        val readContext = HvacReadContext(
            trigger = trigger,
            panelVisible = visible,
            panelSessionId = panelSessionId,
            pollSequence = hvacPollSequence.incrementAndGet(),
            wallTimeMillis = System.currentTimeMillis(),
            elapsedRealtimeMillis = SystemClock.elapsedRealtime(),
        )
        val snapshot = try {
            readHvacState(readContext).also {
                lastSnapshotFailureSignature = null
                lastSnapshotFailureElapsedRealtimeMillis = null
            }
        } catch (error: Throwable) {
            logSnapshotFailureIfChanged(error, readContext)
            HvacPanelState(windshieldHeatReadbackReason = "get_failed_reader_${error.javaClass.simpleName}")
        }
        activity.runOnUiThread {
            if (!visible) return@runOnUiThread
            modes?.let { (drive, recup) ->
                if (drive != modeSel || recup != recupSel) {
                    modeSel = drive
                    recupSel = recup
                    buildModes()
                    buildRecup()
                }
            }
            val stateChanged = snapshot != hvacState
            val pendingResolved = resolveWindshieldPendingFromReadback(snapshot)
            if (!stateChanged && !pendingResolved) return@runOnUiThread
            hvacState = snapshot
            if (stateChanged) buildAir()
            buildHeat()
        }
    }

    private fun logSnapshotFailureIfChanged(error: Throwable, context: HvacReadContext) {
        val signature = error.javaClass.simpleName.ifEmpty { "UnknownFailure" }
        val elapsed = context.elapsedRealtimeMillis
        val heartbeatDue = lastSnapshotFailureElapsedRealtimeMillis?.let {
            elapsed < it || elapsed - it >= HVAC_DIAGNOSTIC_HEARTBEAT_MS
        } ?: true
        if (signature == lastSnapshotFailureSignature && !heartbeatDue && context.trigger != "panel_open") return
        lastSnapshotFailureSignature = signature
        lastSnapshotFailureElapsedRealtimeMillis = elapsed
        logHvacEvent(
            "HVAC_WINDSHIELD_SNAPSHOT_FAILURE source=quick_panel_reader trigger=${context.trigger} " +
                "panel_session=${context.panelSessionId} poll_seq=${context.pollSequence} " +
                "wall_ms=${context.wallTimeMillis} elapsed_ms=${context.elapsedRealtimeMillis} " +
                "reason=reader_exception_$signature",
        )
    }

    private fun resetState() {
        modeSel = VehicleModeModel.driveLabel(VehicleModePreferences.savedDrive(activity))
        recupSel = VehicleModeModel.recupLabel(VehicleModePreferences.savedRecup(activity))
    }

    private fun rebuild() {
        buildModes()
        buildRecup()
        buildAir()
        buildHeat()
    }

    private fun applyPalette() {
        val p = palette
        view.background = rounded(p.card, CARD_RADIUS_DP)
        title.setTextColor(p.ink)
        subtitle.setTextColor(p.muted)
        airStatus.setTextColor(p.muted)
        heatStatus.setTextColor(p.muted)
        sections.forEach { it.setTextColor(p.muted) }
    }

    // ── Режим движения: 3 кнопки в ряд ──────────────────────────────────────

    private fun buildModes() {
        modesBox.removeAllViews()
        val cells = listOf(
            Triple("Эко", "🌱", "max запас"),
            Triple("Комфорт", "☁", "баланс"),
            Triple("Спорт", "⚡", "динамика"),
        ).map { (value, icon, sub) -> modeCell(value, icon, sub) }
        addGrid(modesBox, cells, cols = 3)
    }

    private fun modeCell(value: String, icon: String, sub: String): View {
        val p = palette
        val on = value == modeSel
        val fg = if (on) p.onbtn else p.ink
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4f), dp(12f), dp(4f), dp(12f))
            background = rounded(if (on) p.btn else p.card2, 15f)
            setOnClickListener {
                // Keep the confirmed highlight unchanged until a VHAL readback updates prefs.
                toast("Запрос режима: $value")
                dispatch("drive.mode", JsonObject().apply { addProperty("mode", value) })
                refreshHvacSoon()
            }
        }
        box.addView(
            text(icon, 23f, fg, bold = false),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = dp(5f) },
        )
        box.addView(text(value, 13.5f, fg, bold = true))
        box.addView(
            text(sub, 11f, if (on) NavTheme.alphaOf(p.onbtn, 0xB3) else p.muted, bold = false),
        )
        return box
    }

    // ── Рекуперация: сегментированный переключатель ─────────────────────────

    private fun buildRecup() {
        recupBox.removeAllViews()
        recupBox.background = rounded(palette.card2, 13f)
        recupBox.setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
        listOf("Низкая", "Средняя", "Высокая").forEachIndexed { i, value ->
            val on = value == recupSel
            val tv = TextView(activity).apply {
                text = value
                textSize = 13.5f
                gravity = Gravity.CENTER
                isSingleLine = true
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(2f), dp(10f), dp(2f), dp(10f))
                setTextColor(if (on) selFg else palette.muted)
                background = if (on) rounded(selBg, 9f) else null
                if (on) elevation = dp(2f).toFloat()
                setOnClickListener {
                    // The segmented selection reflects saved confirmed prefs, not this pending intent.
                    toast("Запрос рекуперации: $value")
                    dispatch("drive.recup", JsonObject().apply { addProperty("value", value) })
                    refreshHvacSoon()
                }
            }
            recupBox.addView(
                tv,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (i > 0) marginStart = dp(4f)
                },
            )
        }
    }

    // ── Обдув: 5 направлений + рециркуляция ─────────────────────────────────

    private fun buildAir() {
        airBox.removeAllViews()
        val knownDirection = hvacState.airflowDirection != null
        val cells = AIR_ITEMS.map { (value, label, icon) ->
            val on = hvacState.airflowDirection == airflowValue(value)
            tile(
                label = label,
                icon = icon,
                fg = if (on) palette.onbtn else palette.ink,
                bg = if (on) palette.btn else palette.card2,
                strokeColor = if (knownDirection) null else palette.muted,
            ) {
                toast("Запрос обдува: $value")
                dispatch("climate.air", JsonObject().apply {
                    addProperty("value", value)
                    addProperty("on", true)
                })
                refreshHvacSoon()
            }
        } + listOf(
            tile(
                label = "Рециркуляция",
                icon = R.drawable.ic_quick_recirc,
                fg = if (hvacState.recirculationOn == true) palette.onbtn else palette.ink,
                bg = if (hvacState.recirculationOn == true) palette.btn else palette.card2,
                strokeColor = if (hvacState.recirculationOn == null) palette.muted else null,
            ) {
                val requested = hvacState.recirculationOn != true
                toast("Запрос: рециркуляция " + if (requested) "вкл" else "выкл")
                dispatch("climate.recirc", JsonObject().apply {
                    addProperty("value", "Рециркуляция")
                    addProperty("on", requested)
                })
                refreshHvacSoon()
            },
        )
        addGrid(airBox, cells, cols = 3)
        airStatus.text = "Текущее состояние: направление — ${hvacState.airflowLabel()}; " +
            "рециркуляция — ${HvacPanelState.onOffLabel(hvacState.recirculationOn)}"
    }

    // ── Обогрев: 4 обогревателя + 2 сиденья (одна сетка, как в JS) ──────────

    private fun buildHeat() {
        heatBox.removeAllViews()
        val cells = HEAT_ITEMS.map { (name, label, icon) ->
            val current = heaterState(name)
            val on = current == true
            val pending = name == "Лобовое стекло" && pendingWindshieldHeatRequest != null
            val stroke = when {
                pending -> PENDING
                current == null -> palette.muted
                on -> HOT
                else -> null
            }
            tile(
                label = label,
                icon = icon,
                fg = if (on) WHITE else palette.ink,
                bg = if (on) HOT else palette.card2,
                strokeColor = stroke,
            ) {
                // Не выводим подтверждённое «выкл.» из unknown: без readback просим «вкл.».
                val requested = current != true
                toast("Запрос: $name " + if (requested) "вкл" else "выкл")
                if (name == "Лобовое стекло") {
                    requestWindshieldHeat(requested)
                } else {
                    dispatch("climate.heat", JsonObject().apply {
                        addProperty("name", name)
                        addProperty("on", requested)
                    })
                }
                refreshHvacSoon()
            }
        } + SEAT_ITEMS.map { (name, label) ->
            val level = seatLevel(name)
            val bars = seatBars(level)
            val stroke = when {
                level == null -> palette.muted
                level > 0 -> HOT
                else -> null
            }
            tile(
                label = label,
                icon = R.drawable.ic_quick_seat,
                fg = palette.ink,
                bg = palette.card2,
                strokeColor = stroke,
                extra = bars,
            ) {
                val next = if (level == null) 1 else (level + 1) % 4
                toast("Запрос: $name, уровень $next")
                dispatch("climate.seat", JsonObject().apply {
                    addProperty("name", name)
                    addProperty("level", next)
                })
                refreshHvacSoon()
            }
        }
        addGrid(heatBox, cells, cols = 3)
        val windshieldStateLabel = hvacState.windshieldHeatDisplayLabel(
            pendingWindshieldHeatRequest?.requestedOn,
        )
        heatStatus.text = "Состояние HVAC: лобовое — $windshieldStateLabel; " +
            "заднее — ${HvacPanelState.onOffLabel(hvacState.rearGlassHeatOn)}; руль — " +
            "${HvacPanelState.levelLabel(hvacState.steeringWheelHeatLevel)}\n" +
            "Сиденье водителя — ${HvacPanelState.levelLabel(hvacState.driverSeatHeatLevel)}; " +
            "пассажира — ${HvacPanelState.levelLabel(hvacState.passengerSeatHeatLevel)}; " +
            "макс. обдув — ${HvacPanelState.onOffLabel(hvacState.maxDefrostOn)}"
    }

    private fun requestWindshieldHeat(requestedOn: Boolean) {
        val request = PendingWindshieldHeatRequest(
            sequence = windshieldActionSequence.incrementAndGet(),
            requestedOn = requestedOn,
            startedElapsedRealtimeMillis = SystemClock.elapsedRealtime(),
        )
        pendingWindshieldHeatTimeout?.cancel(false)
        pendingWindshieldHeatRequest = request
        buildHeat()
        logHvacEvent(
            "HVAC_WINDSHIELD_INTENT phase=queued action_seq=${request.sequence} " +
                "requested_on=${requestedOn.asToken()} confirmed_before=${hvacState.windshieldHeatOn.asToken()} " +
                "readback_reason=${safeToken(hvacState.windshieldHeatReadbackReason)} " +
                "panel_session=$panelSessionId elapsed_ms=${request.startedElapsedRealtimeMillis} result=pending",
        )
        dispatch("climate.heat", JsonObject().apply {
            addProperty("name", "Лобовое стекло")
            addProperty("on", requestedOn)
        }) { error ->
            if (error == null) {
                logHvacEvent(
                    "HVAC_WINDSHIELD_DISPATCH phase=bridge_call action_seq=${request.sequence} " +
                        "requested_on=${requestedOn.asToken()} result=bridge_callback_returned " +
                        "note=not_vhal_confirmation",
                )
            } else {
                activity.runOnUiThread {
                    if (pendingWindshieldHeatRequest?.sequence == request.sequence) {
                        clearPendingWindshieldHeatRequest()
                        if (visible) buildHeat()
                    }
                    logHvacEvent(
                        "HVAC_WINDSHIELD_ACTION_RESULT phase=dispatch action_seq=${request.sequence} " +
                            "requested_on=${requestedOn.asToken()} result=dispatch_failed " +
                            "reason=${error.javaClass.simpleName.ifEmpty { "UnknownFailure" }}",
                    )
                }
            }
        }
        pendingWindshieldHeatTimeout = runCatching {
            out.schedule(
                {
                    activity.runOnUiThread { expireWindshieldHeatRequest(request, "timeout") }
                },
                HVAC_WINDSHIELD_PENDING_TIMEOUT_MS,
                TimeUnit.MILLISECONDS,
            )
        }.getOrNull()
    }

    /** The tile/label remains readback-backed; intent is removed only on matching readback. */
    private fun resolveWindshieldPendingFromReadback(next: HvacPanelState): Boolean {
        val pending = pendingWindshieldHeatRequest ?: return false
        if (next.windshieldHeatOn != pending.requestedOn) return false
        clearPendingWindshieldHeatRequest()
        logHvacEvent(
            "HVAC_WINDSHIELD_ACTION_RESULT phase=readback action_seq=${pending.sequence} " +
                "requested_on=${pending.requestedOn.asToken()} actual_readback=${next.windshieldHeatOn.asToken()} " +
                "readback_reason=${safeToken(next.windshieldHeatReadbackReason)} " +
                "result=readback_matches_request note=readback_not_set_ack",
        )
        return true
    }

    private fun expireWindshieldHeatRequest(
        request: PendingWindshieldHeatRequest,
        reason: String,
    ) {
        if (pendingWindshieldHeatRequest?.sequence != request.sequence) return
        clearPendingWindshieldHeatRequest()
        if (visible) buildHeat()
        logHvacEvent(
            "HVAC_WINDSHIELD_ACTION_RESULT phase=terminal action_seq=${request.sequence} " +
                "requested_on=${request.requestedOn.asToken()} " +
                "latest_readback=${hvacState.windshieldHeatOn.asToken()} " +
                "readback_reason=${safeToken(hvacState.windshieldHeatReadbackReason)} " +
                "result=readback_not_confirmed reason=$reason",
        )
    }

    private fun clearPendingWindshieldHeatRequest() {
        pendingWindshieldHeatRequest = null
        pendingWindshieldHeatTimeout?.cancel(false)
        pendingWindshieldHeatTimeout = null
    }

    /** Queue file I/O off the UI thread; AppLog writes the event to main and verbose tiers. */
    private fun logHvacEvent(message: String) {
        if (out.isShutdown) return
        runCatching {
            out.execute { AppLog.iAndVerbose("QuickPanelHvac", message) }
        }.onFailure { error ->
            Log.w(TAG, "HVAC embedded-log enqueue failed reason=${error.javaClass.simpleName}")
        }
    }

    private fun Boolean?.asToken(): String = when (this) {
        true -> "on"
        false -> "off"
        null -> "unknown"
    }

    private fun safeToken(value: String?): String = value
        ?.replace(Regex("[^A-Za-z0-9_.+-]"), "_")
        ?.take(80)
        ?: "none"

    private fun airflowValue(label: String): Int? = when (label) {
        "Лицо" -> 1
        "Ноги" -> 2
        "Лицо+Ноги" -> 3
        "Стекло" -> 4
        "Ноги+Стекло" -> 6
        else -> null
    }

    private fun heaterState(name: String): Boolean? = when (name) {
        "Руль" -> hvacState.steeringWheelHeatLevel?.let { it > 0 }
        "Лобовое стекло" -> hvacState.windshieldHeatOn
        "Заднее стекло" -> hvacState.rearGlassHeatOn
        "Стекло Макс" -> hvacState.maxDefrostOn
        else -> null
    }

    private fun seatLevel(name: String): Int? = when (name) {
        "Сиденье пассажира" -> hvacState.passengerSeatHeatLevel
        else -> hvacState.driverSeatHeatLevel
    }

    /** Полоски уровня сиденья: 3 сегмента 15×4 dp; unknown визуально отделён от нуля. */
    private fun seatBars(level: Int?): View {
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        for (i in 0 until 3) {
            val seg = View(activity).apply {
                val color = when {
                    level == null -> palette.muted
                    i < level -> HOT
                    else -> palette.line
                }
                background = rounded(color, 2f)
            }
            row.addView(
                seg,
                LinearLayout.LayoutParams(dp(15f), dp(4f)).apply {
                    if (i > 0) marginStart = dp(3f)
                },
            )
        }
        return row
    }

    // ── Общие построители ────────────────────────────────────────────────────

    /**
     * Плитка иконка + подпись (как `.air`, `.heat`, `.seat` в CSS): фон скруглён,
     * иконка 26 dp, подпись 12 sp bold. [extra] — полоски уровня под подписью.
     */
    private fun tile(
        label: String,
        icon: Int,
        fg: Int,
        bg: Int,
        strokeColor: Int? = null,
        extra: View? = null,
        onTap: () -> Unit,
    ): View {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4f), dp(11f), dp(4f), dp(10f))
            background = rounded(bg, 15f, strokeColor, 2f)
            setOnClickListener { onTap() }
        }
        val iv = ImageView(activity).apply {
            setImageResource(icon)
            setColorFilter(fg, PorterDuff.Mode.SRC_IN)
        }
        box.addView(iv, LinearLayout.LayoutParams(dp(26f), dp(26f)))
        box.addView(
            text(label, 12f, fg, bold = true),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(6f) },
        )
        if (extra != null) {
            box.addView(
                extra,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(6f) },
            )
        }
        return box
    }

    /** Сетка с колонками равной ширины и зазором 8 dp, как CSS grid repeat(3, 1fr). */
    private fun addGrid(container: LinearLayout, cells: List<View>, cols: Int) {
        container.removeAllViews()
        val rows = cells.chunked(cols)
        rows.forEachIndexed { r, rowCells ->
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until cols) {
                // Пустая ячейка сохраняет ширину колонок последней неполной строки.
                val cell = rowCells.getOrNull(c) ?: View(activity)
                row.addView(
                    cell,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                        if (c > 0) marginStart = dp(8f)
                    },
                )
            }
            container.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { if (r < rows.size - 1) bottomMargin = dp(8f) },
            )
        }
    }

    private fun text(value: String, sizeSp: Float, color: Int, bold: Boolean): TextView =
        TextView(activity).apply {
            text = value
            textSize = sizeSp
            setTextColor(color)
            gravity = Gravity.CENTER
            if (bold) setTypeface(null, Typeface.BOLD)
        }

    private fun rounded(color: Int, radiusDp: Float, strokeColor: Int? = null, strokeDp: Float = 0f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * density
            setColor(color)
            if (strokeColor != null && strokeDp > 0f) setStroke(dp(strokeDp), strokeColor)
        }

    private fun dispatch(
        name: String,
        body: JsonObject,
        onDispatchResult: ((Throwable?) -> Unit)? = null,
    ) {
        val json = body.toString()
        if (onDispatchResult == null) {
            out.execute { send(name, json) }
            return
        }
        val task = Runnable {
            val failure = try {
                send(name, json)
                null
            } catch (error: Throwable) {
                error
            }
            onDispatchResult(failure)
        }
        try {
            out.execute(task)
        } catch (error: Throwable) {
            onDispatchResult(error)
        }
    }

    /** Тост как `say()` в JS: тот же текст, та же роль подтверждения действия. */
    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Float): Int = (v * density + 0.5f).toInt()

    companion object {
        const val CARD_RADIUS_DP = 22f
        private const val TAG = "QuickPanel"
        private const val HVAC_REFRESH_MS = 1_500L
        private const val HVAC_ACTION_READBACK_DELAY_MS = 450L
        private const val HVAC_WINDSHIELD_PENDING_TIMEOUT_MS = 10_000L
        private const val HVAC_DIAGNOSTIC_HEARTBEAT_MS = 30_000L

        /** Оранжевый акцент обогрева и сидений (#E86A33 в CSS). */
        val HOT: Int = 0xFFE86A33.toInt()
        private val PENDING: Int = 0xFFFFC857.toInt()
        val WHITE: Int = 0xFFFFFFFF.toInt()

        /** (--sel, --onsel) по data-th шелла; ключ — id из NavTheme. */
        val SEL_BY_THEME: Map<String, Pair<Int, Int>> = mapOf(
            "light" to Pair(0xFFFFFF.opaque(), 0x0D0D0D.opaque()),
            "dark" to Pair(0xD7E8E5.opaque(), 0x17313B.opaque()),
            "midnight" to Pair(0xE8E8E8.opaque(), 0x0A0A0A.opaque()),
            "sepia" to Pair(0xFFFFFF.opaque(), 0x231C0F.opaque()),
            "nordic" to Pair(0xD5DEEB.opaque(), 0x20242C.opaque()),
            "daylight" to Pair(0xFFFFFF.opaque(), 0x000000.opaque()),
            "tokyoNeon" to Pair(0xE9DDFF.opaque(), 0x150E24.opaque()),
            "sunsetDrive" to Pair(0xFFE0CF.opaque(), 0x2A1728.opaque()),
            "pearl" to Pair(0xFFFFFF.opaque(), 0x1A1A1A.opaque()),
        )
        val SEL_SEPIA: Pair<Int, Int> = SEL_BY_THEME.getValue("sepia")

        /** Направления обдува: (value — как в JS data-v, подпись, иконка). */
        val AIR_ITEMS: List<Triple<String, String, Int>> = listOf(
            Triple("Лицо", "Лицо", R.drawable.ic_quick_air_face),
            Triple("Ноги", "Ноги", R.drawable.ic_quick_air_legs),
            Triple("Лицо+Ноги", "Лицо+Ноги", R.drawable.ic_quick_air_face_legs),
            Triple("Стекло", "Стекло", R.drawable.ic_quick_air_glass),
            Triple("Ноги+Стекло", "Ноги+Стекло", R.drawable.ic_quick_air_legs_glass),
        )

        /** Обогреватели: (name — как в JS data-v, подпись, иконка). */
        val HEAT_ITEMS: List<Triple<String, String, Int>> = listOf(
            Triple("Руль", "Руль", R.drawable.ic_quick_heat_wheel),
            Triple("Лобовое стекло", "Лобовое", R.drawable.ic_quick_heat_windshield),
            Triple("Заднее стекло", "Заднее", R.drawable.ic_quick_heat_rear),
            Triple("Стекло Макс", "Стекло Макс", R.drawable.ic_quick_heat_glass_max),
        )

        /** Сиденья: (name — как в JS data-v, подпись). */
        val SEAT_ITEMS: List<Pair<String, String>> = listOf(
            Pair("Сиденье водителя", "Сиденье Вод."),
            Pair("Сиденье пассажира", "Сиденье Пасс."),
        )

        private fun Int.opaque(): Int = this or -0x1000000
    }
}
