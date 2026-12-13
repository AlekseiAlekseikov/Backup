package com.example.voiceapp3.ui

import android.app.Activity
import com.example.voiceapp3.tools.AppLog
import com.example.voiceapp3.tools.Prefs2
import android.app.AlertDialog
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.CheckBox
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.example.voiceapp3.R
import com.example.voiceapp3.nav.NavTheme
import com.example.voiceapp3.tools.AppPerformance
import com.example.voiceapp3.tools.BgWorker
import com.example.voiceapp3.tools.JitRef
import com.example.voiceapp3.tools.Toggles45
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlin.math.roundToInt

/**
 * Нативная вкладка «Инструменты» — этап 5a (замена HTML-панели tools в index.html).
 *
 * Что перенесено в 5a: дерево настроек (видимые узлы как в JS), страницы
 * «Экран», «Панель уведомлений», «Строка состояния», «Окна и двери»,
 * «Сеть и TTL», справки (кнопка «?») и примечания результата под контролами.
 *
 * Запись — тот же канал `settings.change` → ToolsBackend, что и в JS. Значения
 * берутся из снимка `tools.state` (приходит из UiBridge.pushToolsState), а при
 * его отсутствии — из значения по умолчанию, как в cxToggleRow/cxSegRow.
 *
 * Страницы «Звук блокировки», «CarPlay / Android Auto», «Быстродействие» и
 * «Для разработчика» — этапы 5b/5c. До них вкладка в index.html остаётся
 * HTML-панелью (NATIVE_TABS без `tools`), поэтому эта панель не показывается.
 */
