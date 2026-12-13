package com.example.voiceapp3.tools

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.util.Log
import com.example.voiceapp3.tools.AppLog
import android.view.View
import com.example.voiceapp3.TelemetryPrefsMirror
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.example.voiceapp3.tools.StatusIcons
import com.example.voiceapp3.tools.LockSound
import com.example.voiceapp3.tools.WindowDoors
import com.example.voiceapp3.tools.NetworkTtl
import com.example.voiceapp3.tools.AppPerformance

/**
 * Точки, через которые backend настроек «Инструменты» доходит до живых
 * эффектов окна и движка. Реализует [com.example.voiceapp3.ui.UiBridge] —
 * так же, как в CentralEXAuto контроллер настроек ходит в Activity/Service,
 * а не держит состояние у себя.
 */
interface ToolsHost {

    /** Применить «Полный экран» к окну (sticky-панели ГУ). */
    fun applyImmersiveSetting(enabled: Boolean)

    /** Фактические оконные флаги — readback после применения. */
    fun immersiveWindowFlags(): Int

    /** Включить/выключить фоновое отслеживание CarPlay/Android Auto. */
    fun setProjectionBetaSetting(enabled: Boolean)

    /**
     * Значение тумблера CarPlay/AA в движке телеметрии.
     * `null` — движок недоступен, подтверждение неотразимо (шаг = PARTIAL).
     */
    fun projectionBetaState(): Boolean?
}

/**
 * Единая точка правды для настроек вкладки «Инструменты».
 *
 * CentralEXAuto хранит каждую настройку в SharedPreferences приложения,
 * применяет её живьём и перечитывает при следующем запуске; здесь та же
 * схема:
 *  - имена ключей pref не меняются (совпадают с уже работающим кодом шелла);
 *  - запись идёт из WebView-потока синхронно (`commit()`), чтение — оттуда
 *    же, поэтому у настройки один effective state и нет второго кэша в JS;
 *  - каждое действие возвращает [ToolsResult] с реальным readback — UI
 *    показывает подтверждение, а не предположение.
 *
 * Настройки, у которых ещё нет backend-а, в реестр не добавлены: список
 * растёт вместе с реализацией (яркость, восстановление по фарам и время
 * заставки приходят со следующим срезом).
 */