class ToolsPanel(
    private val activity: Activity,
    /** Отправка события в JS-мост, как у остальных нативных вкладок. */
    private val send: (name: String, json: String) -> Unit,
    /**
     * §4 iter45: запросить у backend свежий снимок состояния.
     *
     * Раньше снимок приходил ТОЛЬКО после клика: холодное открытие вкладки рисовало
     * значения по умолчанию (`def`), т.е. почти все тумблеры выглядели выключенными,
     * хотя функции работали; первый же клик привозил настоящий снимок, и «внезапно»
     * загорались соседние тумблеры. Теперь панель просит снимок при показе и не
     * выдаёт «ещё не прочитано» за «выключено».
     */
    private val onNeedState: (String) -> Unit = {},
) {
    private val view: FrameLayout = activity.findViewById(R.id.toolsPanel)
    private val nav: LinearLayout = activity.findViewById(R.id.toolsNav)
    private val page: LinearLayout = activity.findViewById(R.id.toolsPage)
    private val density = activity.resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())

    private var palette: NavTheme = NavTheme.byId(null)
    private var selBg: Int = QuickPanel.SEL_SEPIA.first
    private var selFg: Int = QuickPanel.SEL_SEPIA.second
    private var visible = false

    /** Выбранный узел дерева (как TOOLS.sel). */
    private var sel = "screen"
    /** Раскрытые группы (как TOOLS.open). */
    private val open = HashMap<String, Boolean>().apply { put("interface", true) }
    /** Снимок настроек (как TOOLS.state), без служебного поля `last`. */
    private val state = JsonObject()
    /** §4 iter45: пришёл ли ХОТЬ ОДИН снимок (для подписи о частичном снимке). */
    private var stateLoaded = false
    /**
     * §6.2 iter47: ключи, реально пришедшие в ПОСЛЕДНЕМ принятом снимке.
     *
     * `state` по-прежнему сливается (нужно для `last` и для неизменившихся полей), но значение
     * из старого снимка больше не выдаётся за текущее: если ключа в последнем снимке нет, для UI
     * это «не прочитано», а не «старое значение» и не `def`.
     */
    private val snapshotKeys = HashSet<String>()

    /** §4.1 iter46: сколько ключей реально пришло в последнем снимке / сколько ожидаем. */
    private var stateRenderedKeys = 0
    private var stateExpectedKeys = 0
    /** §4 iter45: номер снимка — старый ответ не должен перетирать новый. */
    private var stateSeq: Long = -1
    /** Результат последнего действия (как TOOLS.last). */
    private var last: JsonObject? = null
    private val sliderPending = HashMap<String, Runnable>()

    /**
     * Тумблер JIT и его обработчик клика.
     *
     * Нужен, чтобы после фонового чтения `getprop` (как `toggle.setActive(getprop)` в `w0/r7`)
     * программно переставить положение тумблера, НЕ запуская обработчик пользовательского клика:
     * на время установки слушатель снимается, затем возвращается.
     */
    private var jitRuntimeView: TextView? = null
    /** Строка «Цифровая наружная температура» — пересчитывается при клике по «Проценту заряда». */
    private var battDependentRow: android.view.View? = null

    init {
        view.visibility = View.GONE
        applyPalette()
    }

    /** Тема шелла (ui.theme): палитра и перерисовка видимой панели. */
    fun setTheme(id: String?) {
        palette = NavTheme.byId(id)
        val pair = QuickPanel.SEL_BY_THEME[palette.id] ?: QuickPanel.SEL_SEPIA
        selBg = pair.first
        selFg = pair.second
        applyPalette()
        if (visible) rebuild()
    }

    /** Геометрия из JS (`content.frame`), как у остальных нативных вкладок. */
    fun onFrame(active: Boolean, x: Float, y: Float, w: Float, h: Float, fresh: Boolean) {
        if (!active) {
            hide()
            return
        }
        if (!visible) show()
        else if (fresh) rebuild()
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

    /**
     * Снимок `tools.state` из UiBridge (JSON-объект, опционально с полем `last`).
     * Слияние — как Object.assign в toolsApplyState.
     */
    fun onToolsState(json: String) {
        val d = runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull() ?: return
        // §4 iter45: снимки нумеруются на стороне backend. Поздний ответ, посчитанный РАНЬШЕ
        // уже применённого, не должен откатывать тумблеры назад (гонка async-ответов).
        // iter53 §9.1: причинность разбирается production-функцией (та же, что в тестах).
        val meta = com.example.voiceapp3.tools.ToolsSnapshotFold.read(d)
        snapshotRev = meta.rev
        // iter63 §P0-2: подтверждения из снимка восстанавливаются в память UI ДО любых решений.
        // Раньше они жили только в процессе backend, поэтому после пересоздания панели решение
        // по клику уходило в «не подтверждено», и экран перерисовывался по устаревшим признакам.
        if (meta.acks.isNotEmpty()) com.example.voiceapp3.tools.ToolsStateCausality.applyAcks(meta.acks)
        val acks = meta.acks
        val nowMs = android.os.SystemClock.uptimeMillis()
        // Решения по КАЖДОМУ ключу отдельно — той же функцией, что проверяют тесты.
        val decisions = com.example.voiceapp3.tools.ToolsSnapshotFold.decideAll(d, pendingClicks, nowMs)
        val seq = d.get("seq")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asLong }.getOrNull()
        }
        if (!com.example.voiceapp3.tools.Toggles45.acceptsSeq(seq, stateSeq)) return
        if (seq != null) stateSeq = seq
        stateLoaded = true
        // §4.1 iter46: честная граница частичного снимка — считаем, сколько ключей тумблеров
        // реально пришло; отсутствующие остаются «не прочитано» (см. addToggle), а не OFF.
        stateRenderedKeys = d.entrySet().count {
            !it.key.startsWith("$") && it.key != "last" && it.key != "seq"
        }
        // §4.1 iter46: ожидаемое число ключей сообщает сам снимок (`$keys`). Зашитая константа
        // (19) расходилась с составом `ToolsBackend.state()` и давала ложное «снимок неполный».
        snapshotKeys.clear()
        d.entrySet().forEach { e -> if (!e.key.startsWith("\$") && e.key != "last") snapshotKeys.add(e.key) }
        val declared = d.get("\$keys")?.takeIf { it.isJsonPrimitive }
            ?.let { runCatching { it.asInt }.getOrNull() }
        stateExpectedKeys = when {
            declared != null && declared > 0 -> declared
            stateRenderedKeys > 0 -> stateRenderedKeys
            else -> 0
        }
        for ((k, v) in d.entrySet()) {
            // iter52 §8.2: снимок, пришедший после клика, не перетирает выбор владельца.
            val pend = pendingClicks[k]
            if (pend != null && !k.startsWith("\$") && v.isJsonPrimitive) {
                val snapVal = runCatching { v.asBoolean }.getOrNull()
                val decision = decisions[k]
                    ?: com.example.voiceapp3.tools.ToolsStateCausality.decide(
                        pending = pend,
                        ack = acks[k],
                        snapshotValue = snapVal,
                        snapshotRev = snapshotRev,
                        ageMs = nowMs - pend.requestedAtMs
                    )
                when (decision) {
                    com.example.voiceapp3.tools.ToolsStateCausality.Decision.KEEP_CLICK -> {
                        AppLog.i("ToolsPanel", "TOGGLE_HOLD key=$k click=${pend.value} click_id=${pend.clickId} " +
                            "snapshot=$snapVal snapshot_rev=${snapshotRev ?: "none"} ack_rev=${acks[k]?.rev ?: "none"} " +
                            "action=keep_click (снимок не доказал, что видел нашу запись)")
                        continue
                    }
                    com.example.voiceapp3.tools.ToolsStateCausality.Decision.UNCONFIRMED -> {
                        unconfirmedKeys[k] = "unconfirmed"
                        AppLog.w("ToolsPanel", "TOGGLE_UNCONFIRMED key=$k click_id=${pend.clickId} " +
                            "age_ms=${nowMs - pend.requestedAtMs} action=keep_click " +
                            "(подтверждения записи нет: выбор показывается как НЕ подтверждённый)")
                        continue
                    }
                    com.example.voiceapp3.tools.ToolsStateCausality.Decision.WRITE_FAILED -> {
                        pendingClicks.remove(k)
                        unconfirmedKeys[k] = "write_failed"
                        AppLog.w("ToolsPanel", "TOGGLE_WRITE_FAILED key=$k click=${pend.value} " +
                            "click_id=${pend.clickId} action=apply_snapshot " +
                            "(запись вернула ошибку: успех не изображается)")
                    }
                    com.example.voiceapp3.tools.ToolsStateCausality.Decision.SNAPSHOT_CONTRADICTS_WRITE -> {
                        pendingClicks.remove(k)
                        unconfirmedKeys[k] = "conflict"
                        AppLog.w("ToolsPanel", "TOGGLE_CONFLICT key=$k click=${pend.value} snapshot=$snapVal " +
                            "click_id=${pend.clickId} ack_rev=${acks[k]?.rev} snapshot_rev=${snapshotRev ?: "none"} " +
                            "action=apply_snapshot (снимок прочитан ПОСЛЕ записи и показывает другое значение: " +
                            "это факт, а не гонка)")
                    }
                    com.example.voiceapp3.tools.ToolsStateCausality.Decision.CLEAR_CONFIRMED -> {
                        pendingClicks.remove(k)
                        unconfirmedKeys.remove(k)
                        AppLog.i("ToolsPanel", "TOGGLE_CONFIRMED key=$k click=${pend.value} " +
                            "click_id=${pend.clickId} ack_rev=${acks[k]?.rev} snapshot_rev=${snapshotRev ?: "none"}")
                    }
                    com.example.voiceapp3.tools.ToolsStateCausality.Decision.APPLY_SNAPSHOT ->
                        pendingClicks.remove(k)
                }
            }
            if (k == "last") {
                last = if (v.isJsonObject) v.asJsonObject else last
            } else if (!k.startsWith("\$")) {
                state.add(k, v)
            }
        }
        // iter54 §10: применение показывается отдельной нейтральной подписью и НЕ отменяет
        // выбор владельца. Отсутствие доказательств применения — не «выключено».
        for ((k, ack) in acks) {
            if (k.startsWith("\$")) continue
            applyNotes[k] = when {
                ack.intent != com.example.voiceapp3.tools.ToggleIntent.Intent.WRITTEN -> ""
                ack.applied == com.example.voiceapp3.tools.ToggleIntent.Applied.PENDING -> "pending"
                ack.applied == com.example.voiceapp3.tools.ToggleIntent.Applied.FAILED -> "apply_failed"
                else -> ""
            }
        }
        if (soundBusy) finishSoundIfDone()
        if (visible) rebuild()
    }

    private fun show() {
        visible = true
        // §4 iter45: холодное открытие обязано показать СОХРАНЁННОЕ намерение до любого клика.
        if (!stateLoaded) onNeedState("panel_open")
        else onNeedState("panel_open_refresh")
        ensureOpen(sel)
        rebuild()
        view.visibility = View.VISIBLE
        view.bringToFront()
    }

    private fun hide() {
        if (!visible) return
        visible = false
        view.visibility = View.GONE
    }

    private fun applyPalette() {
        view.setBackgroundColor(palette.page1)
        activity.findViewById<TextView>(R.id.toolsTitle).setTextColor(palette.ink)
        activity.findViewById<TextView>(R.id.toolsSubtitle).setTextColor(palette.muted)
        if (visible) rebuild()
    }

    private fun rebuild() {
        if (!isVisibleNode(findNode(sel))) {
            sel = firstVisiblePage()?.id ?: sel
        }
        ensureOpen(sel)
        buildNav()
        buildPage()
    }

    // ── Дерево настроек ───────────────────────────────────────────────────

    private fun buildNav() {
        nav.removeAllViews()
        ToolsCatalog.TREE.filter { isVisibleNode(it) }.forEachIndexed { i, cat ->
            if (i > 0) nav.addView(divider(), matchWrap(dp(1f)))
            addNavNode(cat, depth = 0)
        }
    }

    private fun addNavNode(node: ToolsCatalog.Node, depth: Int) {
        if (node.children.isNotEmpty()) {
            val isOpen = open[node.id] == true
            nav.addView(navButton(node.label, bold = depth == 0, indent = depth, selected = false) {
                open[node.id] = !isOpen
                buildNav()
            }, matchWrap())
            if (isOpen) {
                node.children.filter { isVisibleNode(it) }.forEach { addNavNode(it, depth + 1) }
            }
        } else {
            nav.addView(navButton(node.label, bold = depth == 0, indent = depth, selected = sel == node.id) {
                select(node.id)
            }, matchWrap())
        }
    }

    private fun navButton(label: String, bold: Boolean, indent: Int, selected: Boolean, onClick: () -> Unit): TextView =
        text(label, 14f, if (selected) selFg else palette.ink, bold).apply {
            setPadding(dp(12f) + dp(14f) * indent, dp(10f), dp(8f), dp(10f))
            background = if (selected) rounded(selBg, 10f) else null
            setOnClickListener { onClick() }
        }

    private fun select(id: String) {
        val node = findNode(id) ?: return
        if (!hasPage(node)) return
        sel = id
        ensureOpen(id)
        buildNav()
        buildPage()
        page.parent?.let { (it as? android.widget.ScrollView)?.scrollTo(0, 0) }
    }

    // ── Страница ──────────────────────────────────────────────────────────

    private fun buildPage() {
        page.removeAllViews()
        // §4.1 iter46: частичный снимок честно называется частичным (нейтральным текстом,
        // без красного и без новых кнопок). Отсутствующие ключи не выдаются за выключенные.
        if (stateLoaded && stateExpectedKeys > 0 && stateRenderedKeys in 1 until stateExpectedKeys) {
            page.addView(text(
                "Снимок состояния неполный: получено $stateRenderedKeys из $stateExpectedKeys ключей. " +
                    "Отсутствующие показаны как «состояние ещё не прочитано».",
                11.5f, palette.muted, bold = false
            ), matchWrap())
        }
        val node = findNode(sel)
        val key = node?.page
        when {
            node == null || key == null -> Unit
            key == "screen" -> pageScreen()
            key == "notifications" -> pageNotifications()
            key == "status" -> pageStatus()
            key == "windows" -> pageWindows()
            key == "networkTtl" -> pageNetworkTtl()
            key == "lockSound" -> pageLockSound()
            key == "performance" -> pagePerformance()
            key == "projection" -> pageProjection()
            key == "devDiagnostics" -> pageDevDiagnostics()
            else -> addText("Раздел переносится", "Эта страница переносится в этапах 5b/5c.")
        }
    }

    /**
     * §4.1 iter46: ключи тумблеров, которые backend обязан отдавать в каждом снимке
     * (`ToolsBackend.state()`). Если чего-то нет — снимок частичный, и такие тумблеры
     * показываются «состояние ещё не прочитано», а не выключенными.
     */
    // Ожидаемое число ключей больше не константа: его сообщает сам снимок (`$keys`).

    private fun pageScreen() {
        addHead("page.screen", "screen")
        addSect("page.sectionScreen")
        addToggle("imm", "Полный экран", "desc.imm", def = true)
        addDiv()
        addToggle("wake", "Запуск при пробуждении", "desc.wake", def = false)
        addDiv()
        addToggle("cb", "Полоса климата", "desc.cb", def = false)
        addDiv()
        addSlider("bright", "Яркость", min = 5, max = 100, unit = "%", def = 50)
        addDiv()
        addToggle("remember", "Запоминать яркость по фарам", "desc.remember", def = false)
        addDiv()
        addSeg(
            "rest", "Время заставки", def = "0", width = 420,
            opts = listOf("0" to "Выкл", "10" to "10 с", "30" to "30 с", "60" to "1 мин", "120" to "2 мин"),
        )
        addDiv()
        // iter16: тогл «Не гасить экран» убран по требованию владельца.
        // iter22 §3: вместо тумблера — ОДНОРАЗОВАЯ кнопка (settings put, без pref,
        // не переживает перезагрузку; РЕФЕРЕНС: экран не гасится до reboot).
        addOneShot("keepawake_btn", "Не гасить ГУ (до перезагрузки)",
            "Одноразово выставит screen_off_timeout=2147483647 и stay_on=7. После перезагрузки ГУ настройка сбросится — нажмите снова.",
            "settings.keepawake_btn")
        addDiv()
        addSect("page.sectionTheme")
        addSeg("gu", ToolsCatalog.TEXT["page.themeHu"].orEmpty(), def = "light", width = 260,
            opts = listOf("light" to "Светлая", "dark" to "Тёмная"))
        addDiv()
        addToggle("follow", "Следовать теме ГУ", "desc.follow", def = true)
        addDiv()
        addText(ToolsCatalog.TEXT["page.themeApp"].orEmpty(), ToolsCatalog.TEXT["page.themeAppHint"].orEmpty())
        addThemes()
    }

    private fun pageNotifications() {
        addHead("page.notifications", "notifications")
        addSect("page.sectionNotifications")
        addToggle("notifBatt", "Батарея автомобиля", "desc.notifBatt", def = false)
        addDiv()
        addToggle("notifTemp", "Наружная температура", "desc.notifTemp", def = false)
        addDiv()
        addToggle("notifWifi", "Wi‑Fi", "desc.notifWifi", def = false)
        addDiv()
        addText(ToolsCatalog.TEXT["page.notifHelpTitle"].orEmpty(), ToolsCatalog.TEXT["page.notifHelpText"].orEmpty())
    }

    private fun pageStatus() {
        addHead("page.status", "status")
        addSect("page.sectionStatus")
        addToggle("hvacBatt", "Процент заряда", "desc.hvacBatt", def = false)
        addDiv()
        addToggle("hvacTemp", "Цифровой климат-контроль", "desc.hvacTemp", def = false)
        addDiv()
        val extRow = addToggle("hvacExtTemp", "Цифровая наружная температура", "desc.hvacExtTemp", def = false)
        // iter62 §B1: ссылка на строку нужна, чтобы клик по «Проценту заряда» СРАЗУ менял её
        // видимость (раньше — только после следующего снимка, то есть с задержкой и не всегда).
        battDependentRow = extRow
        // iter55 §9: наружная температура показывается только при включённом проценте заряда;
        // её сохранённый выбор при этом сохраняется (см. [applyBattDependency]).
        applyBattDependency("hvacBatt", extRow)
        addDiv()
        addText(ToolsCatalog.TEXT["page.statusHelpTitle"].orEmpty(), ToolsCatalog.TEXT["page.statusHelpText"].orEmpty())
    }

    private fun pageWindows() {
        addHead("page.windows", "windows")
        addSect("page.sectionWindowsVent")
        addToggle("windowDriverOnDoor", "Стекло водителя при открытии двери", "desc.windowDriverOnDoor", def = false)
        addDiv()
        addToggle("windowOppositeOnDoor", "Противоположное стекло", "desc.windowOppositeOnDoor", def = false)
        addDiv()
        addText(ToolsCatalog.TEXT["page.windowsHelpTitle"].orEmpty(), ToolsCatalog.TEXT["page.windowsHelpText"].orEmpty())
    }

    private fun pageNetworkTtl() {
        addHead("page.networkTtl", "networkTtl")
        addSect("page.sectionTtl")
        addToggle("ttl65", "Фиксация TTL 65 (обход раздачи)", "desc.ttl65", def = false)
        addAppliedNote("ttl65Applied", "ttl65PendingReason", "Правила TTL")
        addDiv()
        addText(ToolsCatalog.TEXT["page.ttlHelpTitle"].orEmpty(), ToolsCatalog.TEXT["page.ttlHelpText"].orEmpty())
    }

    // ── Звук блокировки замка (5b, как cxPageLockSound / cxSoundAction) ──

    /** Состояние операции: __soundOpBusy / __soundOpMsg / __soundOpSuccess в JS. */
    private var soundBusy = false
    private var soundMsg = ""
    private var soundOk: Boolean? = null
    /** Значение `last` на момент запуска: результат ждём только новый. */
    private var lastAtStart: String? = null

    private fun startSound(event: String, json: String, msg: String) {
        if (soundBusy) return
        soundBusy = true
        soundMsg = msg
        soundOk = null
        lastAtStart = last?.toString()
        if (visible) rebuild()
        send(event, json)
    }

    /** Системный пикер закрыт без выбора: снимаем busy, иначе кнопки останутся заблокированы. */
    fun onSoundPickCancelled() {
        if (!soundBusy) return
        soundBusy = false
        soundMsg = ""
        soundOk = null
        if (visible) rebuild()
    }

    private fun isSoundAction(action: String) = action.startsWith("audio.")

    /** Итог операции из tools.state.last — тексты как в toolsApplyResult (JS). */
    private fun finishSoundIfDone() {
        val r = last ?: return
        if (r.toString() == lastAtStart) return
        val action = r.get("action")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        if (!isSoundAction(action)) return
        val ok = r.get("ok")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: true
        val err = (r.get("error")?.takeIf { it.isJsonPrimitive }?.asString
            ?: r.get("summary")?.takeIf { it.isJsonPrimitive }?.asString).orEmpty()
        soundBusy = false
        soundOk = ok
        soundMsg = when (action) {
            "audio.copyFromUsb" ->
                if (ok) "Копирование завершено! Звуки добавлены в список."
                else "Ошибка копирования: " + err.ifEmpty { "файлы не найдены" }
            "audio.restaurarSomTravaPersistente", "audio.restoreFactoryUnlock" ->
                if (ok) "Заводской звук успешно восстановлен!"
                else "Ошибка сброса звука: " + err.ifEmpty { "сбой операции" }
            "audio.selectFile", "audio.selectUnlockFile", "audio.selectSoundName" ->
                if (ok) "Звуковой файл успешно выбран и применен!"
                else "Ошибка выбора файла: " + err.ifEmpty { "файл не скопирован" }
            "audio.preview", "audio.previewUnlock" ->
                if (ok) "Звук воспроизведен в салоне"
                else "Ошибка воспроизведения: " + err.ifEmpty { "проверьте файл" }
            else ->
                if (ok) "Настройки успешно применены!"
                else "Ошибка применения: " + err.ifEmpty { "сбой" }
        }
    }

    private fun soundBanner() {
        val bg = when {
            soundBusy -> "#2c5282"
            soundOk == true -> "#22543d"
            else -> "#742a2a"
        }
        val icon = when {
            soundBusy -> "⏳ "
            soundOk == true -> "✓ "
            else -> "⚠️ "
        }
        page.addView(text(icon + soundMsg, 14f, Color.WHITE, bold = true).apply {
            background = rounded(Color.parseColor(bg), 8f)
            setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
        }, matchWrap().apply { setMargins(0, dp(8f), 0, dp(8f)) })
    }

    private fun soundButton(label: String, kind: Int, onClick: () -> Unit): TextView {
        val (bg, fg) = when (kind) {
            0 -> palette.btn to palette.onbtn
            2 -> Color.parseColor("#E5484D") to Color.WHITE
            else -> palette.card2 to palette.ink
        }
        return text(label, 12.5f, fg, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
            background = rounded(bg, 10f)
            setOnClickListener { onClick() }
        }
    }

    private fun soundButtons(vararg buttons: TextView) {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6f), 0, dp(10f))
        }
        buttons.forEachIndexed { i, b ->
            row.addView(b, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { if (i > 0) leftMargin = dp(8f) })
        }
        page.addView(HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }, matchWrap())
    }

    private fun soundInfoRow(title: String, sub: String, control: View? = null) {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10f), 0, dp(10f))
        }
        val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text(title, 14.5f, palette.ink, bold = true))
        if (sub.isNotEmpty()) col.addView(text(sub, 12f, palette.muted, bold = false))
        row.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (control != null) {
            row.addView(control, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = dp(12f) })
        }
        page.addView(row, matchWrap())
    }

    /** Список скопированных звуков; выбор шлёт audio.selectSoundName (как cxSelectSoundItem). */
    private fun soundSpinner(isLock: Boolean, avail: List<String>, cur: String): Spinner {
        val items = listOf("-- Выберите звук из скопированных с USB --") + avail
        val sp = Spinner(activity)
        sp.adapter = object : ArrayAdapter<String>(activity, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply {
                    setTextColor(palette.ink)
                    textSize = 14f
                }
            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getDropDownView(position, convertView, parent) as TextView).apply {
                    setTextColor(palette.ink)
                    setBackgroundColor(palette.card)
                    textSize = 14f
                    setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
                }
        }
        val idx = items.indexOf(cur)
        if (idx > 0) sp.setSelection(idx, false)
        sp.background = rounded(palette.card2, 10f, palette.line, 1f)
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                // Программная установка выбранного пункта и плейсхолдер не отправляются.
                if (pos <= 0 || items[pos] == cur || soundBusy) return
                val json = JsonObject().apply {
                    addProperty("name", items[pos])
                    addProperty("isLock", isLock)
                }.toString()
                startSound("audio.selectSoundName", json, "Применение звука...")
            }
            override fun onNothingSelected(p: AdapterView<*>?) = Unit
        }
        return sp
    }

    private fun soundName(key: String, fallback: String): String =
        strState("${key}Name")?.takeIf { it.isNotEmpty() }
            ?: strState("${key}Path")?.substringAfterLast('/')?.takeIf { it.isNotEmpty() }
            ?: fallback

    private fun pageLockSound() {
        addHead("page.lockSound", "lockSound")
        if (soundMsg.isNotEmpty()) soundBanner()
        val exempt = page.childCount
        val avail = state.get("availableSounds")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { e -> e.takeIf { it.isJsonPrimitive }?.asString } ?: emptyList()

        // Блок 0: USB
        addSect("page.sectionUsb")
        soundInfoRow(
            "USB-накопитель",
            "Вставьте флешку с файлами .wav, .mp3 или .ogg и нажмите «Копировать»",
            soundButton("КОПИРОВАТЬ", 0) { startSound("audio.copyFromUsb", "{}", "Копирование звуков с USB-накопителя...") },
        )
        addDiv()

        // Блок 1: открытие дверей
        addSect("page.sectionUnlockSound")
        addToggle("unlockSound", "Звук открытия / разблокировки", "desc.unlockSound", def = false)
        addDiv()
        val unlockName = soundName("unlockSound", "По умолчанию (заводской)")
        soundInfoRow("Звук открытия", unlockName)
        addDiv()
        soundInfoRow("Список скопированных звуков", "Доступно: ${avail.size} файлов")
        page.addView(soundSpinner(false, avail, unlockName), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(8f) })
        addDiv()
        soundButtons(
            soundButton("ВЫБРАТЬ ИЗ ФАЙЛОВ", 0) { startSound("audio.selectUnlockFile", "{}", "Выбор и сохранение звука открытия...") },
            soundButton("ПРОСЛУШАТЬ", 1) { startSound("audio.previewUnlock", "{}", "Воспроизведение звука открытия в салоне...") },
            soundButton("СБРОС К ЗАВОДСКОМУ", 2) { startSound("audio.restoreFactoryUnlock", "{}", "Сброс звука открытия к заводскому...") },
        )
        addDiv()

        // Блок 2: закрытие замка
        addSect("page.sectionLockSoundClose")
        addToggle("lockSound", "Кастомный звук замка", "desc.lockSound", def = false)
        addAppliedNote("lockSoundApplied", "lockSoundPendingReason", "Кастомный звук")
        addDiv()
        val lockName = soundName("lockSound", "Заводской (Geely OEM)")
        soundInfoRow("Выбранный звук", lockName)
        addDiv()
        soundInfoRow("Список скопированных звуков", "Доступно: ${avail.size} файлов")
        page.addView(soundSpinner(true, avail, lockName), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(8f) })
        addDiv()
        soundButtons(
            soundButton("ВЫБРАТЬ ИЗ ФАЙЛОВ", 0) { startSound("audio.selectFile", "{}", "Выбор и сохранение звука закрытия...") },
            soundButton("ПРОСЛУШАТЬ", 1) { startSound("audio.preview", "{}", "Воспроизведение звука закрытия в салоне...") },
            soundButton("СБРОС К ЗАВОДСКОМУ", 2) { startSound("audio.restaurarSomTravaPersistente", "{}", "Восстановление заводского звука Geely OEM...") },
        )
        addDiv()

        // Блок 3: громкость и задержка
        addSect("page.sectionVolDelay")
        addSlider("lockSoundVol", "Громкость", min = 5, max = 100, unit = "%", def = 80)
        addDiv()
        addSeg(
            "lockSoundDelay", "Задержка звука", def = "0", width = 360,
            opts = listOf("0" to "0 мс", "150" to "150 мс", "300" to "300 мс"),
        )
        addDiv()
        addText(ToolsCatalog.TEXT["page.lockSoundHelpTitle"].orEmpty(), ToolsCatalog.TEXT["page.lockSoundHelpText"].orEmpty())

        // Во время операции контролы выключены (как disAttr в JS); заголовок и банер — нет.
        if (soundBusy) {
            for (i in exempt until page.childCount) {
                val c = page.getChildAt(i)
                c.alpha = 0.4f
                setSubtreeEnabled(c, false)
            }
        }
    }

    private fun setSubtreeEnabled(v: View, enabled: Boolean) {
        v.isEnabled = enabled
        (v as? ViewGroup)?.let { g -> for (i in 0 until g.childCount) setSubtreeEnabled(g.getChildAt(i), enabled) }
    }

    // ── Общие элементы 5c ─────────────────────────────────────────────────

    private fun okButton(label: String, onClick: () -> Unit): TextView =
        text(label, 13f, Color.parseColor("#18963E"), bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16f), dp(8f), dp(16f), dp(8f))
            background = rounded(Color.parseColor("#EBF7EE"), 12f)
            setOnClickListener { onClick() }
        }

    private fun statePill(label: String, ok: Boolean): TextView =
        text(label, 12f, if (ok) Color.parseColor("#18963E") else palette.muted, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            background = rounded(if (ok) Color.parseColor("#EBF7EE") else palette.card2, 100f)
        }

    /** Текстовый блок моноширинным шрифтом в прокручиваемой рамке (как <pre> в JS). */
    private fun monoBox(initial: String, color: String, heightDp: Float): TextView {
        val tv = TextView(activity).apply {
            setText(initial)
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextColor(Color.parseColor(color))
            setTextIsSelectable(true)
            setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
            background = rounded(Color.parseColor("#1E1E1E"), 10f)
        }
        page.addView(ScrollView(activity).apply { addView(tv) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(heightDp)).apply {
                topMargin = dp(10f)
                bottomMargin = dp(10f)
            })
        return tv
    }

    // ── Быстродействие (5c, как cxPagePerformance) ────────────────────────

    /** Ожидаем список приложений для диалога Keep-Alive (perf.getKeepAliveList). */
    private var keepAliveWaiting = false

    private fun pagePerformance() {
        addHead("page.performance", "performance")
        addToggle("perfVideo", "Оптимизация видео (1080p 60fps)", "desc.perfVideo", def = false)
        addVideoRuntimeLine()
        addDiv()
        addToggle("perfJit", "Учиться и оптимизировать самостоятельно (JIT)", "desc.perfJit", def = false)
        // Saved intent stays on the switch; this read-only line reports the property fact and
        // process-local maps activity separately (a missing executable map is not global OFF).
        addJitRuntimeLine()
        if (strState("perfJitPreferenceState") == "on") {
            soundButtons(soundButton("Повторно применить JIT ON…", 1) { confirmJitApplyOn() })
        }
        addDiv()
        // Как в JS: длина списка либо 4 (если список пуст)
        val keepCount = state.get("keepAliveApps")?.takeIf { it.isJsonArray }?.asJsonArray?.size()
            ?.takeIf { it > 0 } ?: 4
        soundInfoRow(
            "Всегда активные приложения (Keep-Alive)",
            "Не даёт системе закрывать отмеченные приложения в фоне при потере фокуса (например, Spotify во время воспроизведения музыки).",
            okButton("Управление списком ($keepCount) ›") {
                keepAliveWaiting = true
                send("perf.getKeepAliveList", "{}")
            },
        )
        addKeepAliveRuntimeLine()
    }

    private fun confirmJitApplyOn() {
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        body.addView(text(
            "Сохранённое намерение JIT остаётся включённым. Это отдельное явное повторное применение ON; " +
                "оно не переключает состояние на OFF.",
            13f, palette.muted, bold = false,
        ), matchWrap())
        body.addView(text(
            "Команда временно отключит Wi‑Fi, применит runtime usejit/usejitprofiles и перезапустит zygote. " +
                "Экран может погаснуть на 10–20 секунд, открытые приложения закроются; Wi‑Fi восстановится после запуска службы.",
            13f, palette.muted, bold = false,
        ).apply { setPadding(0, dp(10f), 0, 0) }, matchWrap())
        themedDialog(
            "Повторно применить JIT ON?",
            body,
            bodyHeightDp = null,
            buttons = listOf(
                "ОТМЕНА" to {},
                "ПРИМЕНИТЬ JIT ON" to {
                    AppPerformance.markJitClick()
                    val generation = AppPerformance.jitGeneration()
                    val clickId = com.example.voiceapp3.tools.ToolsStateCausality.nextClickId()
                    send("perf.jitApplyOn", JsonObject().apply {
                        addProperty("confirmed", true)
                        addProperty("generation", generation)
                        addProperty("clickId", clickId)
                    }.toString())
                },
            ),
        )
    }

    private fun confirmJitProfileSweep() {
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        body.addView(text(
            "Это отдельный ручной sweep speed-profile по выбранному Keep-Alive allowlist; максимум два пакета за проход. " +
                "Перед каждым пакетом приложение повторно проверит сохранённый opt-in, runtime JIT/profile saver, " +
                "оба dexopt mode, профиль, установленность, отсутствие процесса и ресурсы.",
            13f, palette.muted, bold = false,
        ), matchWrap())
        body.addView(text(
            "Нужно не менее 819 200 kB MemAvailable и 1 000 000 000 байт свободного места на /data. " +
                "При неизвестности/конфликте работа откладывается. Sweep не использует -f, force-stop, " +
                "полную speed-компиляцию или reboot; между двумя пакетами возможна пауза около 90 секунд.",
            13f, palette.muted, bold = false,
        ).apply { setPadding(0, dp(10f), 0, 0) }, matchWrap())
        themedDialog(
            "Подтвердить ручной sweep?",
            body,
            bodyHeightDp = 320f,
            buttons = listOf(
                "ОТМЕНА" to {},
                "ПОДТВЕРЖДАЮ" to {
                    send("perf.jitRound", JsonObject().apply { addProperty("confirmed", true) }.toString())
                },
            ),
        )
    }

    /** Список от UiBridge: [{label, packageName, enabled}]. Диалог с чекбоксами, как в cxOpenKeepAliveModal. */
    fun onKeepAliveApps(json: String) {
        if (!keepAliveWaiting) return
        keepAliveWaiting = false
        val items = runCatching { JsonParser.parseString(json).asJsonArray }.getOrNull()
            ?.mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject } ?: emptyList()
        if (items.isEmpty()) {
            themedDialog(
                "Всегда активные приложения",
                text("Нет доступных приложений", 13f, palette.muted, bold = false),
                bodyHeightDp = null,
                buttons = listOf("ЗАКРЫТЬ" to {}),
            )
            return
        }
        val checked = BooleanArray(items.size) {
            items[it].get("enabled")?.takeIf { v -> v.isJsonPrimitive }?.asBoolean ?: false
        }
        val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        list.addView(text(
            "Отметьте приложения, которые система не должна выгружать из памяти при работе в фоне:",
            13f, palette.muted, bold = false,
        ).apply { setPadding(0, 0, 0, dp(10f)) }, matchWrap())
        items.forEachIndexed { i, o ->
            val label = o.get("label")?.takeIf { v -> v.isJsonPrimitive }?.asString.orEmpty()
            val pkg = o.get("packageName")?.takeIf { v -> v.isJsonPrimitive }?.asString.orEmpty()
            list.addView(CheckBox(activity).apply {
                text = "$label\n$pkg"
                setTextColor(palette.ink)
                buttonTintList = android.content.res.ColorStateList.valueOf(palette.btn)
                isChecked = checked[i]
                setOnCheckedChangeListener { _, on -> checked[i] = on }
            }, matchWrap())
        }
        themedDialog(
            "Всегда активные приложения",
            list,
            bodyHeightDp = 340f,
            buttons = listOf(
                "ОТМЕНА" to {},
                "СОХРАНИТЬ" to {
                    val pkgs = JsonArray()
                    items.forEachIndexed { i, o ->
                        if (checked[i]) o.get("packageName")?.takeIf { v -> v.isJsonPrimitive }?.asString?.let { pkgs.add(it) }
                    }
                    send("perf.saveKeepAlive", JsonObject().apply { add("packages", pkgs) }.toString())
                },
            ),
        )
    }

    // ── Проекция: CarPlay / Android Auto (5c, как cxPageProjection) ───────

    /** Последний снимок projection.presence (ключи как в JS PROJ). */
    private var presence: JsonObject? = null

    fun onProjectionPresence(json: String) {
        presence = runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull() ?: return
        if (visible) rebuild()
    }

    private fun presStr(key: String): String =
        presence?.get(key)?.takeIf { it.isJsonPrimitive }?.asString ?: "unknown"

    private fun presBool(key: String): Boolean =
        presence?.get(key)?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false

    private fun cpLabel(s: String): String = when (s) {
        "connected" -> "подключено"
        "advertising" -> "ожидание подключения"
        "disconnected" -> "не подключено"
        "unavailable" -> "недоступно на этом ГУ"
        else -> "нет данных"
    }

    private fun pageProjection() {
        addHead("page.projection", "projection")
        addToggle("proj", "CarPlay / Android Auto (бета)", "desc.proj", def = false)
        addDiv()
        val cp = presStr("carplay")
        val aa = presStr("androidAuto")
        soundInfoRow("CarPlay", "", statePill(cpLabel(cp), cp == "connected"))
        addDiv()
        soundInfoRow("Android Auto", "", statePill(cpLabel(aa), aa == "connected"))
        addDiv()
        val bound = presBool("carplayAvailable") || presBool("androidAutoAvailable")
        soundInfoRow(
            "Вкладки подключения",
            "Вкладка подключённого телефона появляется в нижнем доке автоматически; здесь настраивается только доступность стека.",
            statePill(if (bound) "телефон подключён" else "нет подключённого телефона", bound),
        )
    }

    // ── Диагностика разработчика (5c, как cxPageDevDiagnostics) ───────────

    private var devCmdText = ""
    private var devCmdOutput = "Результаты read-only проверок и ADB-команд появятся здесь."
    private var devLogOutput = "Выберите источник журнала для чтения."
    private var cmdInputView: EditText? = null
    private var devOutView: TextView? = null
    private var logView: TextView? = null

    /** Как cxDevRunCmd / cxDevQuickCmd: команда уходит в AdbClient через dev.runCommand. */
    private fun runDevCommand(raw: String) {
        val cmd = raw.trim()
        if (cmd.isEmpty()) return
        devCmdText = cmd
        cmdInputView?.setText(cmd)
        devCmdOutput = "Выполняется: $cmd..."
        devOutView?.text = devCmdOutput
        send("dev.runCommand", JsonObject().apply { addProperty("command", cmd) }.toString())
    }

    fun onDevCmdResult(exitCode: Int, output: String) {
        val body = output.ifBlank { "(вывод пуст)" }
        devCmdOutput = "exitCode=$exitCode\n$body"
        devOutView?.text = devCmdOutput
    }

    fun onLogcat(output: String) {
        devLogOutput = output.ifBlank { "Логи отсутствуют" }
        logView?.text = devLogOutput
    }

    private fun pageDevDiagnostics() {
        addHead("page.devDiagnostics", "dev")
        addRootBanner()

        addSect("page.devNetwork")
        addText("Сеть и привилегированный канал",
            "Проверки ниже читают состояние. Восстановление ADB — отдельное действие и его итог появится в общем результате инструментов.")
        soundButtons(
            soundButton("Прочитать правила TTL", 1) {
                runDevCommand("iptables -t mangle -L POSTROUTING -v -n")
            },
            soundButton("Проверить ADB/root", 1) { send("dev.checkRoot", "{}") },
            soundButton("Восстановить ADB/root", 2) { send("perf.recoverAdbd", "{}") },
        )

        addDiv()
        addSect("page.devJit")
        addText("JIT и профили",
            "Проверка свойства только читает состояние. Раунд speed-profile обучает профиль; полная компиляция всех приложений может занять продолжительное время.")
        soundButtons(
            soundButton("Проверить JIT и модель (read-only)", 1) {
                runDevCommand("getprop | grep -E 'dalvik.vm.usejit|ro.product.model'")
            },
            soundButton("Раунд speed-profile…", 1) { confirmJitProfileSweep() },
            soundButton("Полная компиляция всех приложений · долго", 2) {
                send("perf.optimizeAll", "{}")
            },
        )

        addDiv()
        addSect("page.devSound")
        addText("Тест AVAS воспроизводит выбранный звук открытия через внешний динамик автомобиля. Не запускайте во время движения.",
            "Список штатных файлов — только чтение. Для обычного прослушивания выбранного звука закрытия используйте раздел «Звук блокировки».")
        soundButtons(
            soundButton("Тест AVAS: звук открытия", 1) { send("dev.testAvasSound", "{}") },
            soundButton("Список OEM carlock-файлов", 1) {
                runDevCommand("ls -la /vendor/etc/carlock/")
            },
        )

        addDiv()
        addSect("page.devDisplay")
        addText("Действия для статусной панели не нужны при обычном переключении слотов: каждый тумблер строки состояния применяется сразу.",
            "Эта команда только запрашивает пересборку иконок уведомлений; итог выполнения и диагностические строки показываются ниже и в журнале приложения.")
        soundButtons(
            soundButton("Обновить иконки уведомлений", 1) {
                send("dev.testNotificationIcons", "{}")
            },
        )

        addDiv()
        addSect("page.devDebug")
        addText("Отладка HVAC / SystemUI",
            "Разведка температур — read-only. Проба наружного слота меняет диагностические флаги и перезапускает панель несколько раз (~1,5 мин). Установка/откат плагина может перезапустить SystemUI и временно закрыть шторку.")
        addOneShot("tempProbe_btn", "Температуры: read-only разведка",
            "Один проход без записи: ENV_OUTSIDE_TEMPERATURE, AC_AMBIENT_TEMP(+INVALID), AC_INSIDE_TEMP, HVAC_IN_OUT_TEMP, HU_ENVIRONMENTAL_TEMP, TEMPERATURE_STATE и HVAC_TEMPERATURE_SET[49/68]. Итог будет в общем результате и журнале.",
            "status.tempProbe")
        addDiv()
        addOneShot("hvac_ext_probe_btn", "Проба имён слота наружной температуры",
            "Проверяет exttemp → temp_ext → ext_temp по очереди: каждый шаг перерисовывает SystemUI и ждёт 15 с. Всего около 1,5 мин; в конце возвращает флаги к сохранённым тумблерам. Не запускайте во время движения.",
            "hvacdigital.extProbeV2")
        addDiv()
        addOneShot("hvac_restore_btn", "Откатить SystemUI к штатной панели",
            "Снимает оставшийся bind-mount; если плагин затенён копией в /data/app, откатывает её, перезапускает SystemUI и проверяет результат. Шторка и CarPlay могут кратковременно прерваться.",
            "hvacdigital.plugin.restore")
        addDiv()
        addOneShot("hvac_mount_btn", "Установить / подключить цифровой плагин",
            "Ручная операция обслуживания, а не кнопка применения тумблеров. Выполняет проверку/установку bind-mount и обновляет SystemUI; используйте только если плагин отсутствует. Панель и CarPlay могут кратковременно прерваться.",
            "hvacdigital.plugin.enable")
        addDiv()
        soundButtons(
            // Полный VHAL-дамп выполняется только по явному запросу, не в обычном цикле.
            soundButton("Снять read-only дамп VHAL", 1) { send("dev.dumpVhal", "{}") },
            soundButton("Перезапустить монитор CarPlay/AA", 2) {
                send("perf.restartCarplay", "{}")
            },
        )

        addDiv()
        addSect("page.devShell")
        addText("Расширенная консоль ADB/Shell",
            "Произвольная команда может менять систему. Запускайте только команды, смысл которых вам известен; для проверок используйте готовые read-only кнопки выше.")
        val input = EditText(activity).apply {
            hint = "например: iptables -t mangle -L POSTROUTING -v -n (read-only)"
            setHintTextColor(palette.muted)
            setTextColor(palette.ink)
            typeface = Typeface.MONOSPACE
            textSize = 14f
            setSingleLine(true)
            setText(devCmdText)
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
            background = rounded(palette.card2, 10f, palette.line, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    devCmdText = s?.toString().orEmpty()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        cmdInputView = input
        val runRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        runRow.addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        runRow.addView(
            soundButton("ЗАПУСТИТЬ КОМАНДУ", 0) { runDevCommand(devCmdText) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { leftMargin = dp(8f) },
        )
        page.addView(runRow, matchWrap())
        devOutView = monoBox(devCmdOutput, "#85e89d", 240f)

        addDiv()
        addSect("page.devLogs")
        addText("Журналы доступны только для чтения; кнопки не очищают системный logcat.",
            "Выберите источник. Последний результат показывается в поле ниже.")
        val logRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        logRow.addView(soundButton("Последний logcat", 0) {
            devLogOutput = "Чтение logcat…"
            logView?.text = devLogOutput
            send("dev.getLogcat", "{}")
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        logRow.addView(soundButton("Журнал VoiceApp", 1) {
            devLogOutput = "Чтение журнала VoiceApp…"
            logView?.text = devLogOutput
            send("dev.showAppLog", "{}")
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { leftMargin = dp(8f) })
        page.addView(logRow, matchWrap())
        logView = monoBox(devLogOutput, "#9ecbff", 260f)
    }

    /**
     * iter23 P0.6: баннер состояния root-канала. Показываем честно: если канал недоступен,
     * пользователь должен видеть это в интерфейсе, а не только в логе.
     */
    private fun addRootBanner() {
        val st = state.get("rootState")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val port = state.get("rootPort")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        if (st.isEmpty()) return
        // iter27 D2: успех бывает и через unix-сокет (ROOT_UNIX) — не показываем ложное «недоступен».
        val ok = st == "ROOT_5555" || st == "ROOT_UNIX"
        val msg = if (ok)
            if (st == "ROOT_UNIX") "ROOT: канал готов — unix-сокет «adbd» (TCP не используется)"
            else "ROOT: канал готов — порт ${if (port.isEmpty()) "?" else port}"
        else
            "ROOT: канал недоступен — 5555 не отвечает (uid=1000). Детали — кнопка «Проверить root»"
        page.addView(text(msg, 13f, if (ok) Color.parseColor("#18963E") else Color.parseColor("#B54708"), bold = true).apply {
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            background = rounded(if (ok) Color.parseColor("#EBF7EE") else Color.parseColor("#FDF3E7"), 10f)
        }, matchWrap().apply { setMargins(0, 0, 0, dp(10f)) })
    }

    // ── Строки страницы ───────────────────────────────────────────────────

    private fun addHead(titleKey: String, helpKey: String) {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4f), 0, dp(10f))
        }
        row.addView(text(ToolsCatalog.TEXT[titleKey].orEmpty(), 20f, palette.ink, bold = true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(text("?", 16f, palette.onbtn, bold = true).apply {
            gravity = Gravity.CENTER
            background = rounded(palette.btn, 100f)
            setOnClickListener { showHelp(helpKey) }
        }, LinearLayout.LayoutParams(dp(34f), dp(34f)))
        page.addView(row, matchWrap())
    }

    private fun addSect(textKey: String) {
        page.addView(text(ToolsCatalog.TEXT[textKey].orEmpty().uppercase(), 11.5f, palette.muted, bold = true).apply {
            letterSpacing = 0.1f
            setPadding(0, dp(15f), 0, dp(8f))
        }, matchWrap())
    }

    private fun addDiv() = page.addView(divider(), matchWrap(dp(1f)))

    /**
     * iter22 §3: одноразовая кнопка (не тумблер, состояния не хранит).
     * Отправляет `settings.change` с key=<route>, value=true; результат приходит в
     * tools.state.last с action = "settings.<route>" (keepawake) или "hvacdigital.restore".
     */
    private fun addOneShot(key: String, title: String, desc: String, actionPrefix: String) {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10f), 0, dp(10f))
        }
        val info = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        info.addView(text(title, 14.5f, palette.ink, bold = true))
        info.addView(text(desc, 12f, palette.muted, bold = false))
        oneShotNote(info, actionPrefix)
        row.addView(info, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(okButton("ВЫПОЛНИТЬ") {
            send("settings.change", JsonObject().apply {
                addProperty("key", key)
                addProperty("value", true)
            }.toString())
            toast("$title · запуск отправлен")
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        page.addView(row, matchWrap())
    }

    /** Хвост readback под кнопкой: "after=… stay_on=… rc=…" / "RESTORE_OK" — как пришло из shell. */
    private fun oneShotNote(parent: LinearLayout, actionPrefix: String) {
        val r = last ?: return
        val action = r.get("action")?.takeIf { it.isJsonPrimitive }?.asString ?: return
        if (!action.startsWith(actionPrefix)) return
        val ok = r.get("ok")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: true
        val summary = r.get("summary")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        // Хвост readback — из последнего шага (stdout/actual), как он пришёл из shell.
        val steps = r.get("steps")?.takeIf { it.isJsonArray }?.asJsonArray
        val tail = steps?.lastOrNull()?.takeIf { it.isJsonObject }?.asJsonObject?.let { st ->
            listOfNotNull(
                st.get("actual")?.takeIf { it.isJsonPrimitive }?.asString,
                st.get("stdout")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeLast(300),
            ).filter { it.isNotBlank() }.joinToString(" · ")
        }.orEmpty()
        val body = listOf(summary, tail).filter { it.isNotBlank() }.joinToString("\n")
        if (body.isBlank()) return
        parent.addView(text(body, 11.5f,
            if (ok) palette.muted else Color.parseColor("#E5484D"), bold = false).apply {
            setPadding(0, dp(4f), 0, 0)
        }, matchWrap())
    }

    /**
     * iter55 §9 — «Процент заряда» и «Цифровая наружная температура»: второе ПОКАЗЫВАЕТСЯ только
     * при включённом первом (как в референсе), но ВЫБОР владельца при этом НЕ стирается.
     *
     * До правки строки были независимыми: при выключенном проценте заряда тумблер наружной
     * температуры продолжал висеть в списке и его значение выглядело действующим. Скрытие — это
     * только видимость строки: pref не читается, не пишется и не сбрасывается, поэтому включение
     * «Процента заряда» возвращает прежний выбор владельца как есть.
     */
    private fun applyBattDependency(battKey: String, dependent: android.view.View?) {
        if (dependent == null) return
        // Скрываем только при ПОДТВЕРЖДЁННОМ «выключено»: неизвестность не выдаётся за выбор
        // владельца (тогда его сохранённая настройка просто перестала бы быть видна).
        // iter62 §B1: та же трёхзначная модель, что у самого тумблера (pending → on/off →
        // последнее известное). Значение из снимка (`boolState`) для этого не годится: при
        // `unknown` backend кладёт туда встроенный default.
        val pending = pendingClicks[battKey]?.value
        val visible = Toggles45.dependentVisible(strState(battKey + "State"), pending, lastKnownOf(battKey))
        dependent.visibility = if (visible) android.view.View.VISIBLE else android.view.View.GONE
        AppLog.i("ToolsPanel", "UI_DEPENDENCY owner=$battKey dependent_visible=${if (visible) 1 else 0} " +
            "pref_kept=yes " +
            "(скрытие не меняет сохранённый выбор владельца)")
    }

    private fun addToggle(key: String, title: String, descKey: String?, def: Boolean): android.view.View? {
        // JIT toggle is the saved user intent; property and process activity are shown separately.
        // An unknown/conflicted preference stays neutral and is never replaced by runtime readback.
        val jitIntent = if (key == "perfJit") strState("perfJitPreferenceState") else null
        val jitPosition = if (key == "perfJit")
            JitRef.intentPositionOrNull(jitIntent ?: "unknown") else null
        // §4 iter45: `null` for other toggles means «not read yet» (no snapshot/key), not OFF.
        val raw = boolState(key)
        // For JIT, `<key>State` remains the direct property-readback compatibility key;
        // `perfJitPreferenceState` is the tri-state saved intent that positions this switch.
        val prefsState = if (key == "perfJit") strState("perfJitPreferenceState")
            else strState(key + "State")
        val prefsUnknownByBackend = prefsState == "unknown"
        // §4.1 iter46: «известность» теперь ПО КЛЮЧУ, а не по факту «хоть один снимок пришёл».
        // Раньше при частичном/повреждённом снимке отсутствующий ключ считался прочитанным и
        // подменялся дефолтом (у 17 из 19 тумблеров это false) — ложное «выключено».
        val unknownToggle = raw == null || prefsUnknownByBackend
        // Для остальных тумблеров остаётся трёхзначная модель и last-known fallback.
        // JIT позиционируется только по сохранённому намерению, не по property readback.
        val triState = prefsState?.takeIf { it.isNotEmpty() }
            ?: when (raw) { true -> "on"; false -> "off"; null -> "unknown" }
        val pend = pendingClicks[key]
        val lastKnown = if (key == "perfJit") null else lastKnownOf(key)
        val on = when {
            // iter53 §9.1: пока запись не доказана, показываем ВЫБОР ВЛАДЕЛЬЦА (и отдельной
            // подписью честно говорим, что он не подтверждён), а не «старое» значение.
            pend != null -> pend.value
            key != "perfJit" -> Toggles45.switchPosition(triState, lastKnown, def)
            else -> jitPosition ?: false // unknown is visually neutral and disabled below
        }
        if (key != "perfJit") {
            Toggles45.knownPosition(triState)?.let { known ->
                // Последним известным считаем только то, что не перекрыто неподтверждённым выбором.
                if (pend == null) rememberKnown(key, known)
            }
        }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10f), 0, dp(10f))
        }
        val info = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val titleText = when {
            // iter53 §9.1: неподтверждённая запись называется своим именем, без ложного успеха.
            unconfirmedKeys[key] == "write_failed" -> "$title · не применено (запись не удалась)"
            unconfirmedKeys[key] == "conflict" -> "$title · не применено (сохранено другое значение)"
            unconfirmedKeys[key] == "unconfirmed" -> "$title · запись не подтверждена"
            // iter54 §10: намерение сохранено, применение ждёт/не удалось — нейтрально,
            // без красного и без превращения в «выключено».
            pend == null && applyNotes[key] == "pending" -> "$title · сохранено, ждёт применения"
            pend == null && applyNotes[key] == "apply_failed" -> "$title · сохранено, применение не удалось"
            key == "perfJit" && jitPosition == null -> "$title · намерение неизвестно"
            key != "perfJit" && prefsUnknownByBackend -> "$title · состояние не подтверждено"
            key != "perfJit" && unknownToggle -> "$title · состояние ещё не прочитано"
            else -> title
        }
        val titleView = text(titleText, 14.5f, palette.ink, bold = true)
        info.addView(titleView)
        descKey?.let { ToolsCatalog.TEXT[it] }?.let { info.addView(text(it, 12f, palette.muted, bold = false)) }
        addNote(info, key)
        row.addView(info, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val userClick: (Boolean) -> Unit = { checked ->
            // Само событие клика (до любых фоновых задач): устаревшие async-ответы, посчитанные
            // раньше, уже не применятся к тумблеру, тексту и предупреждению.
            if (key == "perfJit") runCatching { AppPerformance.markJitClick() }
            if (key == "perfVideo") runCatching { AppPerformance.markVideoClick() }
            val jitGeneration = if (key == "perfJit") AppPerformance.jitGeneration() else null
            // iter53 §9.1: у клика есть номер. Он едет на backend и возвращается в снимке вместе
            // с ревизией записи — только это доказывает, что снимок видел ИМЕННО нашу запись.
            // Пока доказательства нет, показываем выбор владельца; новые клики перекрывают старые.
            val clickId = com.example.voiceapp3.tools.ToolsStateCausality.nextClickId()
            pendingClicks[key] = com.example.voiceapp3.tools.ToolsStateCausality.PendingClick(
                key = key,
                value = checked,
                clickId = clickId,
                requestedAtMs = android.os.SystemClock.uptimeMillis()
            )
            unconfirmedKeys.remove(key)
            // iter54 §10: новый клик снимает подпись применения ПРОШЛОГО намерения.
            applyNotes.remove(key)
            state.addProperty(key, checked)
            // iter62 §B1: зависимая строка пересчитывается сразу по выбору владельца, не дожидаясь
            // подтверждения записи: иначе экран показывал бы устаревшую композицию.
            if (key == "hvacBatt") applyBattDependency("hvacBatt", battDependentRow)
            send("settings.change", JsonObject().apply {
                addProperty("key", key)
                addProperty("value", checked)
                addProperty("clickId", clickId)
                jitGeneration?.let { addProperty("jitGeneration", it) }
            }.toString())
            toast("$title · ${if (checked) "вкл" else "выкл"}")
        }
        val sw = Switch(activity).apply {
            isChecked = on
            // Unknown saved JIT intent renders neutral and is not clickable until prefs are resolved;
            // an already-pending explicit user click remains visible and enabled.
            isEnabled = key != "perfJit" || jitPosition != null || pend != null
            // Слушатель ставим после начального значения: программная установка не шлёт запись.
            setOnCheckedChangeListener { _, checked -> userClick(checked) }
        }
        row.addView(sw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        page.addView(row, matchWrap())
        return row
    }

    /**
     * §5/§6 iter45: отдельная честная строка «намерение ≠ применение».
     *
     * Тумблер показывает СОХРАНЁННОЕ ЖЕЛАНИЕ владельца; ниже — факт: `applied` (подтверждено),
     * `pending` (ждём сеть/root/канал; функция НЕ выключена) или `off`. Строка нейтральная
     * (не красная), новых кнопок не создаёт.
     */
    private fun addAppliedNote(stateKey: String, reasonKey: String, what: String) {
        val applied = strState(stateKey) ?: return
        val reason = strState(reasonKey).orEmpty()
        val text = when (applied) {
            "applied" -> "$what: применено и подтверждено"
            "pending" -> "$what: ждёт готовности" + (if (reason.isNotEmpty()) " · причина: $reason" else "") +
                " · настройка остаётся включённой"
            "off" -> "$what: выключено"
            // iter55 §9: исход не доказан. Не «выключено» и не «ждите»: настройка сохранена,
            // применение неизвестно; текст нейтральный (не красный), с причиной.
            "unknown" -> "$what: состояние неизвестно · настройка сохранена" +
                (if (reason.isNotEmpty()) " · причина: $reason" else "")
            else -> return
        }
        page.addView(text(text, 11.5f, palette.muted, bold = false).apply {
            setPadding(0, dp(2f), 0, dp(6f))
        }, matchWrap())
    }

    private fun addSeg(key: String, title: String, def: String, width: Int, opts: List<Pair<String, String>>) {
        val cur = strState(key) ?: def
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10f), 0, dp(10f))
        }
        row.addView(text(title, 14.5f, palette.ink, bold = true))
        val seg = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(palette.card2, 13f)
            setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
        }
        opts.forEach { (value, label) ->
            val isSel = value == cur
            seg.addView(text(label, 13.5f, if (isSel) selFg else palette.muted, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(6f), dp(9f), dp(6f), dp(9f))
                background = if (isSel) rounded(selBg, 9f) else null
                setOnClickListener {
                    state.addProperty(key, value)
                    send("settings.change", JsonObject().apply {
                        addProperty("key", key)
                        addProperty("value", value)
                    }.toString())
                    buildPage()
                }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        row.addView(seg, LinearLayout.LayoutParams(dp(width.toFloat()), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8f)
        })
        addNote(row, key)
        page.addView(row, matchWrap())
    }

    private fun addSlider(key: String, title: String, min: Int, max: Int, unit: String, def: Int) {
        val start = intState(key) ?: def
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10f), 0, dp(10f))
        }
        val head = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        head.addView(text(title, 14.5f, palette.ink, bold = true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val value = text("$start$unit", 13f, palette.muted, bold = false)
        head.addView(value)
        row.addView(head, matchWrap())
        val bar = SeekBar(activity).apply {
            this.max = max - min
            progress = start - min
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    value.text = "${p + min}$unit"
                    if (fromUser) schedule(key, p + min)
                }
                override fun onStartTrackingTouch(s: SeekBar?) = Unit
                override fun onStopTrackingTouch(s: SeekBar?) {
                    schedule(key, progress + min, immediate = true)
                }
            })
        }
        row.addView(bar, matchWrap())
        addNote(row, key)
        page.addView(row, matchWrap())
    }

    /** Пауза 220 мс, как cxPendingSlider в JS: без шторма записей яркости. */
    private fun schedule(key: String, v: Int, immediate: Boolean = false) {
        sliderPending.remove(key)?.let { handler.removeCallbacks(it) }
        val task = Runnable {
            sliderPending.remove(key)
            state.addProperty(key, v)
            send("settings.change", JsonObject().apply {
                addProperty("key", key)
                addProperty("value", v)
            }.toString())
        }
        sliderPending[key] = task
        if (immediate) task.run() else handler.postDelayed(task, 220L)
    }

    private fun addThemes() {
        val grid = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val current = strState("theme")
        ToolsCatalog.THEMES.chunked(3).forEach { rowThemes ->
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            rowThemes.forEach { t ->
                row.addView(themeTile(t, selected = t.id == current), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(4f), dp(4f), dp(4f), dp(4f))
                })
            }
            repeat(3 - rowThemes.size) {
                row.addView(View(activity), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            grid.addView(row, matchWrap())
        }
        page.addView(grid, matchWrap())
    }

    /** Плитка палитры: превью страницы, карточки и акцентов — цвета из THEMES (JS). */
    private fun themeTile(t: ToolsCatalog.Theme, selected: Boolean): View {
        val c = t.colors
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4f), dp(4f), dp(4f), dp(6f))
            background = rounded(palette.card2, 13f, strokeColor = if (selected) palette.ink else null, strokeDp = 2f)
            setOnClickListener {
                state.addProperty("theme", t.id)
                send("settings.change", JsonObject().apply {
                    addProperty("key", "theme")
                    addProperty("value", t.id)
                }.toString())
                buildPage()
            }
        }
        val preview = FrameLayout(activity).apply { background = rounded(Color.parseColor(c[0]), 10f) }
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
            background = rounded(Color.parseColor(c[1]), 8f)
        }
        card.addView(View(activity).apply { background = rounded(Color.parseColor(c[2]), 3f) },
            LinearLayout.LayoutParams(dp(40f), dp(5f)))
        card.addView(View(activity).apply { background = rounded(Color.parseColor(c[4]), 3f) },
            LinearLayout.LayoutParams(dp(24f), dp(5f)).apply { topMargin = dp(5f) })
        preview.addView(card, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(64f)).apply {
            setMargins(dp(8f), dp(8f), dp(8f), dp(8f))
        })
        box.addView(preview, matchWrap())
        box.addView(text(t.name + if (selected) " ✓" else "", 12f, palette.ink, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(6f), 0, 0)
        }, matchWrap())
        return box
    }

    /** Runtime evidence for video is displayed separately from the saved perfVideo preference. */
    private fun addVideoRuntimeLine() {
        val generation = AppPerformance.videoRuntimeGeneration()
        val initial = AppPerformance.videoRuntimeFactCached()
        val intent = videoIntentText()
        val line = text(videoRuntimeLineText(initial, intent), 11.5f, palette.muted, bold = false)
        line.setPadding(0, dp(2f), 0, dp(6f))
        page.addView(line, matchWrap())
        runCatching {
            AppPerformance.refreshVideoRuntimeAsync { fresh ->
                handler.post {
                    if (AppPerformance.videoRuntimeGeneration() != generation) return@post
                    line.text = videoRuntimeLineText(fresh, intent)
                    if (initial != fresh) runCatching { onNeedState("perfVideo_runtime_readback") }
                }
            }
        }
    }

    private fun videoIntentText(): String {
        pendingClicks["perfVideo"]?.let {
            return "ожидается ${if (it.value) "включение" else "выключение"} (запись ещё не подтверждена)"
        }
        return when (strState("perfVideoState")) {
            "on" -> "включено"
            "off" -> "выключено"
            "unknown" -> "не подтверждено"
            else -> "ещё не прочитано"
        }
    }

    private fun videoRuntimeLineText(
        fact: com.example.voiceapp3.tools.RuntimeFact?,
        intent: String,
    ): String {
        val prefix = "Сохранённое намерение: $intent. Фактически на устройстве: "
        if (fact == null) return prefix + "проверка ещё не выполнена."
        return prefix + when (fact.state) {
            "on" -> "включено — bind mount и inode источника/цели подтверждены."
            "off" -> when (fact.reason) {
                "target_mount_absent" -> "выключено — bind mount целевого файла не найден."
                "target_inode_differs" -> "выключено — inode цели не совпадает с источником."
                else -> "выключено (${performanceReasonText(fact.reason)})."
            }
            else -> "состояние неизвестно — ${performanceReasonText(fact.reason)}."
        }
    }

    /** Runtime evidence for the saved Keep-Alive package list; readback never runs on main. */
    private fun addKeepAliveRuntimeLine() {
        val generation = AppPerformance.keepAliveRuntimeGeneration()
        val initial = AppPerformance.keepAliveRuntimeSnapshot(activity)
        val line = text(keepAliveRuntimeLineText(initial), 11.5f, palette.muted, bold = false)
        line.setPadding(0, dp(2f), 0, dp(8f))
        page.addView(line, matchWrap())
        runCatching {
            AppPerformance.refreshKeepAliveRuntimeAsync(activity) { fresh ->
                handler.post {
                    if (AppPerformance.keepAliveRuntimeGeneration() != generation ||
                        AppPerformance.getKeepAliveApps(activity).distinct().toSet() != fresh.selected
                    ) return@post
                    line.text = keepAliveRuntimeLineText(fresh)
                    if (initial != fresh) runCatching { onNeedState("keepAlive_runtime_readback") }
                }
            }
        }
    }

    private fun keepAliveRuntimeLineText(snapshot: com.example.voiceapp3.tools.KeepAliveSnapshot?): String {
        if (snapshot == null) {
            val selected = AppPerformance.getKeepAliveApps(activity).distinct()
            return if (selected.isEmpty()) {
                "Фактически на устройстве: нет выбранных приложений."
            } else {
                "Фактически на устройстве: проверка ещё не выполнена для ${selected.size} приложений."
            }
        }
        if (snapshot.selected.isEmpty()) return "Фактически на устройстве: нет выбранных приложений."
        val summary = com.example.voiceapp3.tools.PerformanceFacts.keepAliveSummary(
            snapshot.selected, snapshot.facts,
        )
        val details = snapshot.selected.take(8).map { pkg ->
            val fact = snapshot.facts[pkg]
            val status = if (fact == null) {
                "неизвестно: ${performanceReasonText("not_read_yet")}"
            } else when (fact.state) {
                "on" -> performanceReasonText(fact.reason)
                "off" -> "не применено: ${performanceReasonText(fact.reason)}"
                else -> "неизвестно: ${performanceReasonText(fact.reason)}"
            }
            "$pkg — $status"
        }
        val remaining = snapshot.selected.size - details.size
        return buildString {
            append("Фактическое состояние Keep-Alive: ").append(summary)
            if (details.isNotEmpty()) append("\n").append(details.joinToString("\n"))
            if (remaining > 0) append("\n… и ещё ").append(remaining).append(" приложений")
        }
    }

    private fun performanceReasonText(reason: String): String = when (reason) {
        "mount_and_inode_match" -> "bind mount и inode подтверждены"
        "target_mount_absent" -> "целевой mount не найден"
        "target_inode_differs" -> "inode цели отличается"
        "proc_mounts_unreadable" -> "не удалось прочитать /proc/mounts"
        "mount_query_rc_missing" -> "нет кода результата проверки mount"
        "mount_line_missing" -> "строка mount не получена"
        "mount_line_mismatch" -> "строка mount не совпадает с целевым путём"
        "source_inode_unreadable" -> "не удалось прочитать inode источника"
        "target_inode_unreadable" -> "не удалось прочитать inode цели"
        "zero_inode" -> "inode вернул нулевое значение"
        "invalid_package" -> "некорректное имя пакета"
        "whitelist_read_failed" -> "не удалось прочитать whitelist"
        "not_in_deviceidle_whitelist" -> "пакет отсутствует в device-idle whitelist"
        "oom_read_failed" -> "не удалось прочитать oom_score_adj"
        "oom_read_empty" -> "пустой ответ о процессах"
        "oom_read_malformed" -> "ответ о процессах некорректен"
        "oom_score_adj_not_confirmed" -> "oom_score_adj не равен -900"
        "whitelisted_no_running_process" -> "whitelist подтверждён; процесс сейчас не запущен"
        "whitelist_and_oom_confirmed" -> "whitelist и oom_score_adj=-900 подтверждены"
        "not_read_yet" -> "проверка ещё не выполнена"
        else -> reason
    }

    /** Read-only diagnostics line: direct property fact and process-local activity are explicit. */
    private fun addJitRuntimeLine() {
        val gen0 = AppPerformance.jitGeneration()
        val fact = runCatching { AppPerformance.jitRuntimeFactCached() }.getOrNull()
        val view = text(jitRuntimeLineText(fact, gen0), 11.5f, palette.muted, bold = false)
        jitRuntimeView = view
        page.addView(view, matchWrap())

        // Verification is gated by a saved `jit_pedido`. With no request it emits `no_pedido` and
        // sends no property command; process activity remains a separate read-only sample.
        runCatching {
            BgWorker.post("ToolsPanel.jitVerify") {
                runCatching { AppPerformance.verifyJitOnly(activity) }
                handler.post {
                    if (AppPerformance.jitGeneration() == gen0) {
                        jitRuntimeView?.text = jitRuntimeLineText(
                            AppPerformance.jitRuntimeFactCached(), gen0,
                        )
                    }
                }
            }
        }
        // Refresh only the diagnostic line. A property readback must never reposition the saved-intent toggle.
        runCatching {
            AppPerformance.refreshJitRuntimeAsync(activity) { fresh ->
                handler.post {
                    if (AppPerformance.jitGeneration() != gen0) {
                        com.example.voiceapp3.tools.AppLog.i(
                            "CENTRAL_Tools", "JIT_UI stale_diagnostic skipped generation_changed"
                        )
                    } else {
                        jitRuntimeView?.text = jitRuntimeLineText(fresh, gen0)
                    }
                }
            }
        }
    }

    private fun jitRuntimeLineText(fact: JitRef.PropFact?, generation: Int): String {
        val property = when {
            fact == null -> "unknown (not read yet)"
            fact.value == JitRef.Prop.TRUE -> "true"
            fact.value == JitRef.Prop.FALSE -> "false"
            else -> "unknown (${fact.reason})"
        }
        val savedIntent = strState("perfJitPreferenceState") ?: "unknown"
        val intentRuntimeNote = when {
            savedIntent == "on" && fact?.value == JitRef.Prop.FALSE ->
                "intent_on_runtime_off: сохранено ON, runtime OFF — используйте отдельное действие «Повторно применить JIT ON…»; автоматика не переписывает свойство"
            savedIntent == "on" && (fact == null || fact.value == JitRef.Prop.UNKNOWN) ->
                "сохранено ON, runtime пока неизвестен — повторное применение доступно только после явного подтверждения"
            savedIntent == "off" && fact?.value == JitRef.Prop.TRUE ->
                "сохранено OFF, runtime сейчас ON — свойство не меняется автоматически"
            else -> null
        }
        val evidence = runCatching { AppPerformance.jitProcessEvidenceCached() }.getOrNull()
        val activity = when (evidence?.activity) {
            "executable_jit_mapping_observed_in_process" ->
                "исполняемая JIT-карта наблюдалась в этом процессе"
            "no_executable_jit_mapping_observed_at_sample" ->
                "в этом снимке нет исполняемой JIT-карты; это не доказывает глобальный OFF"
            "no_jit_cache_mapping_observed_at_sample" ->
                "в этом снимке не найдено имя JIT-карты; это не доказывает глобальный OFF"
            else -> "недостаточно данных о runtime-активности"
        }
        val evidenceMeta = evidence?.let {
            val ageMs = (System.currentTimeMillis() - it.timestampMs).coerceAtLeast(0L)
            " (pid=${it.pid}, maps=${it.maps.status}/${it.maps.reason}, age_ms=$ageMs)"
        } ?: " (maps ещё не прочитаны)"
        val hint = runCatching { AppPerformance.jitVerifyHintCached(generation) }.getOrNull()
        return buildString {
            append("getprop dalvik.vm.usejit: ").append(property)
            append(" · runtime activity: ").append(activity).append(evidenceMeta)
            if (!intentRuntimeNote.isNullOrBlank()) append(" · ").append(intentRuntimeNote)
            if (!hint.isNullOrBlank()) append(" · ").append(hint)
        }
    }

    private fun addText(title: String, body: String) {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10f), 0, dp(10f))
        }
        box.addView(text(title, 14.5f, palette.ink, bold = true))
        box.addView(text(body, 12f, palette.muted, bold = false))
        page.addView(box, matchWrap())
    }

    /** Примечание результата под контролом (cxNote): итог последнего действия по этому ключу. */
    private fun addNote(parent: LinearLayout, key: String) {
        val r = last ?: return
        if (!r.has("action") || r.get("action").asString != "settings.$key") return
        val summary = r.get("summary")?.takeIf { it.isJsonPrimitive }?.asString ?: return
        val ok = r.get("ok")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: true
        parent.addView(text(summary, 12f, if (ok) palette.muted else Color.parseColor("#E5484D"), bold = false).apply {
            setPadding(0, dp(4f), 0, 0)
        }, matchWrap())
    }

    // ── Справка ───────────────────────────────────────────────────────────

    private fun showHelp(key: String) {
        val h = ToolsCatalog.HELP[key] ?: return
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        h.rows.forEach { (title, desc) ->
            body.addView(text(title, 14.5f, palette.ink, bold = true), matchWrap())
            body.addView(text(desc, 13f, palette.muted, bold = false).apply {
                setPadding(0, dp(2f), 0, dp(14f))
            }, matchWrap())
        }
        themedDialog(h.title, body, bodyHeightDp = 360f, buttons = listOf("ЗАКРЫТЬ" to {}))
    }

    /**
     * Диалог в цветах панели (palette). Системный AlertDialog берёт цвет текста из темы приложения,
     * поэтому на тёмных палитрах текст сливался с фоном.
     */
    private fun themedDialog(
        title: String,
        body: View,
        bodyHeightDp: Float?,
        buttons: List<Pair<String, () -> Unit>>,
    ): AlertDialog {
        lateinit var dialog: AlertDialog
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(18f), dp(20f), dp(12f))
            background = rounded(palette.card, 16f)
        }
        box.addView(text(title, 18f, palette.ink, bold = true), matchWrap().apply { bottomMargin = dp(12f) })
        val content: View = if (bodyHeightDp != null) ScrollView(activity).apply { addView(body) } else body
        box.addView(content, matchWrap(
            if (bodyHeightDp != null) dp(bodyHeightDp) else LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        buttons.forEach { (label, action) ->
            row.addView(text(label, 14f, palette.ink, bold = true).apply {
                setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
                setOnClickListener { dialog.dismiss(); action() }
            })
        }
        box.addView(row, matchWrap().apply { topMargin = dp(8f) })
        dialog = AlertDialog.Builder(activity).setView(box).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
        return dialog
    }

    // ── Дерево: видимость и поиск (как cxVisible / cxFind в JS) ───────────

    private fun hasPage(node: ToolsCatalog.Node?): Boolean =
        node?.page != null && node.page in JS_PAGES

    private fun isVisibleNode(node: ToolsCatalog.Node?): Boolean =
        node != null && (hasPage(node) || node.children.any { isVisibleNode(it) })

    private fun firstVisiblePage(): ToolsCatalog.Node? {
        fun walk(list: List<ToolsCatalog.Node>): ToolsCatalog.Node? {
            for (n in list) {
                if (hasPage(n)) return n
                walk(n.children)?.let { return it }
            }
            return null
        }
        return walk(ToolsCatalog.TREE)
    }

    private fun findNode(id: String): ToolsCatalog.Node? {
        fun walk(list: List<ToolsCatalog.Node>): ToolsCatalog.Node? {
            for (n in list) {
                if (n.id == id) return n
                walk(n.children)?.let { return it }
            }
            return null
        }
        return walk(ToolsCatalog.TREE)
    }

    /** Раскрывает всех предков узла, чтобы выбранный пункт был виден (cxOpenPath). */
    private fun ensureOpen(id: String) {
        fun walk(list: List<ToolsCatalog.Node>, path: List<String>): List<String>? {
            for (n in list) {
                if (n.id == id) return path
                walk(n.children, path + n.id)?.let { return it }
            }
            return null
        }
        walk(ToolsCatalog.TREE, emptyList())?.forEach { open[it] = true }
    }

    // ── Значения снимка ───────────────────────────────────────────────────

    /** Как JS: '0' и 0 — выключено; прочие примитивы — по truthiness. */
    /**
     * §6.3 iter50: последнее ПОДТВЕРЖДЁННОЕ положение каждого тумблера (по `*State`), чтобы при
     * `unknown` не подставлять backend default и не терять уже показанный факт. Живёт только в
     * этом экземпляре панели: переживает перерисовку/частичный снимок, но не выдаётся за
     * сохранённое намерение (подпись «состояние не подтверждено» остаётся).
     */
    private val lastKnownPos = HashMap<String, Boolean>()

    /**
     * iter52 §8.2: «последнее известное положение» ЖИВЁТ НА ДИСКЕ, а не в памяти панели.
     *
     * Раньше `lastKnownPos` был обычным `HashMap`: после холодного старта при `unknown` из
     * снимка положение тумблера падало в backend-default (у 17 из 19 ключей это `false`), и
     * выглядело как сохранённый выбор владельца. Теперь последнее ПОДТВЕРЖДЁННОЕ положение
     * читается из Prefs2 при холодном старте и показывается с подписью «не подтверждено»;
     * никакая из этих веток ничего не ПИШЕТ в настройки.
     */
    private fun lastKnownKey(key: String) = "tools_lastknown_$key"

    private fun lastKnownOf(key: String): Boolean? =
        lastKnownPos[key] ?: runCatching { Prefs2.getBooleanOrNull(activity, lastKnownKey(key)) }
            .getOrNull()?.also { lastKnownPos[key] = it }

    private fun rememberKnown(key: String, value: Boolean) {
        lastKnownPos[key] = value
        runCatching { Prefs2.putBoolean(activity, lastKnownKey(key), value) }
    }

    /**
     * iter53 §9.1: выбор владельца, ожидающий ДОКАЗАТЕЛЬСТВА записи.
     *
     * У каждого клика есть номер (`clickId`), который едет на backend и возвращается в снимке
     * вместе с ревизией записи. Пока снимок не показал нашу запись, значение тумблера —
     * выбор владельца; доказательство приходит только из `ToolsStateCausality.decide`, а не из
     * количества ответов.
     */
    private val pendingClicks = HashMap<String, com.example.voiceapp3.tools.ToolsStateCausality.PendingClick>()

    /**
     * Ключи, по которым запись НЕ подтверждена: `write_failed` (запись вернула ошибку),
     * `conflict` (снимок увидел нашу запись и показывает другое значение) или `unconfirmed`
     * (подтверждения нет дольше [com.example.voiceapp3.tools.ToolsStateCausality.UNCONFIRMED_AFTER_MS]).
     * Это видимая подпись, а не «ложный успех».
     */
    private val unconfirmedKeys = HashMap<String, String>()

    /**
     * iter54 §10: факт ПРИМЕНЕНИЯ отдельно от факта сохранения намерения.
     *
     * `pending` — намерение сохранено, side effect ждёт канала/сети (например TTL ON без
     * uplink). Это НЕ «выключено» и не ошибка записи: подпись нейтральная.
     * `apply_failed` — сохранено, но применение вернуло ошибку.
     */
    private val applyNotes = HashMap<String, String>()

    /** Ревизия записи из последнего снимка (`rev`). `null` — снимок без причины. */
    private var snapshotRev: Long? = null

    private fun boolState(key: String): Boolean? {
        // §6.2 iter47: ключа нет в ПОСЛЕДНЕМ снимке → «не прочитано» (даже если старое значение
        // ещё лежит в слитом `state`). Раньше слитый снимок показывал устаревшее значение.
        if (stateLoaded && key !in snapshotKeys) return null
        val el = state.get(key)?.takeIf { it.isJsonPrimitive } ?: return null
        val p = el.asJsonPrimitive
        return when {
            p.isBoolean -> p.asBoolean
            p.isNumber -> p.asInt != 0
            // §4 iter45: строка "false" раньше читалась как ВКЛ (`isNotEmpty && != "0"`).
            // Непонятное значение — «не прочитано» (null), а не OFF. Правило — в Toggles45 (тесты).
            else -> com.example.voiceapp3.tools.Toggles45.boolOrNull(p.asString)
        }
    }

    private fun strState(key: String): String? {
        if (stateLoaded && key !in snapshotKeys) return null
        return state.get(key)?.takeIf { it.isJsonPrimitive }?.asString
    }

    private fun intState(key: String): Int? =
        state.get(key)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asInt }.getOrNull() }

    // ── Общие элементы ────────────────────────────────────────────────────

    private fun divider(): View = View(activity).apply { setBackgroundColor(palette.line) }

    private fun matchWrap(heightPx: Int = LinearLayout.LayoutParams.WRAP_CONTENT) =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, heightPx)

    private fun text(value: String, sizeSp: Float, color: Int, bold: Boolean): TextView =
        TextView(activity).apply {
            text = value
            textSize = sizeSp
            setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }

    private fun rounded(color: Int, radiusDp: Float, strokeColor: Int? = null, strokeDp: Float = 0f): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != null && strokeDp > 0f) setStroke(dp(strokeDp), strokeColor)
        }

    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Float): Int = (v * density + 0.5f).toInt()

    private companion object {
        /** Страницы, которые существуют в TOOLS_PAGES (index.html): по ним строится видимость дерева. */
        val JS_PAGES = setOf(
            "devDiagnostics", "screen", "projection", "notifications", "status",
            "lockSound", "windows", "networkTtl", "performance",
        )
    }
}