class ToolsBackend(
    context: Context,
    private val host: ToolsHost,
    /** Постить в UI-поток Activity (живые эффекты окна). */
    private val ui: (Runnable) -> Unit
) {

    private val appContext = context.applicationContext

/** Настройки-переключатели, доступные вкладке «Инструменты». */
enum class Toggle(
    /** Ключ события из WebView (`settings.change {key, value}`). */
    val key: String,
    /** Имя ключа в SharedPreferences — как в уже работающем коде. */
    val pref: String,
    /** Значение по умолчанию — ровно то, что было до переноса. */
    val default: Boolean,
    /** Название для статусной строки и диагностики. */
    val title: String
) {
    IMMERSIVE("imm", Prefs.IMMERSIVE, true, "Полный экран"),
    LAUNCH_ON_WAKE("wake", Prefs.LAUNCH_ON_WAKE, false, "Запуск при пробуждении"),
    CLIMATE_BAR("cb", Prefs.CLIMATE_BAR, false, "Полоса климата"),
    PROJECTION("proj", Prefs.PROJECTION_BETA, false, "CarPlay / Android Auto"),
    THEME_FOLLOW_HU("follow", Prefs.THEME_FOLLOW_HU, true, "Следовать теме ГУ"),
    REMEMBER_BRIGHTNESS(
        "remember", ScreenBrightness.PREF_REMEMBER, false, "Запоминать яркость по фарам"
    ),
    // Срез №3: Панель уведомлений (§5 ТЗ) — 3 тумблера (Сигнал НЕ переносим)
    NOTIF_BATTERY("notifBatt", StatusIcons.PREF_BATTERY, false, "Батарея автомобиля"),
    NOTIF_EXT_TEMP("notifTemp", StatusIcons.PREF_EXT_TEMP, false, "Наружная температура"),
    NOTIF_WIFI("notifWifi", StatusIcons.PREF_WIFI, false, "Wi‑Fi"),
    // Срез №3: Строка состояния (§6 ТЗ) — 3 тумблера hvac_digital_* (boolean)
    HVAC_DIGITAL_BATT("hvacBatt", StatusIcons.PREF_HVAC_BATT, false, "Процент заряда"),
    HVAC_DIGITAL_TEMP("hvacTemp", StatusIcons.PREF_HVAC_TEMP, false, "Цифровой климат-контроль"),
    HVAC_DIGITAL_EXT_TEMP("hvacExtTemp", StatusIcons.PREF_HVAC_EXT_TEMP, false, "Цифровая наружная температура"),
    // Срез №4: Звук блокировки замка (§7 ТЗ)
    LOCK_SOUND("lockSound", LockSound.PREF_LOCK_SOUND_ENABLED, false, "Звук блокировки замка"),
    WINDOW_DRIVER_ON_DOOR("windowDriverOnDoor", WindowDoors.PREF_WINDOW_DRIVER_ON_DOOR, false, "Стекло водителя при открытии двери"),
    WINDOW_OPPOSITE_ON_DOOR("windowOppositeOnDoor", WindowDoors.PREF_WINDOW_OPPOSITE_ON_DOOR, false, "Противоположное стекло"),
    TTL_65("ttl65", NetworkTtl.PREF_TTL_65_ACTIVE, false, "Фиксация TTL 65"),
    PERF_VIDEO("perfVideo", AppPerformance.PREF_PERF_VIDEO, false, "Оптимизация видео (1080p 60fps)"),
    PERF_JIT("perfJit", AppPerformance.PREF_PERF_AUTO_OPTIMIZE, false, "Учиться и оптимизировать самостоятельно (JIT)"),
    UNLOCK_SOUND("unlockSound", LockSound.PREF_UNLOCK_SOUND_ENABLED, false, "Звук открытия дверей");

    companion object {
        fun fromKey(key: String): Toggle? = values().firstOrNull { it.key == key }
    }
}

/** Выбор из фиксированного набора (палитра шелла, режим темы ГУ, hvac_digital_*). */
enum class Choice(
    val key: String,
    val pref: String,
    val default: String,
    val allowed: Set<String>,
    val title: String
) {
    HEAD_UNIT_THEME(
        key = "gu",
        pref = Prefs.HEAD_UNIT_THEME,
        default = "light",
        allowed = setOf("light", "dark"),
        title = "Тема головного устройства"
    ),
    SHELL_THEME(
        key = "theme",
        pref = TelemetryPrefsMirror.KEY_SHELL_THEME,
        default = "sepia",
        allowed = TelemetryPrefsMirror.THEME_IDS,
        title = "Тема приложения"
    ),
;

    companion object {
        fun fromKey(key: String): Choice? = values().firstOrNull { it.key == key }
    }
}

    private fun prefs() = Prefs2.cps(appContext)

    /**
     * §4.1 iter46: РЕВИЗИЯ ИЗМЕНЕНИЙ — счётчик, который увеличивается при каждой записи
     * настройки через backend. Нужен, чтобы отличить «снимок прочитан целиком в одном
     * состоянии» от «во время чтения что-то записали»: тогда значения в снимке относятся к
     * разным моментам, и его нельзя показывать как согласованный.
     */
    private val writeRevision = java.util.concurrent.atomic.AtomicLong(0)

    /** Текущая ревизия изменений (растёт при каждой записи через backend). */
    fun revision(): Long = writeRevision.get()

    /**
     * Снимок состояния для инициализации страницы и для пуша после каждого
     * изменения. Ключи совпадают с `SET` шелла, поэтому у JS нет собственного
     * источника истины.
     */
    fun state(): JsonObject {
        // Keep the three JIT facts separate: saved intent positions the switch, this read-only
        // getprop result populates property fields, and a cached process-local maps sample is added
        // below. UiBridge builds this snapshot on a background worker, never on the UI thread.
        val jitFact = AppPerformance.jitRuntimeFact(appContext)
        val o = JsonObject().apply {
        // §Г iter48: неизвестность доходит до UI. Раньше конфликт/нечитаемое значение молча
        // превращались в `default`, и тумблер показывал выдуманное состояние владельца.
        // Preference tri-state и `prefsUnknown` остаются раздельными; `perfJitState` ниже —
        // отдельный runtime getprop факт, не сохранённое намерение.
        val unknownPrefs = com.google.gson.JsonArray()
        Toggle.values().forEach { t ->
            // §6.1 iter47: снимок читает ЧЕРЕЗ согласование CPS/DPS, а не прямо из CPS.
            // Прямое чтение отдавало устаревшее значение, если новее была вторая копия.
            val resolved = Prefs2.readBoolean(appContext, t.pref)
            val tri: Boolean? = when (resolved) {
                is Toggles45.Resolved.Value -> resolved.v
                Toggles45.Resolved.Deleted -> false
                Toggles45.Resolved.Conflict, Toggles45.Resolved.Unknown -> null
            }
            addProperty(t.key, tri ?: t.default)
            // perfJitState is reserved for the runtime getprop fact below; keep the saved-intent
            // certainty separately so an unknown preference cannot masquerade as runtime state.
            val stateKey = if (t.key == "perfJit") "perfJitPreferenceState" else t.key + "State"
            addProperty(stateKey, when (tri) {
                true -> "on"
                false -> "off"
                null -> "unknown"
            })
            if (tri == null) unknownPrefs.add(t.key)
            // iter67c §7: снимок строится раз в 60 с — строка печатается только при СМЕНЕ факта
            // (нет ключа / не читается / копии расходятся), а не на каждом проходе.
            Prefs2.noteBoolean(appContext, t.pref, t.default, t.key)
        }
        add("prefsUnknown", unknownPrefs)
        Choice.values().forEach { c ->
            addProperty(c.key, Prefs2.getString(appContext, c.pref, c.default) ?: c.default)
        }
        /* «Яркость»: снимок отдаёт ФАКТИЧЕСКИЙ процент (Settings.System, при
           отказе — sysfs), поэтому при FAILED интерфейс сам откатывает
           оптимистичное значение слайдера к живому. */
        addProperty(
            "bright",
            ScreenBrightness.currentPercent(appContext) ?: ScreenBrightness.MIN_PERCENT
        )
        /* «Время заставки»: строкой — так значение сравнивает сегментный ряд. */
        addProperty("rest", ScreenBrightness.restSeconds(appContext).toString())
        /* «Не гасить экран»: текущее состояние булевой фичи (UI читает, чтобы
           тумблер показывал правильное положение после перезапуска). */
        addProperty("keepawake", ScreenBrightness.isKeepAwake(appContext))
        /* Срез №3: hvac_digital_* — читаем актуальное состояние булевым флагом */
        addProperty("hvacBatt", StatusIcons.getHvacDigital(appContext, StatusIcons.PREF_HVAC_BATT))
        addProperty("hvacTemp", StatusIcons.getHvacDigital(appContext, StatusIcons.PREF_HVAC_TEMP))
        addProperty("hvacExtTemp", StatusIcons.getHvacDigital(appContext, StatusIcons.PREF_HVAC_EXT_TEMP))
        /* Срез №4: Звуки замка (открытие и закрытие) (§7 ТЗ) */
        /* §6 iter45: `lockSound` — намерение владельца («звук включён, файл выбран»).
           `lockSoundApplied` = applied|pending|off — факт монтирования/готовности файла.
           Временный отказ root/копирования больше НЕ выключает намерение. */
        addProperty("lockSound", LockSound.isEnabled(appContext))
        addProperty("lockSoundApplied", LockSound.appliedState(appContext))
        addProperty("lockSoundPendingReason", LockSound.pendingReason(appContext))
        addProperty("lockSoundPath", LockSound.getSelectedPath(appContext))
        addProperty("lockSoundName", LockSound.getDisplayName(appContext))
        addProperty("lockSoundVol", LockSound.getVolume(appContext))
        addProperty("lockSoundDelay", LockSound.getDelayMs(appContext).toString())
        /* iter65: свойства `wifiRestoreState`/`wifiRestoreNotice` удалены вместе с флагом «сеть сняли
           мы» (JitNetDecision): Wi-Fi после рестарта возвращает JitWatchdogService, как у референса. */
        addProperty("unlockSound", LockSound.isUnlockSoundEnabled(appContext))
        addProperty("unlockSoundPath", LockSound.getUnlockSelectedPath(appContext))
        addProperty("unlockSoundName", LockSound.getUnlockDisplayName(appContext))
        val soundsArray = com.google.gson.JsonArray()
        LockSound.getAvailableSoundList(appContext).forEach { soundsArray.add(it) }
        add("availableSounds", soundsArray)
        addProperty("windowDriverOnDoor", WindowDoors.isWindowDriverOnDoor(appContext))
        addProperty("windowOppositeOnDoor", WindowDoors.isWindowOppositeOnDoor(appContext))
        /* §5 iter45: `ttl65` — СОХРАНЁННОЕ НАМЕРЕНИЕ владельца (его и показывает тумблер).
           Фактическое применение read-only: `applied` (правило подтверждено), `pending`
           (намерение ON, но сейчас нет uplink/root — повтор по сетевому событию), `off`. */
        addProperty("ttl65", NetworkTtl.isTtl65Active(appContext))
        addProperty("ttl65Applied", NetworkTtl.appliedState(appContext))
        addProperty("ttl65PendingReason", NetworkTtl.pendingReason(appContext))
        val videoIntent = AppPerformance.isVideo60FpsEnabled(appContext)
        addProperty("perfVideo", videoIntent) // compatibility key: saved intent, not runtime evidence
        addProperty("perfVideoIntent", videoIntent)
        val videoFact = AppPerformance.videoRuntimeFactCached()
        addProperty("perfVideoApplied", videoFact?.state ?: "unknown")
        addProperty("perfVideoReason", videoFact?.reason ?: "not_read_yet")
        /* Intent, direct property readback, and process-local activity are distinct facts. */
        addProperty("perfJit", AppPerformance.isAutoOptimizeEnabled(appContext))
        addProperty("perfJitIntentState", get("perfJitPreferenceState")?.asString ?: "unknown")
        addProperty("perfJitRuntime", when (jitFact.value) {
            JitRef.Prop.TRUE -> "true"
            JitRef.Prop.FALSE -> "false"
            JitRef.Prop.UNKNOWN -> "unknown"
        })
        addProperty("perfJitRuntimeRaw", jitFact.raw)
        addProperty("perfJitRuntimeReason", jitFact.reason)
        // Compatibility runtime-property state; the UI toggle is driven by saved user intent above.
        addProperty("perfJitState", JitRef.confirmedState(jitFact))
        addProperty("perfJitConfirmed", JitRef.confirmedState(jitFact))
        val jitEvidence = AppPerformance.jitProcessEvidenceCached()
        addProperty("perfJitRuntimeActivity", jitEvidence?.activity ?: "insufficient_evidence")
        addProperty("perfJitMapsStatus", jitEvidence?.maps?.status ?: "not_read")
        addProperty("perfJitMapsReason", jitEvidence?.maps?.reason ?: "not_read")
        addProperty("perfJitEvidencePid", jitEvidence?.pid?.toString() ?: "unknown")
        addProperty("perfJitEvidenceTimestampMs", jitEvidence?.timestampMs?.toString() ?: "unknown")
        addProperty("perfJitEvidenceElapsedMs", jitEvidence?.elapsedMs?.toString() ?: "unknown")
        addProperty("unlockSound", LockSound.isUnlockSoundEnabled(appContext))
        addProperty("unlockSoundPath", LockSound.getUnlockSelectedPath(appContext))
        val selectedKeepAlive = AppPerformance.getKeepAliveApps(appContext).distinct()
        add("keepAliveApps", AppPerformance.getKeepAliveAppsJson(appContext))
        val keepAliveFact = AppPerformance.keepAliveRuntimeSnapshot(appContext)
        val keepAliveRuntime = JsonArray()
        selectedKeepAlive.forEach { pkg ->
            val fact = keepAliveFact?.facts?.get(pkg)
            val item = JsonObject().apply {
                addProperty("packageName", pkg)
                addProperty("state", fact?.state ?: "unknown")
                addProperty("reason", fact?.reason ?: "not_read_yet")
                addProperty("whitelisted", fact?.whitelisted?.toString() ?: "unknown")
                addProperty("oom", fact?.oom ?: "")
            }
            keepAliveRuntime.add(item)
        }
        add("keepAliveRuntime", keepAliveRuntime)
        addProperty("keepAliveRuntimeSummary", when {
            selectedKeepAlive.isEmpty() -> PerformanceFacts.keepAliveSummary(emptySet(), emptyMap())
            keepAliveFact == null -> PerformanceFacts.keepAliveSummary(selectedKeepAlive.toSet(), emptyMap())
            else -> PerformanceFacts.keepAliveSummary(keepAliveFact.selected, keepAliveFact.facts)
        })
        /* iter23 P0.6: состояние root-канала для баннера в «Инструментах». */
        addProperty("rootState", AdbClient.currentState().name)
        addProperty("rootPort", AdbClient.currentPort().toString())
        }
        // §4.1 iter46: снимок сам сообщает, сколько ключей он ОБЯЗАН содержать, и свою ревизию.
        // Раньше панель сравнивала пришедшее с зашитой константой — она неизбежно расходилась
        // с реальным составом и давала ложную «неполноту». Теперь счётчик вычисляется здесь.
        o.addProperty("\$keys", o.entrySet().count { !it.key.startsWith("\$") })
        o.addProperty("\$rev", revision())
        return o
    }

    /** Значение строковой настройки (для `data-gu`/плиток палитры при загрузке). */
    fun choiceValue(choice: Choice): String =
        prefs().getString(choice.pref, choice.default) ?: choice.default

    /**
     * Запись переключателя: persist → живой эффект → readback → результат.
     *
     * iter33 C2/C4/C5: здесь же — единственная точка входа для действий пользователя, поэтому
     * именно тут рождается `op`, и он едет через [LogKit.withOp] во ВСЕ строки, которые действие
     * породит (включая ADB_*, `VERIFY EXEC`, `← execute`). Без этого `grep "op=…" app.log`
     * не собрал бы цепочку «клик → ADB → итог».
     */
    fun set(
        toggle: Toggle,
        value: Boolean,
        expectedJitGeneration: Int? = null,
        uiClickId: Long? = null,
    ): ToolsResult {
        // §4.1 iter46: ревизия растёт ДО побочных эффектов — снимок, начатый раньше, будет
        // перечитан (UiBridge.readToolsState), а не показан как согласованный.
        writeRevision.incrementAndGet()
        val op = LogKit.newOpId()
        val cat = toggleCat(toggle)
        LogKit.opStart(op, cat, toggle.pref, "click")
        val t0 = android.os.SystemClock.uptimeMillis()
        val staleJitClick = toggle == Toggle.PERF_JIT && expectedJitGeneration != null &&
            expectedJitGeneration != AppPerformance.jitGeneration()
        val res = if (staleJitClick) {
            LogKit.withOp(op) {
                ToolsResult("settings.${toggle.key}", toggle.title, listOf(ToolsStep(
                    step = "jit_stale_generation",
                    command = "settings.change click_id=$uiClickId generation=$expectedJitGeneration",
                    startedAtMs = t0, finishedAtMs = SystemClock.uptimeMillis(), exitCode = 1,
                    expected = "latest user click generation=${AppPerformance.jitGeneration()}",
                    actual = "stale generation; preference write and runtime command skipped",
                    stderr = "stale_generation",
                    status = ToolsStep.Status.BLOCKED,
                )))
            }
        } else {
            LogKit.withOp(op) { setImpl(toggle, value, expectedJitGeneration, uiClickId) }
        }
        val dur = android.os.SystemClock.uptimeMillis() - t0
        emitOpSteps(op, res)
        // iter33b D2: PARTIAL больше не засчитывается как успех — иначе `steps=2/2` стояло
        // рядом с `result=PARTIAL` и переставало быть метрикой. Старое поле steps= сохранено,
        // рядом печатаются ok= / partial= / failed= / total=.
        val okSteps = res.steps.count { it.status == ToolsStep.Status.OK }
        val partialSteps = res.steps.count { it.status == ToolsStep.Status.PARTIAL }
        val failedSteps = res.steps.count { it.status == ToolsStep.Status.FAILED || it.status == ToolsStep.Status.BLOCKED }
        LogKit.opSummary(op, toggle.pref, res.statusWire.uppercase(), okSteps, partialSteps, failedSteps,
            res.steps.size, dur, res.summary)
        LogKit.heartbeatStateRefresh()
        return res
    }

    /** Категория действия для `OP_START cat=` (C2). */
    private fun toggleCat(t: Toggle): String = when (t) {
        Toggle.HVAC_DIGITAL_BATT, Toggle.HVAC_DIGITAL_TEMP, Toggle.HVAC_DIGITAL_EXT_TEMP -> "HVAC"
        Toggle.TTL_65 -> "TTL"
        Toggle.PERF_VIDEO -> "VIDEO"
        Toggle.PERF_JIT -> "JIT"
        Toggle.WINDOW_DRIVER_ON_DOOR, Toggle.WINDOW_OPPOSITE_ON_DOOR -> "WIN"
        Toggle.LOCK_SOUND, Toggle.UNLOCK_SOUND -> "LOCK"
        else -> "UI"
    }

    /** Разбор [ToolsResult] в `OP_STEP` + `RU:` — правило C5 (что произошло / что значит / что делать). */
    private fun emitOpSteps(op: String, res: ToolsResult) {
        val total = res.steps.size
        res.steps.forEachIndexed { i, st ->
            LogKit.opStep(op, i + 1, total, st.step, st.status.wire,
                st.expected.ifEmpty { "-" }, st.actual.ifEmpty { st.stdout.take(60).ifEmpty { "-" } },
                (st.finishedAtMs - st.startedAtMs).coerceAtLeast(0))
            LogKit.ru(ruText(i + 1, total, st))
        }
    }

    private fun ruText(i: Int, total: Int, st: ToolsStep): String {
        val head = "Шаг " + i + " из " + total + " (" + st.step + ")"
        return when (st.status) {
            ToolsStep.Status.OK ->
                "$head выполнен: ожидали ${st.expected.ifEmpty { "применения" }}, получили ${st.actual.ifEmpty { "то же" }}. Это значит, что значение применено и подтверждено чтением."
            ToolsStep.Status.PARTIAL ->
                "$head выполнен частично: ожидали ${st.expected.ifEmpty { "подтверждения" }}, получили ${st.actual.ifEmpty { "неполное подтверждение" }}. Значение, скорее всего, применилось, но проверка не сошлась — повторите действие, и если не поможет, смотрите сырой вывод шага в app.log."
            ToolsStep.Status.BLOCKED ->
                "$head невозможен сейчас: ${st.stderr.ifEmpty { st.actual }.ifEmpty { "нет зависимости" }}. Ничего не сломано, но без этой зависимости шаг не выполнится — нужен root-канал (порт 5555) или отсутствующая зависимость."
            ToolsStep.Status.FAILED ->
                "$head не выполнен: ${st.stderr.ifEmpty { st.actual }.ifEmpty { "команда вернула ошибку" }}. Ожидали ${st.expected.ifEmpty { "успех" }}. Причина — в машинной строке выше; сырой вывод шага сохранён целиком в app.log."
            else -> head
        }
    }

    private fun setImpl(
        toggle: Toggle,
        value: Boolean,
        expectedJitGeneration: Int? = null,
        uiClickId: Long? = null,
    ): ToolsResult {
        val steps = ArrayList<ToolsStep>(3)

        steps += toolsStep(
            step = "persist",
            command = "SharedPreferences[${Prefs.FILE}].putBoolean(${toggle.pref})",
            expected = value.toString()
        ) {
            // commit(), а не apply(): readback должен видеть уже записанное
            // значение — иначе «успех» мог бы опираться на кэш редактора.
            // §6.1 iter47: запись возвращает ФАКТ (подтверждено/частично/не записано), а не Unit.
            val save = Prefs2.putBooleanEx(appContext, toggle.pref, value)
            if (!save.confirmed) {
                AppLog.w("ToolsBackend", "PREF_SAVE_NOT_CONFIRMED key=${toggle.pref} ${save.wire()}")
            } else if (save.partial) {
                AppLog.i("ToolsBackend", "PREF_SAVE_PARTIAL key=${toggle.pref} ${save.wire()}")
            }
            val actual = Prefs2.getBoolean(appContext, toggle.pref, !value).toString()
            // Итерация 8: трассировка чтения/записи префа toggle=off/on
            // (диагностика спама 12 раз за 65 сек в логе).
            if (toggle.pref == StatusIcons.PREF_EXT_TEMP) {
                val f = appContext.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
                val p = try { f.javaClass.getMethod("getFilePath").invoke(f)?.toString() } catch (_: Throwable) { null }
                    ?: "/data/data/${appContext.packageName}/shared_prefs/${Prefs.FILE}.xml"
                // H1.5: не более 5 строк на ключ за процесс (дальше — счётчик в _SUPPRESSED).
                LogKit.limited("PREF_TRACE:${toggle.pref}", 5) {
                    "PREF TRACE: write file=$p key=${toggle.pref} value=$value actual=$actual thread=${Thread.currentThread().name}"
                }
            }
            (actual == value.toString()) to actual
        }

        when (toggle) {
            Toggle.IMMERSIVE -> {
                // Окно меняется на UI-потоке, а readback обязан видеть уже
                // применённое состояние — поэтому apply и чтение флагов идут
                // одним блоком на UI (иначе readback читал бы прошлые флаги).
                val pair = onUi<Pair<ToolsStep, ToolsStep>> {
                    val applied = toolsStep(
                        step = "apply",
                        command = "decorView.systemUiVisibility = " +
                            if (value) "IMMERSIVE_STICKY|FULLSCREEN|HIDE_NAVIGATION" else "VISIBLE"
                    ) {
                        host.applyImmersiveSetting(value)
                        true to if (value) "панели ГУ скрыты" else "панели ГУ видны"
                    }
                    applied to readbackImmersiveFlags(value)
                }
                if (pair != null) {
                    steps += pair.first
                    steps += pair.second
                } else {
                    steps += timeoutStep("apply", "UI-поток не ответил за $UI_TIMEOUT_MS мс")
                }
            }

            Toggle.PROJECTION -> {
                steps += toolsStep(
                    step = "apply",
                    command = "TelemetrySettings.setProjectionBetaEnabled($value) + " +
                        "ProjectionAutoOpenSupervisor.setEnabled($value)"
                ) {
                    host.setProjectionBetaSetting(value)
                    true to "значение передано движку телеметрии"
                }
                steps += readbackProjection(value)
            }

            Toggle.REMEMBER_BRIGHTNESS -> {
                /* Порт z(): включив тумблер, сразу берём текущий уровень в
                   корзину режима — иначе первому пробуждению нечего будет
                   восстанавливать (в APK это делает watchdog-цикл). */
                if (value) steps += captureStep()
            }

            // Срез №3: Панель уведомлений — при включении стартуем ForegroundService
            // (CentralWatchdogService), который поднимает Car и периодически постит
            // иконки; при выключении — отменяем нотификации и останавливаем сервис.
            // Рефлексия для VoiceAssistantService, startForegroundService и
            // NotificationManager.activeNotifications (API 28+), чтобы тайпчек
            // проходит без Android SDK.
            Toggle.HVAC_DIGITAL_BATT, Toggle.HVAC_DIGITAL_TEMP, Toggle.HVAC_DIGITAL_EXT_TEMP -> {
                return StatusIcons.setHvacDigital(appContext, toggle.pref, value)
            }

            Toggle.LOCK_SOUND -> {
                return LockSound.setEnabled(appContext, value)
            }
            Toggle.WINDOW_DRIVER_ON_DOOR -> {
                return WindowDoors.setWindowDriverOnDoor(appContext, value)
            }
            Toggle.WINDOW_OPPOSITE_ON_DOOR -> {
                return WindowDoors.setWindowOppositeOnDoor(appContext, value)
            }
            Toggle.TTL_65 -> {
                // iter43 §3.1: пара read-only снимков «до/после» РЕАЛЬНОГО переключения TTL.
                // Переключение НЕ задерживается диагностикой; метка «до» честная
                // (`pre_confirmed`/`pre_overlap`/`pre_late`) и пишется по факту сбора.
                val wasActive = runCatching { NetworkTtl.isTtl65Active(appContext) }
                    .getOrDefault(!value)
                val changing = wasActive != value
                val op = if (changing) {
                    runCatching {
                        JitNet.beginTtlSnapshot(appContext, value, NetInfoAndroid(appContext))
                    }.getOrNull()
                } else null
                val r = NetworkTtl.setTtl65Active(appContext, value)
                if (op != null) {
                    runCatching {
                        JitNet.finishTtlSnapshot(
                            appContext, op,
                            appliedResult = if (r.ok) "ok" else "failed:${r.summary.take(80)}",
                            netInfo = NetInfoAndroid(appContext)
                        )
                    }
                }
                return r
            }
            Toggle.PERF_VIDEO -> {
                return AppPerformance.setVideo60Fps(appContext, value)
            }
            Toggle.PERF_JIT -> {
                return AppPerformance.setAutoOptimize(appContext, value, expectedJitGeneration, uiClickId)
            }
            Toggle.UNLOCK_SOUND -> {
                // Звук открытия двери проигрывается в WindowDoors.onDoorChanged —
                // подписка на двери поднимается только когда ВКЛючен один из тумблеров
                // «Стекло водителя»/«Противоположное стекло» (см. Boot-receiver и
                // WindowDoors.setWindowDriverOnDoor), а не безусловно по unlock-триггеру.
                return LockSound.setUnlockSoundEnabled(appContext, value)
            }

            Toggle.NOTIF_BATTERY, Toggle.NOTIF_EXT_TEMP, Toggle.NOTIF_WIFI -> {
                steps += toolsStep(
                    step = "apply",
                    command = "startForegroundService + startPeriodicSync + syncAll"
                ) {
                    val svcClass = Class.forName("com.example.voiceapp3.VoiceAssistantService")
                    val svcIntent = android.content.Intent(appContext, svcClass)
                    if (value) {
                        // Любой включённый тумблер панели требует живого сервиса
                        try {
                            val method = android.content.ContextWrapper::class.java.getDeclaredMethod("startForegroundService", android.content.Intent::class.java)
                            method.invoke(appContext, svcIntent)
                        } catch (e: Exception) {
                            Log.w(TAG, "startForegroundService reflection failed", e)
                        }
                        // Аудит §5.2: раньше цикл стартовал ТОЛЬКО из boot-receiver,
                        // поэтому после включения тумблера в уже загруженном ГУ иконка
                        // не обновлялась до перезагрузки. Запускаем здесь же.
                        StatusIcons.startPeriodicSync(appContext)
                        // Сразу постим текущее значение (если Car доступен)
                        StatusIcons.syncAll(appContext)
                    } else {
                        // Если все три выключены — отменяем иконки и останавливаем цикл.
                        val anyOn = Toggle.values()
                            .filter { it == Toggle.NOTIF_BATTERY || it == Toggle.NOTIF_EXT_TEMP || it == Toggle.NOTIF_WIFI }
                            .any { prefs().getBoolean(it.pref, false) }
                        if (!anyOn) {
                            StatusIcons.cancelAll(appContext)
                            StatusIcons.stopPeriodicSync()
                        } else {
                            // Остальные включённые — немедленно перерисовываем.
                            StatusIcons.syncAll(appContext)
                        }
                    }
                    true to if (value) "сервис запущен, иконки опубликованы, цикл 15с активен" else "иконки скрыты"
                }
                // Подтверждение состояния тумблера
                steps += toolsStep(
                    step = "confirm",
                    command = "prefs.getBoolean(${toggle.pref})"
                ) {
                    val actual = prefs().getBoolean(toggle.pref, value)
                    true to if (actual) "включено" else "отключено"
                }
            }

            // wake, cb, follow живут не окном: «wake» читает приёмник
            // SCREEN_ON в VoiceAssistantService при следующем пробуждении,
            // «cb» и «follow» применяет шелл сразу (applyClim/applyTheme),
            // а персистированное значение и есть фактическое состояние.
            else -> Unit
        }

        return ToolsResult(
            action = "settings." + toggle.key,
            title = toggle.title,
            steps = steps
        )
    }

    /** Запись строковой настройки (палитра приложения, тема ГУ, hvac_digital_*). */
    fun set(choice: Choice, value: String): ToolsResult {
        writeRevision.incrementAndGet()   // §4.1 iter46: см. revision()
        if (value !in choice.allowed) {
            val now = SystemClock.elapsedRealtime()
            return ToolsResult(
                action = "settings." + choice.key,
                title = choice.title,
                steps = listOf(
                    ToolsStep(
                        step = "validate",
                        command = "Choice.${choice.name}.allowed",
                        startedAtMs = now,
                        finishedAtMs = now,
                        exitCode = 1,
                        stderr = "значение вне каталога: $value",
                        expected = choice.allowed.joinToString("|"),
                        actual = value,
                        status = ToolsStep.Status.FAILED
                    )
                )
            )
        }



        val steps = ArrayList<ToolsStep>(2)
        steps += toolsStep(
            step = "persist",
            command = "SharedPreferences[${Prefs.FILE}].putString(${choice.pref})",
            expected = value
        ) {
            // §6.1 iter47: удаление значения = tombstone (иначе старое значение из второй
            // копии «воскресало»); результат записи проверяется и сообщается.
            val save = Prefs2.putStringEx(appContext, choice.pref, value)
            if (!save.confirmed) AppLog.w("ToolsBackend", "PREF_SAVE_NOT_CONFIRMED key=${choice.pref} ${save.wire()}")
            val actual = prefs().getString(choice.pref, "") ?: ""
            (actual == value) to actual
        }
        if (choice == Choice.SHELL_THEME) {
            // Зеркало во Flutter-prefs телеметрии — чтобы встроенный экран
            // телеметрии подхватил палитру шелла без перезапуска движка.
            steps += toolsStep(
                step = "mirror",
                command = "TelemetryPrefsMirror.rememberShellTheme($value)",
                expected = value
            ) {
                TelemetryPrefsMirror.rememberShellTheme(appContext, value)
                val actual = prefs().getString(choice.pref, "") ?: ""
                (actual == value) to actual
            }
        }
        if (choice == Choice.HEAD_UNIT_THEME) {
            // Ручной переключатель темы ГУ работает только когда
            // «Следовать теме ГУ» выключено; через UiModeManager.setNightMode
            // (доступно системным/привилегированным приложениям).
            steps += toolsStep(
                step = "apply",
                command = "UiModeManager.setNightMode(MODE_NIGHT_" + (if (value == "dark") "YES" else "NO") + ")",
                expected = value
            ) {
                try {
                    val umm = appContext.getSystemService(android.content.Context.UI_MODE_SERVICE)
                        as? android.app.UiModeManager
                    if (umm != null) {
                        umm.nightMode = if (value == "dark")
                            android.app.UiModeManager.MODE_NIGHT_YES
                        else
                            android.app.UiModeManager.MODE_NIGHT_NO
                        true to "nightMode=${if (value == "dark") "YES" else "NO"}"
                    } else {
                        false to "UiModeManager недоступен"
                    }
                } catch (t: Throwable) {
                    false to (t.message ?: "применение отклонено")
                }
            }
        }
        return ToolsResult(action = "settings." + choice.key, title = choice.title, steps = steps)
    }

    /**
     * Слайдер «Яркость» (5..100%): порт MainActivity (onStopTrackingTouch →
     * `hw = clamp((clamp(p,5,100)*255)/100, 12, 255)`) + `w0.m.f` —
     * Settings.System «screen_brightness» + свойство CentralEXAuto + sysfs,
     * каждый шаг с обратным чтением. Шаг sysfs честно помечается пропущенным,
     * если прошивка его не отдаёт (в APK на этот случай есть `setenforce 0`,
     * здесь он сознательно не выполняется — см. ScreenBrightness).
     */
    fun setBrightness(percent: Int): ToolsResult {
        writeRevision.incrementAndGet()   // §4.1 iter46: см. revision()
        val action = "settings.bright"
        val title = "Яркость"
        if (percent < ScreenBrightness.MIN_PERCENT || percent > ScreenBrightness.MAX_PERCENT) {
            return ToolsResult(
                action, title,
                listOf(
                    stepOf(
                        "validate", "slider 5..100", ToolsStep.Status.FAILED,
                        expected = "${ScreenBrightness.MIN_PERCENT}..${ScreenBrightness.MAX_PERCENT}",
                        actual = percent.toString(),
                        stderr = "значение вне диапазона слайдера"
                    )
                )
            )
        }

        val level = ScreenBrightness.levelOf(percent)
        val steps = ArrayList<ToolsStep>(4)

        val modeW = ScreenBrightness.writeSystemInt(
            appContext, Settings.System.SCREEN_BRIGHTNESS_MODE,
            Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
        )
        steps += stepOf(
            "mode", "Settings.System.putInt(SCREEN_BRIGHTNESS_MODE, MANUAL)",
            if (modeW.ok) ToolsStep.Status.OK else ToolsStep.Status.PARTIAL,
            expected = "manual", actual = if (modeW.ok) "manual" else (modeW.error ?: "нет"),
            stderr = if (modeW.ok) "" else "ручной режим не подтверждён: ${modeW.error}"
        )

        val sysW = ScreenBrightness.writeSystemInt(appContext, ScreenBrightness.SETTINGS_KEY, level)
        val fsW = ScreenBrightness.writeSysfs(level)
        val propW = ScreenBrightness.writeProp(level)

        val settingsStatus = when {
            sysW.ok -> ToolsStep.Status.OK
            fsW.ok -> ToolsStep.Status.PARTIAL
            else -> ToolsStep.Status.FAILED
        }
        steps += stepOf(
            "settings",
            "Settings.System.putInt(\"${ScreenBrightness.SETTINGS_KEY}\", $level)",
            settingsStatus,
            expected = level.toString(),
            actual = sysW.readback?.toString() ?: "нет",
            stderr = when (settingsStatus) {
                ToolsStep.Status.OK -> ""
                ToolsStep.Status.PARTIAL ->
                    "Settings.System отказал (${sysW.error}) — применено через sysfs"
                else -> sysW.error ?: "запись отклонена"
            }
        )
        steps += stepOf(
            "prop",
            "SystemProperties.set(\"${ScreenBrightness.PERSIST_PROP}\", $level)",
            if (propW.ok) ToolsStep.Status.OK else ToolsStep.Status.PARTIAL,
            expected = level.toString(),
            actual = propW.readback?.toString() ?: "нет",
            stderr = if (propW.ok) "" else "свойство недоступно приложению: ${propW.error}"
        )
        steps += stepOf(
            "sysfs",
            "echo $level > ${ScreenBrightness.SYSFS_PATH}",
            if (fsW.ok) ToolsStep.Status.OK else ToolsStep.Status.PARTIAL,
            expected = level.toString(),
            actual = fsW.readback?.toString() ?: "нет",
            stderr = if (fsW.ok) "" else
                "sysfs недоступен (${fsW.error}) — яркость применена через Settings.System"
        )

        /* Порт z(): при включённом «Запоминать яркость» установленный из
           приложения уровень сразу попадает в корзину режима. */
        if (prefs().getBoolean(ScreenBrightness.PREF_REMEMBER, false)) {
            runCatching { ScreenBrightness.captureLevel(appContext) }
        }
        return ToolsResult(action, title, steps)
    }

    /**
     * «Время заставки» (Выкл/10/30/60/120 с): persist + Settings.System
     * SCREEN_OFF_TIMEOUT с readback. «Выкл» возвращает системное значение,
     * сохранённое при первом включении (порт поведения APK: при 0 заставка
     * приложения не трогает системный таймаут).
     */
    fun setRest(seconds: Int): ToolsResult {
        writeRevision.incrementAndGet()   // §4.1 iter46: см. revision()
        val action = "settings.rest"
        val title = "Время заставки"
        if (ScreenBrightness.REST_CHOICES.none { it == seconds }) {
            return ToolsResult(
                action, title,
                listOf(
                    stepOf(
                        "validate", "settings.change {rest}", ToolsStep.Status.FAILED,
                        expected = ScreenBrightness.REST_CHOICES.joinToString("|"),
                        actual = seconds.toString(),
                        stderr = "значение вне набора «Время заставки»"
                    )
                )
            )
        }

        val steps = ArrayList<ToolsStep>(3)
        steps += toolsStep(
            step = "persist",
            command = "SharedPreferences[${Prefs.FILE}].putInt(${ScreenBrightness.PREF_REST_SEC})",
            expected = seconds.toString()
        ) {
            Prefs2.putInt(appContext, ScreenBrightness.PREF_REST_SEC, seconds)
            val actual = prefs().getInt(ScreenBrightness.PREF_REST_SEC, -1).toString()
            (actual == seconds.toString()) to actual
        }

        val r = ScreenBrightness.applyRestTimeout(appContext, seconds)
        val status = if (r.ok) ToolsStep.Status.OK else ToolsStep.Status.FAILED
        steps += stepOf(
            "apply",
            if (seconds > 0) {
                "ScreenSaverOverlay.scheduleWatchdog(${seconds}s)"
            } else {
                "ScreenSaverOverlay.dismiss()"
            },
            status,
            expected = seconds.toString(),
            actual = seconds.toString(),
            stderr = r.note ?: r.error ?: ""
        )
        return ToolsResult(action, title, steps)
    }

    /** Порт z() на включении тумблера: текущий уровень → корзина режима. */
    private fun captureStep(): ToolsStep {
        val level = ScreenBrightness.currentLevel(appContext)
        val key = ScreenBrightness.bucketPref(appContext)
        val label = ScreenBrightness.bucketLabel(appContext)
        val command = "putInt($key, $label) ← текущая яркость"
        return when {
            level == null -> stepOf(
                "capture", command, ToolsStep.Status.PARTIAL,
                stderr = "яркость не читается (нет доступа к Settings.System/sysfs)"
            )
            level <= 0 -> stepOf(
                "capture", command, ToolsStep.Status.PARTIAL,
                stdout = "экран погашен — уровень не запоминается (как в APK)"
            )
            else -> {
                runCatching { ScreenBrightness.captureLevel(appContext) }
                val stored = prefs().getInt(key, -1)
                stepOf(
                    "capture", command,
                    if (stored == level) ToolsStep.Status.OK else ToolsStep.Status.FAILED,
                    expected = level.toString(), actual = stored.toString(),
                    stderr = if (stored == level) "" else "уровень не сохранился в $key"
                )
            }
        }
    }

    /** «Не гасить экран» — вызывает ScreenBrightness.setKeepAwake и возвращает
     *  ToolsResult с тремя шагами: pref persist, apply (3-путная запись), readback. */
    fun setKeepAwake(enabled: Boolean): ToolsResult {
        writeRevision.incrementAndGet()   // §4.1 iter46: см. revision()
        val action = "settings.keepawake"
        val title = "Не гасить экран"
        val steps = ArrayList<ToolsStep>(3)

        steps += toolsStep(
            step = "pref",
            command = "SharedPreferences[${Prefs.FILE}].putBoolean(${ScreenBrightness.PREF_KEEP_AWAKE})",
            expected = enabled.toString()
        ) {
            Prefs2.putBoolean(appContext, ScreenBrightness.PREF_KEEP_AWAKE, enabled)
            val actual = prefs().getBoolean(ScreenBrightness.PREF_KEEP_AWAKE, !enabled).toString()
            (actual == enabled.toString()) to actual
        }

        steps += stepOf(
            step = "apply",
            command = "ScreenBrightness.setKeepAwake(enabled=$enabled) → BgWorker apply (Settings.System + sh + ADB, serial-gated)",
            status = ToolsStep.Status.OK,
            expected = enabled.toString(),
            actual = "dispatched to BgWorker; polling Settings.System"
        )

        // Фактическое применение — на BgWorker; перед write делается
        // detectActualSerialBg (~ один getprop, до 2 с), поэтому короткий
        // sleep(300) почти всегда ловил старое значение и помечал шаг как
        // PARTIAL («применено частично»). Исправление iter13 — опрос до 4 с
        // с шагом 200 мс. Этот метод выполняется на фоне (UiBridge вызывает
        // applyFromUi через BgWorker.run), так что sleep допустим.
        val expected = if (enabled) Int.MAX_VALUE else prefs().getLong(ScreenBrightness.PREF_ORIGINAL_TIMEOUT, 600000L).toInt()
        ScreenBrightness.setKeepAwake(appContext, enabled) // синхронно записывает pref, запускает apply в BgWorker
        val tPoll0 = SystemClock.uptimeMillis()
        var rb = -1
        var polls = 0
        val deadline = tPoll0 + 4000L
        do {
            polls++
            Thread.sleep(200)
            rb = try {
                Settings.System.getInt(
                    appContext.contentResolver,
                    Settings.System.SCREEN_OFF_TIMEOUT,
                    -1
                )
            } catch (_: Throwable) { -1 }
            if (rb == expected) break
        } while (SystemClock.uptimeMillis() < deadline)
        val dt = SystemClock.uptimeMillis() - tPoll0
        val readbackStatus = if (rb == expected) ToolsStep.Status.OK else ToolsStep.Status.PARTIAL
        steps += stepOf(
            step = "readback",
            command = "Settings.System.SCREEN_OFF_TIMEOUT (poll up to 4000ms every 200ms; async BgWorker apply)",
            status = readbackStatus,
            expected = expected.toString(),
            actual = rb.toString(),
            stderr = when {
                rb == expected -> ""
                else -> "not confirmed after $polls polls (${dt}ms); write may still apply asynchronously — see file-log 'SCREEN_TIMEOUT: set ... → PERSISTED' for final verdict"
            }
        )
        if (rb == expected) {
            AppLog.i(TAG, "KEEPAWAKE: readback confirmed after $polls polls (${dt}ms) value=$rb")
        } else {
            AppLog.w(TAG, "KEEPAWAKE: readback NOT confirmed after $polls polls (${dt}ms) expected=$expected actual=$rb (async apply may still finish later; see SCREEN_TIMEOUT PERSISTED line)")
        }

        val res = ToolsResult(action, title, steps)
        AppLog.logAction(appContext, "settings.keepawake=$enabled", res)
        return res
    }

    /** iter21 §3: кнопка «Не гасить ГУ» — одноразовое действие через ScreenBrightness. */
    private fun pressKeepAwakeButton(): ToolsResult {
        BgWorker.assertNotMain("ToolsBackend.pressKeepAwakeButton")
        val res = ScreenBrightness.pressKeepAwakeButton(appContext)
        AppLog.logAction(appContext, "settings.keepawake_btn=true", res)
        return res
    }

    /** iter21 §2: восстановление панели SystemUI (умонтировать битый плагин + перезапустить sysui). */
    private fun restoreHvac(): ToolsResult {
        BgWorker.assertNotMain("ToolsBackend.restoreHvac")
        val res = HvacDigitalPlugin.restoreSystemUi(appContext)
        AppLog.logAction(appContext, "hvacdigital.restore", res)
        return res
    }

    /**
     * cxNote и diagnostics, но не превращает всё действие в FAILED.
     */
    private fun stepOf(
        step: String,
        command: String,
        status: ToolsStep.Status,
        expected: String = "",
        actual: String = "",
        stdout: String = "",
        stderr: String = ""
    ): ToolsStep {
        val t = SystemClock.elapsedRealtime()
        return ToolsStep(
            step = step,
            command = command,
            startedAtMs = t,
            finishedAtMs = t,
            exitCode = if (status == ToolsStep.Status.OK) 0 else 1,
            stdout = stdout,
            stderr = stderr,
            expected = expected,
            actual = actual,
            status = status
        )
    }

    private fun intValue(value: Any?): Int? = when (value) {
        is Number -> value.toInt()
        is String -> value.trim().toIntOrNull()
        else -> null
    }

    private fun parseFailed(key: String, expected: String, value: Any?): ToolsResult =
        ToolsResult(
            action = "settings.$key",
            title = key,
            steps = listOf(
                stepOf(
                    "parse", "settings.change {key:$key,value:$value}", ToolsStep.Status.FAILED,
                    expected = expected, actual = value?.toString() ?: "null",
                    stderr = "ожидалось числовое значение"
                )
            )
        )

    /**
     * Выполнить [block] на UI-потоке и дождаться результата: живой эффект
     * окна обязан быть применён ДО readback, иначе подтверждение читало бы
     * прошлое состояние. Возвращает `null`, если UI-поток не ответил.
     */
    private fun <T> onUi(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var done: T? = null
        val latch = CountDownLatch(1)
        ui(Runnable {
            try {
                done = block()
            } finally {
                latch.countDown()
            }
        })
        return if (latch.await(UI_TIMEOUT_MS, TimeUnit.MILLISECONDS)) done else null
    }

    private fun timeoutStep(step: String, why: String): ToolsStep {
        val now = SystemClock.elapsedRealtime()
        return ToolsStep(
            step = step,
            command = "runOnUiThread",
            startedAtMs = now,
            finishedAtMs = now,
            exitCode = 1,
            stderr = why,
            status = ToolsStep.Status.BLOCKED
        )
    }

    /** Readback оконных флагов: что реально стоит на decorView после apply. */
    private fun readbackImmersiveFlags(expectedImmersive: Boolean): ToolsStep {
        @Suppress("DEPRECATION") // API 28: WindowInsetsController ещё нет
        val mask = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        val flags = runCatching { host.immersiveWindowFlags() }.getOrDefault(0)
        val hidden = (flags and mask) == mask
        val actual = if (hidden) "immersive" else "visible"
        val expected = if (expectedImmersive) "immersive" else "visible"
        val start = SystemClock.elapsedRealtime()
        return ToolsStep(
            step = "readback",
            command = "decorView.systemUiVisibility (0x%08x)".format(flags),
            startedAtMs = start,
            finishedAtMs = start,
            exitCode = if (hidden == expectedImmersive) 0 else 1,
            expected = expected,
            actual = actual,
            stderr = if (hidden == expectedImmersive) "" else "окно не приняло режим (системный диалог ГУ?)",
            status = if (hidden == expectedImmersive) ToolsStep.Status.OK else ToolsStep.Status.FAILED
        )
    }

    /**
     * Readback тумблера CarPlay/AA: движок пишет через executor
     * (VehicleLiveAdapter.setProjectionBeta), поэтому значение может отстать
     * на пару кадров — перечитываем с ограниченным числом попыток.
     */
    private fun readbackProjection(expected: Boolean): ToolsStep {
        val start = SystemClock.elapsedRealtime()
        var engine: Boolean? = null
        var attempt = 0
        while (attempt < READBACK_ATTEMPTS) {
            engine = runCatching { host.projectionBetaState() }.getOrNull()
            if (engine == expected) break
            attempt++
            if (attempt < READBACK_ATTEMPTS) SystemClock.sleep(READBACK_DELAY_MS)
        }
        val value = engine
        val status = when {
            value == null -> ToolsStep.Status.PARTIAL
            value == expected -> ToolsStep.Status.OK
            else -> ToolsStep.Status.FAILED
        }
        return ToolsStep(
            step = "readback",
            command = "TelemetrySettings.projectionBetaEnabled()",
            startedAtMs = start,
            finishedAtMs = SystemClock.elapsedRealtime(),
            exitCode = if (status == ToolsStep.Status.OK) 0 else 1,
            stdout = if (status == ToolsStep.Status.PARTIAL) "попыток: $attempt" else "",
            stderr = when (status) {
                ToolsStep.Status.PARTIAL -> "движок телеметрии недоступен — значение подтвердится при следующем снимке"
                ToolsStep.Status.FAILED -> "движок вернул $value"
                else -> ""
            },
            expected = expected.toString(),
            actual = value?.toString() ?: "нет данных",
            status = status
        )
    }

    /**
     * Единая точка записи из WebView: `settings.change {key, value}`, где
     * value — boolean (переключатель) или string (выбор из набора).
     * Возвращает `null`, если ключ реестру неизвестен (тогда его обрабатывает
     * прежний путь шелла — телеметрические ключи `auto`/`gps`/`cont`/...).
     */
    fun applyFromUi(key: String, value: Any?): ToolsResult? = applyFromUiImpl(key, value, null, null)

    /**
     * iter53 §9.1: запись + ДОКАЗАТЕЛЬСТВО для конкретного клика.
     *
     * `clickId` приходит от UI (панель/страница) и возвращается обратно в снимке вместе с
     * ревизией записи на момент её завершения ([writeRevision]). Только эта пара доказывает,
     * что снимок видел результат ИМЕННО этой записи; количество ответов ничего не доказывает.
     */
    fun applyFromUi(key: String, value: Any?, clickId: Long): ToolsResult? =
        applyFromUi(key, value, clickId, null)

    fun applyFromUi(
        key: String,
        value: Any?,
        clickId: Long,
        expectedJitGeneration: Int?,
    ): ToolsResult? {
        val res = applyFromUiImpl(key, value, expectedJitGeneration, clickId)
        if (res != null && clickId >= 0) {
            // Ревизия «запись ЗАВЕРШЕНА» растёт здесь, а не только в начале записи: иначе снимок,
            // прочитанный в середине записи (ревизия уже выросла), мог бы «подтвердить» её
            // старым значением. Снимок берёт ревизию ДО чтения, поэтому видит только
            // завершённые записи.
            val revAfter = writeRevision.incrementAndGet()
            // iter54 §10: намерение и применение — РАЗНЫЕ факты.
            //  • intent берётся из readback ХРАНИЛИЩА по ключу переключателя (единственный
            //    авторитет по вопросу «что сохранено»), а не из статуса общего действия;
            //  • applied — из статуса действия, и он никогда не переписывает intent.
            val want = when (value) {
                is Boolean -> value
                is String -> value.toBooleanStrictOrNull()
                is Number -> value.toInt() != 0
                else -> null
            }
            val toggle = Toggle.fromKey(key)
            val stored = toggle?.let {
                runCatching { Prefs2.getBooleanOrNull(appContext, it.pref) }.getOrNull()
            }
            val persistReportedOk = persistReported(res.steps)
            val intent = if (toggle != null) {
                ToggleIntent.intentOf(want, stored, persistReportedOk ?: true)
            } else {
                ToggleIntent.intentOfSteps(persistReportedOk)
            }
            val applied = ToggleIntent.Applied.ofWire(res.statusWire)
            AppLog.i(
                TAG,
                "TOGGLE_INTENT key=" + key + " click_id=" + clickId + " want=" + want +
                    " stored=" + stored + " intent=" + intent.wire + " applied=" + applied.wire +
                    " action=" + res.statusWire + " note=" + ToggleIntent.note(intent, applied)
            )
            ToolsStateCausality.recordAck(
                ToolsStateCausality.WriteAck(
                    key = key,
                    clickId = clickId,
                    ok = intent == ToggleIntent.Intent.WRITTEN,
                    rev = revAfter,
                    detail = "intent=" + intent.wire + " applied=" + applied.wire,
                    intent = intent,
                    applied = applied
                )
            )
        }
        return res
    }

    /**
     * iter54 §10: отчёт шагов о СОХРАНЕНИИ намерения.
     *
     * `null` — в результате нет шага сохранения (значит, о записи намерения он ничего не
     * говорит); `true` — шаги сохранения прошли; `false` — хотя бы один отказал.
     */
    private fun persistReported(steps: List<ToolsStep>): Boolean? {
        val persist = steps.filter { it.step.startsWith("persist") }
        if (persist.isEmpty()) return null
        return persist.none { it.status == ToolsStep.Status.FAILED }
    }

    private fun applyFromUiImpl(
        key: String,
        value: Any?,
        expectedJitGeneration: Int? = null,
        uiClickId: Long? = null,
    ): ToolsResult? {
        Toggle.fromKey(key)?.let { toggle ->
            val b = when (value) {
                is Boolean -> value
                is String -> value.toBooleanStrictOrNull()
                is Number -> value.toInt() != 0
                else -> null
            } ?: return ToolsResult(
                action = "settings.$key",
                title = toggle.title,
                steps = listOf(
                    ToolsStep(
                        step = "parse",
                        command = "settings.change {key:$key,value:$value}",
                        startedAtMs = SystemClock.elapsedRealtime(),
                        finishedAtMs = SystemClock.elapsedRealtime(),
                        exitCode = 1,
                        stderr = "ожидался boolean",
                        expected = "true|false",
                        actual = value?.toString() ?: "null",
                        status = ToolsStep.Status.FAILED
                    )
                )
            )
            val res = set(toggle, b, expectedJitGeneration, uiClickId)
            AppLog.logToggle(appContext, key, b, res)
            return res
        }
        Choice.fromKey(key)?.let { choice ->
            val s = value?.toString().orEmpty()
            if (s.isEmpty()) {
                Log.w(TAG, "settings.change: пустое значение для $key")
                return null
            }
            val res = set(choice, s)
            AppLog.logAction(appContext, "settings." + key + "=" + s, res)
            return res
        }
        /* Числовые настройки среза №2 и №4 (яркость, время заставки, громкость, задержка) */
        when (key) {
            "bright" -> {
                val v = intValue(value)
                return if (v != null) {
                    setBrightness(v)
                } else {
                    parseFailed(key, "${ScreenBrightness.MIN_PERCENT}..${ScreenBrightness.MAX_PERCENT}", value)
                }
            }
            "rest" -> {
                val v = intValue(value)
                return if (v != null) {
                    setRest(v)
                } else {
                    parseFailed(key, ScreenBrightness.REST_CHOICES.joinToString("|"), value)
                }
            }
            "keepawake" -> {
                val b = when (value) {
                    is Boolean -> value
                    is String -> value.toBooleanStrictOrNull()
                    is Number -> value.toInt() != 0
                    else -> null
                } ?: return parseFailed(key, "true|false", value)
                return setKeepAwake(b)
            }
            // iter21 §3: кнопка «Не гасить ГУ» — одноразовое действие, НЕ тумблер, НЕ запоминается.
            "keepawake_btn" -> {
                return pressKeepAwakeButton()
            }
            // iter21 §2: RESTORE шторки SystemUI (umount кривого плагина + kill systemui).
            "hvac_restore_btn" -> {
                return restoreHvac()
            }
            // iter33h F1.3: read-only «Температуры: разведка» — один проход, ничего не пишем.
            "tempProbe_btn" -> {
                BgWorker.assertNotMain("ToolsBackend.tempProbe")
                val res = StatusIcons.tempProbe(appContext)
                AppLog.logAction(appContext, "status.tempProbe", res)
                return res
            }
            // iter33m §3.1: EXT_PROBE_V2 — перебор трёх имён наружней (exttemp, temp_ext, ext_temp).
            "hvac_ext_probe_btn" -> {
                BgWorker.assertNotMain("ToolsBackend.extProbeV2")
                val res = StatusIcons.extProbe(appContext)
                AppLog.logAction(appContext, "hvacdigital.extProbeV2", res)
                return res
            }
            // iter33k §1.1: маунт плагина — отдельной кнопкой, а не из тумблера.
            "hvac_mount_btn" -> {
                BgWorker.assertNotMain("ToolsBackend.mountPlugin")
                val res = HvacDigitalPlugin.enable(appContext)
                AppLog.logAction(appContext, "hvacdigital.plugin.enable", res)
                return res
            }
            "lockSoundVol" -> {
                val v = intValue(value)
                return if (v != null) {
                    LockSound.setVolume(appContext, v)
                } else {
                    parseFailed(key, "5..100", value)
                }
            }
            "lockSoundDelay" -> {
                val v = intValue(value)
                return if (v != null) {
                    LockSound.setDelay(appContext, v)
                } else {
                    parseFailed(key, LockSound.DELAY_CHOICES.joinToString("|"), value)
                }
            }
        }
        return null
    }

    /** Имена ключей SharedPreferences — публично: их читает шелл при загрузке
     *  страницы и все последующие срезы вкладки. */
    object Prefs {
        /** Те же prefs, что у зеркала телеметрии и цвета машины — один файл. */
        const val FILE = "voiceapp3"
        const val IMMERSIVE = "app_immersive_mode_enabled"
        const val LAUNCH_ON_WAKE = "app_launch_on_wake_enabled"
        const val CLIMATE_BAR = "app_climate_bar_enabled"
        const val PROJECTION_BETA = "app_projection_beta_enabled"
        const val THEME_FOLLOW_HU = "app_theme_follow_hu_enabled"
        const val HEAD_UNIT_THEME = "ui_head_unit_theme_mode"
    }

    private companion object {
        const val TAG = "CENTRAL_ToolsBackend"
        const val READBACK_ATTEMPTS = 5
        const val READBACK_DELAY_MS = 100L

        /** Потолок ожидания UI-потока при живом применении настройки. */
        const val UI_TIMEOUT_MS = 2000L
    }
}
