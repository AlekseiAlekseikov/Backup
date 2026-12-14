package com.example.voiceapp3.tools

import com.example.voiceapp3.tools.Prefs2

import android.content.BroadcastReceiver
import android.content.Context
import java.io.File
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import android.util.Log

/**
 * Сеть — фиксация TTL=65 (IPv4 TTL / IPv6 HL) в mangle/POSTROUTING.
 *
 * P4 (по логу):
 *  - `-w 5` у ВСЕХ вызовов iptables/ip6tables (ожидание xtables lock).
 *  - VERIFY через `iptables -C` (а не по флагу наличия строки).
 *  - Счётчики пакетов до/после (iptables -t mangle -L POSTROUTING -v -n)
 *    + попытка косвенно измерить фактический TTL (ping -t 65 -c 1 1.1.1.1).
 *  - Автоматическое выключение тумблера при провале (toggle-off).
 *  - bootRestore с VERIFY (лог, а не слепой re-apply).
 *  - NetworkStateReceiver (CONNECTIVITY_ACTION / ConnectivityManager.NetworkCallback)
 *    пере-применяет правило при поднятии wlan0.
 *
 * P8: VERIFY-строка после каждой операции; при маркерах ошибок
 * (xtables lock / Permission denied / ERR_ROOT_CHANNEL_UNAVAILABLE) — FAILED.
 */
object NetworkTtl {
    private const val TAG = "CENTRAL_NetworkTtl"
    private const val PREFS_NAME = "voiceapp3"

    // P-фикс: один BroadcastReceiver на процесс — иначе registerReceiver
    // вызывается на каждом onStartCommand и в логе дубли "network receiver registered" x6.
    @Volatile private var networkReceiver: BroadcastReceiver? = null

    /** §5 iter45: СОХРАНЁННОЕ НАМЕРЕНИЕ владельца. Только пользователь меняет его. */
    /** iter61 §4.1: durable-поколение на устройстве; старые скрипты читают его и отступают. */
    /**
     * iter62 §A2.4: файл поколения лежит в `filesDir` приложения — он переживает обновление и не
     * чистится как `/data/local/tmp`. Значение ниже остаётся только как запасной путь для стенда.
     */
    const val GEN_SLOT_FILE_FALLBACK = "/data/local/tmp/voiceapp3_ttl_gen"

    const val PREF_TTL_65_ACTIVE = "ttl_65_ativo"

    /**
     * §5 iter45: ФАКТИЧЕСКОЕ применение правил — отдельно от намерения.
     *
     * Раньше одно и то же значение означало и «владелец хочет», и «правило стоит»: при
     * `no_uplink`, отсутствии root, ошибке iptables код писал `ttl_65_ativo=false`, и тумблер
     * сам выключался. Владелец видел «TTL постоянно отключается». Теперь:
     *   `applied` — правило подтверждено VERIFY;
     *   `pending` — намерение ON, применения ЕЩЁ НЕТ (сеть/root/канал недоступны) — повтор
     *               произойдёт по сетевому событию, ограниченно и идемпотентно;
     *   `off`     — правил нет (выключено владельцем или подтверждённо снято).
     */
    const val PREF_TTL_65_APPLIED = "ttl_65_applied"
    /** Причина `pending` — для подписи в интерфейсе (не для изменения намерения). */
    const val PREF_TTL_65_PENDING_REASON = "ttl_65_pending_reason"
    /** Время последней подтверждённой попытки применения (wall clock, мс). */
    const val PREF_TTL_65_APPLIED_AT = "ttl_65_applied_at"
    /** §5.3 iter46: загрузка Android, в которой факт подтверждён (BOOT_COUNT). */
    const val PREF_TTL_65_APPLIED_BOOT = "ttl_65_applied_boot"

    /**
     * §5 iter45: поколение намерения. Пользовательский клик увеличивает его; результат старой
     * попытки, посчитанный до клика, не имеет права ни включить, ни выключить правило.
     */
    private val intentGen = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * §5.1/§5.2 iter46: политика «применять по последнему сохранённому намерению».
     * Реализация — чистый класс [TtlReconcile] (покрыт JVM-тестами), здесь только вызовы.
     */

    /** Желание владельца (не меняется автоматикой). */
    fun desired(context: Context): Boolean = isTtl65Active(context)

    /** Счётчик загрузок Android — «факт из прошлой загрузки» больше не выдаётся за текущий. */
    private fun bootCount(context: Context): Int = runCatching {
        android.provider.Settings.Global.getInt(
            context.applicationContext.contentResolver,
            android.provider.Settings.Global.BOOT_COUNT, -1
        )
    }.getOrDefault(-1)

    /**
     * Подтверждено ли применение (`pending` ≠ выключено).
     *
     * §5.3 iter46: факт привязан к загрузке и к проверке. Если правило было подтверждено в
     * ПРОШЛОЙ загрузке (или boot нельзя прочитать), «применено» не заявляется: возвращается
     * `pending` — «состояние не проверено в текущей загрузке», даже если значение на диске
     * осталось `applied`. Ложное «применено и подтверждено» по прошлому сеансу исключено.
     */
    fun appliedState(context: Context): String {
        val raw = Prefs2.getString(context, PREF_TTL_65_APPLIED,
            if (isTtl65Active(context)) "pending" else "off") ?: "off"
        if (raw != "applied") return raw
        val stored = Prefs2.getLong(context, PREF_TTL_65_APPLIED_BOOT, -1L)
        val now = bootCount(context).toLong()
        if (stored < 0L || now < 0L || stored != now) return "pending"
        // §4.2 п.4 iter47: факт принадлежит ПОКОЛЕНИЮ намерения. Если намерение успели
        // изменить (новый клик), старый «applied» относится к другому желанию — не заявляем.
        val factGen = Prefs2.getLong(context, PREF_TTL_65_APPLIED_GEN, -1L)
        val nowGen = Prefs2.getLong(context, PREF_TTL_65_INTENT_GEN, 0L)
        if (factGen >= 0L && nowGen > 0L && factGen != nowGen) return "pending"
        return raw
    }

    fun pendingReason(context: Context): String =
        Prefs2.getString(context, PREF_TTL_65_PENDING_REASON, "") ?: ""

    private const val IPT  = "iptables"
    private const val IPT6 = "ip6tables"
    private const val W    = "-w 5"  // ждём xtables lock до 5 секунд

    /**
 * iter17: строим shell-скрипт с РЕАЛЬНЫМ замером TTL на проводе.
 * Ключевые требования iter17 §6a:
 *  — НИКОГДА не печатать "65" из константы; правило читается ИЗ iptables -S (`ttl-set 65`).
 *  — iter33k §3: провод (tcpdump) в этой итерации не снимается; подтверждение — счётчики правил.
 *  — Формат TTL_CHECK: real=UNKNOWN expected=65 … method=counters → SCOPED_OK|OFF_OK|CHECK_OWNER
 *    или real=UNKNOWN method=none reason=... → UNVERIFIED
 *  — iptables -C НЕ ВСЕГДА поддерживает TTL target (на некоторых ядрах выдаёт "No chain/target/match")
 *    → используем grep -c по iptables -S как надёжный fallback.
 *  — Замер ДО и ПОСЛЕ ping для счётчиков: TTL_COUNTERS: before=... after=... delta=...
 *  — IPv6: счётчик правил `hl-set 65` в ip6tables (mangle/POSTROUTING), только со скоупом.
 *  — Замер производится на iface текущего дефолтного маршрута.
 */
/**
 * iter54 §6.1: скрипт строится с УНИКАЛЬНЫМ именем своей цепи и токеном установки.
 *
 * Реестр ([TtlOwnership]) — единственный источник идентичности. Если он неизвестен
 * (конфликт копий / ошибка чтения / неудачная запись), таблица НЕ изменяется: скрипт получает
 * `ENABLE=2` и печатает `TTL_TRY action=skip_all reason=registry_unknown`. Создавать «на всякий
 * случай» новую цепь при неизвестном реестре нельзя — иначе каждое неудачное чтение плодило бы
 * цепь, а прежняя оставалась бы висеть неуправляемой.
 */
private fun buildScript(enable: Boolean, reg: TtlOwnership.Registry?,
                            slotGen: Long = -1L,
                            slotFile: String = GEN_SLOT_FILE_FALLBACK): String {
    val guardFile = if (slotGen >= 0) slotFile else ""
    val guardGen = if (slotGen >= 0) slotGen.toString() else ""
    val known = reg != null && reg.state == TtlOwnership.RegistryState.PRESENT && reg.chain != null
    if (!known) {
        return TtlScript.build(
            enable = enable,
            gen = "unknown",
            ownChain = TtlScript.OUR_CHAIN,
            legacyChain = TtlOwnership.LEGACY_CHAIN,
            registryUnknown = true,
            guardGen = guardGen,
            genFile = guardFile
        )
    }
    return TtlScript.build(
        enable = enable,
        gen = reg!!.token!!,
        ownChain = reg.chain!!,
        legacyChain = TtlOwnership.LEGACY_CHAIN,
        guardGen = guardGen,
        genFile = guardFile
    )
}


    /**
     * §4.6 iter47: намерение читается ТОЛЬКО через согласование копий (`Prefs2.readBoolean`),
     * а не напрямую из CPS — иначе дефект §6 «старое true из второй копии» возвращался бы в
     * production-путь TTL. Конфликт равных ревизий = «неизвестно» → OFF не выдумываем, но и
     * ON не подтверждаем: `false` здесь означает лишь «достоверного ON нет».
     */
    fun isTtl65Active(context: Context): Boolean =
        when (val r = Prefs2.readBoolean(context, PREF_TTL_65_ACTIVE)) {
            is Toggles45.Resolved.Value -> r.v
            Toggles45.Resolved.Deleted -> false
            Toggles45.Resolved.Conflict -> {
                AppLog.w(TAG, "TTL_ACTIVE_CONFLICT key=$PREF_TTL_65_ACTIVE " +
                    "(CPS и DPS имеют равные ревизии с разными значениями: применяем как «не ON», " +
                    "ничего не перезаписывая автоматически)")
                false
            }
            Toggles45.Resolved.Unknown -> false
        }

    /** Парсит echo-style `KEY=value` строки из вывода. */
    private fun parseKv(output: String): Map<String, String> =
        output.lineSequence().mapNotNull { line ->
            val eq = line.indexOf('=')
            if (eq <= 0 || !line.substringBefore('=').matches(Regex("[A-Z0-9_]+"))) null
            else line.substringBefore('=') to line.substring(eq+1).trim()
        }.toMap()

    /** iter33h G1.5: одна строка результата клика — `TTL_RESULT …` (если скрипт её напечатал). */
    private fun ttlResultLine(out: String): String =
        out.lineSequence().firstOrNull { it.startsWith("TTL_RESULT ") }?.trim().orEmpty()

    /**
     * iter48 §Ж: разбор вывода ВЫНЕСЕН в чистый [TtlVerify] — он покрыт JVM-тестами
     * (`Iter48Test`), в отличие от этого объекта, который тянет Android-зависимости.
     * Здесь остаётся только отображение вердикта на `ToolsStep.Status`.
     */
    /**
     * iter57 §6: результат разбора — ТИПИЗИРОВАННЫЙ, а не `Pair<status, String>`. `Pair` из двух
     * разнородных значений склеивает «вердикт» и «пояснение» и легко читается наоборот; здесь у
     * полей есть имена, а конструктор один.
     */
    internal data class VerifyResult(
        val status: ToolsStep.Status,
        val detail: String,
        val chain4: String,
        val chain6: String,
        val facts: Map<String, String> = emptyMap()
    )

    private fun parseVerifyResult(expected: Boolean, out: String, registryChain: String? = null): VerifyResult {
        val p = TtlVerify.parse(expected, out, registryChain)
        val status = when (p.verdict) {
            TtlVerify.Verdict.OK -> ToolsStep.Status.OK
            TtlVerify.Verdict.PARTIAL -> ToolsStep.Status.PARTIAL
            TtlVerify.Verdict.FAILED -> ToolsStep.Status.FAILED
            TtlVerify.Verdict.BLOCKED -> ToolsStep.Status.BLOCKED
        }
        return VerifyResult(
            status = status,
            detail = p.detail,
            chain4 = p.facts["chain_v4"] ?: "?",
            chain6 = p.facts["chain_v6"] ?: "?",
            facts = p.facts
        )
    }

    @Volatile private var ttlLastRunAtMs: Long = 0L

    /** iter33o §2.2 — повторы детекта uplink (только для ON), с экспоненциальной паузой. */
    internal const val TTL_UPLINK_RETRIES = 2
    internal const val TTL_UPLINK_RETRY_BASE_MS = 3_000L
    internal const val TTL_UPLINK_RETRY_MAX_MS = 6_000L

    /** Причина отказа TTL именно «нет uplink» — единственный случай, когда повторяем детект. */
    internal fun isNoUplink(output: String): Boolean =
        output.contains("reason=no_uplink") || output.contains("uplink=none")

    /**
     * iter33n-fix1 §3.1 — окно debounce для ПОВТОРНОГО ON: 3 с (было 30 с).
     * §4.2 iter47: клики это окно больше НЕ использует — оно ТЕРЯЛО нажатие. Окно осталось
     * только для сетевого шторма (в receiver), и даже там событие не теряется: оно помечается
     * и добирается одним отложенным проходом.
     */
    internal const val TTL_ON_DEBOUNCE_MS = 3_000L

    // ───────────────────────── §4.2 iter47: единственный путь применения ─────────────────────

    /** Поколение намерения: растёт при каждой ПОДТВЕРЖДЁННОЙ записи намерения. */
    private const val PREF_TTL_65_INTENT_GEN = "ttl_65_intent_gen"

    /** Поколение, к которому относится подтверждённый факт `applied`. */
    private const val PREF_TTL_65_APPLIED_GEN = "ttl_65_applied_gen"

    private val runner: TtlRunner by lazy {
        TtlRunner(
            // iter53 §8.3: РЕАЛЬНОЕ продолжение после исчерпания бюджета проходов.
            // Планировщик внедряется из production (BgWorker), иначе TtlRunner честно пишет
            // `action=pending_no_scheduler`, а ограничение «на следующем поводе» оставалось бы
            // обещанием, которого в стабильной сети может не быть вовсе.
            // Одна отложенная задача на все накопившиеся поводы (coalescing — в TtlRunner).
            transport = object : TtlRunner.Transport {
                override fun apply(want: Boolean): TtlRunner.Outcome = runTransport(want, "runner")
            },
            store = object : TtlRunner.Store {
                override fun desired(): Boolean? = appCtxRef?.let { desiredOrNull(it) }

                override fun intentGen(): Long =
                    appCtxRef?.let { Prefs2.getLongOrNull(it, PREF_TTL_65_INTENT_GEN) } ?: 0L

                override fun beginIntent(want: Boolean): Long {
                    val c = appCtxRef ?: return -1L
                    // §4.2 п.1 + iter49 §5.3: НАМЕРЕНИЕ и его ПОКОЛЕНИЕ — ОДНА транзакция.
                    // Раньше это были две записи (`getLong+1`, затем `putLong`), причём результат
                    // второй не проверялся: «намерение подтверждено» заявлялось при неизвестном
                    // поколении, и факт `applied` мог ссылаться на поколение, которого нет.
                    val tx = Prefs2.putBooleanAndBumpLongEx(c, PREF_TTL_65_ACTIVE, want,
                        PREF_TTL_65_INTENT_GEN)
                    if (!tx.confirmed) {
                        AppLog.w(TAG, "TTL_INTENT_WRITE_FAILED want=$want ${tx.wire()} " +
                            "(намерение+поколение НЕ подтверждены одной транзакцией: «применено» " +
                            "заявлять нельзя)")
                        return -1L
                    }
                    if (tx.save.partial || tx.genSave.partial) {
                        AppLog.i(TAG, "TTL_INTENT_PARTIAL want=$want ${tx.wire()} " +
                            "(записалась только одна копия — вторая будет согласована следующей записью)")
                    }
                    val gen = tx.gen
                    Prefs2.putString(c, PREF_TTL_65_APPLIED,
                        if (want) "pending" else Prefs2.getString(c, PREF_TTL_65_APPLIED, "off") ?: "off")
                    if (want) Prefs2.putString(c, PREF_TTL_65_PENDING_REASON, "applying")
                    return gen
                }

                override fun markApplied(
                    ok: Boolean,
                    want: Boolean,
                    gen: Long,
                    current: Boolean,
                    reason: String
                ) {
                    val c = appCtxRef ?: return
                    // §4.2 п.4: факт принадлежит ПОКОЛЕНИЮ намерения. Результат прохода, во
                    // время которого намерение сменилось, не переименовывается в новый факт.
                    if (!current) {
                        Prefs2.putString(c, PREF_TTL_65_APPLIED, "pending")
                        Prefs2.putString(c, PREF_TTL_65_PENDING_REASON, "superseded")
                        AppLog.i(TAG, "TTL_APPLIED_PENDING gen=$gen reason=superseded " +
                            "(намерение сменилось во время прохода: результат относится к старому " +
                            "желанию и фактом нового не становится)")
                        return
                    }
                    markAppliedInternal(c, ok, reason, gen)
                }

                override fun conflict(): Boolean =
                    appCtxRef?.let {
                        Prefs2.readBoolean(it, PREF_TTL_65_ACTIVE) == Toggles45.Resolved.Conflict
                    } ?: false

                override fun desiredProblem(): String = "unreadable_or_conflict"
            },
            log = { line -> AppLog.i(TAG, line) }
        ).also { r ->
            // iter53 §8.3: РЕАЛЬНОЕ продолжение после исчерпания бюджета проходов.
            // Планировщик внедряется из production (BgWorker); без него TtlRunner честно пишет
            // `action=pending_no_scheduler`, а «продолжим на следующем поводе» оставалось бы
            // обещанием, которого в стабильной сети может не быть вовсе. Одна отложенная задача
            // на все накопившиеся поводы (coalescing — внутри TtlRunner).
            r.continuationScheduler = { delayMs, task ->
                com.example.voiceapp3.tools.BgWorker.postDelayed("ttlContinuation", delayMs, task)
            }
        }
    }

    /**
     * Намерение владельца для РАННЕРА: `null` — прочитать достоверно нельзя (копии в конфликте
     * или значение неизвестно). В этом случае ни ON, ни OFF вслепую не применяется.
     */
    private fun desiredOrNull(context: Context): Boolean? =
        when (val r = Prefs2.readBoolean(context, PREF_TTL_65_ACTIVE)) {
            is Toggles45.Resolved.Value -> r.v
            Toggles45.Resolved.Deleted -> false
            Toggles45.Resolved.Conflict, Toggles45.Resolved.Unknown -> null
        }

    /** Контекст приложения для лямбд раннера (ставится при первом обращении/инициализации). */
    @Volatile private var appCtxRef: Context? = null

    private fun ensureCtx(context: Context): Context {
        val app = context.applicationContext
        appCtxRef = app
        return app
    }

    /**
     * Исполнение ОДНОГО применения (единственное место, где TTL вызывает shell).
     *
     * Результат — только подтверждённая проверка: ON требует `TTL_V4>=1 && VERIFY_V4=OK &&
     * uplink_only=yes`, OFF — отсутствия СВОИХ правил. Ответ транспорта/успешный rc сам по
     * себе применением не считается.
     */
    private fun runTransport(want: Boolean, source: String): TtlRunner.Outcome {
        val t0 = SystemClock.uptimeMillis()
        // Реестр своей цепи: создаётся один раз с подтверждением записи и readback.
        val reg = TtlOwnership.ensure(appCtxRef)
        if (reg.state != TtlOwnership.RegistryState.PRESENT) {
            // Идентичность не установлена ⇒ НИ ОДНОГО изменения таблицы. Это не «выключение»:
            // желание владельца сохранено, причина названа, повтор — после восстановления реестра.
            AppLog.w(TAG, "TTL_OWNERSHIP_REGISTRY ${reg.wire()} action=skip table=untouched " +
                "(идентичность своей цепи не установлена: таблица остаётся как есть)")
        } else {
            AppLog.i(TAG, "TTL_OWNERSHIP_REGISTRY ${reg.wire()}")
        }
        // iter61 §4.1: скрипт несёт номер поколения и читает durable-файл поколения на устройстве;
        // поздний скрипт старой попытки откажется менять таблицу (`exit 90`).
        // iter54 §5: исход доставки различает «не отправлено», «неизвестно» и «завершено».
        // Раньше TTL видел только `rc`/`out`, поэтому «ответ потерян» и «не выполнено» были
        // неразличимы — и `VERIFY_*` мог быть построен на выводе, которого не было.
        val opId = "ttl_" + (if (want) "on" else "off") + "_" + t0
        // iter59 §6: identity попытки (nonce + адрес свидетельства) готовится вызывающим и
        // ПОДТВЕРЖДАЕТСЯ ЗАПИСЬЮ ДО ОТПРАВКИ. Иначе потеря ответа оставляла мутацию `iptables`
        // без адреса, по которому можно прочитать terminal этой самой попытки.
        // iter60 §4: ЖЕЛАНИЕ владельца фиксируется durable и отдельно от факта применения/identity.
        // Иначе смена ON→OFF во время pending терялась (дефект iter59: `ttl_last_attempt`
        // перезаписывался, а прошлый Unknown не сверялся).
        val desire = persistDesire(want)
        if (desire == null) {
            AppLog.e(TAG, "TTL_DESIRE persisted=no action=no_send source=$source " +
                "(намерение владельца не подтверждено записью: таблица не меняется)")
            return TtlRunner.Outcome(false, "desire_not_persisted", "")
        }
        // iter62 §A2.1: ПОКОЛЕНИЕ ПУБЛИКУЕТСЯ ДО ПЕРВОЙ ОТПРАВКИ, а не только при незакрытых
        // попытках. Дефект iter61: на обновлённом устройстве файла ещё нет, скрипт читал пустоту
        // и выходил с `exit 90` ⇒ TTL не включался вообще. Публикация подтверждается readback;
        // не подтвердили — не отправляем (иначе скрипт увидит чужое/старое поколение).
        val ctx = appCtxRef ?: run {
            AppLog.e(TAG, "TTL_GEN published=no action=no_send source=$source reason=no_context")
            return TtlRunner.Outcome(false, "no_context", "")
        }
        val slotFile = slotGenerationPath(ctx)
        if (!publishSlotGeneration(desire.generation, slotFile)) {
            AppLog.e(TAG, "TTL_GEN published=no action=no_send gen=${desire.generation} " +
                "file=$slotFile source=$source (поколение не подтверждено чтением)")
            return TtlRunner.Outcome(false, "gen_not_published", "")
        }
        // Скрипт собирается ПОСЛЕ фиксации намерения И публикации поколения: он несёт и номер
        // поколения, и путь файла (iter61 §4.1 / iter62 §A2.1).
        val script = buildScript(want, reg, desire.generation, slotFile)
        // iter61 §4.2: СНАЧАЛА миграция legacy iter59 → журнал iter60/61 и ПОДТВЕРЖДЕНИЕ записи,
        // и только потом fence. Дефект iter60: миграция вызывалась из `recordAttempt`, то есть
        // ПОСЛЕ fence — первый проход после обновления видел пустой новый журнал, разрешал send и
        // лишь затем добавлял старую запись `MAY_HAVE_RUN`.
        if (!migrateLegacyBeforeFence(desire.generation)) {
            AppLog.e(TAG, "TTL_MIGRATE persisted=no action=no_send source=$source " +
                "(перенос прежней попытки не подтверждён: таблица не меняется)")
            return TtlRunner.Outcome(false, "legacy_migration_not_persisted", "")
        }
        // iter60 §4 / iter61 §4.1: FENCE. Пока прошлая попытка не разрешена, новая мутация
        // запрещена. Разрешение — только её собственный terminal ЛИБО ограждение поколением
        // (durable-поколение на устройстве делает её скрипт безвредным), но НЕ отсутствие файлов.
        if (!resolvePreviousAttempts(desire.generation)) {
            AppLog.w(TAG, "TTL_FENCE action=blocked desired=${desire.on} gen=${desire.generation} " +
                "source=$source (прошлая попытка не доказана: новой мутации нет, повтор после readback)")
            return TtlRunner.Outcome(false, "previous_attempt_unresolved", "")
        }
        val prep = ScriptDelivery.prepare("ttl_script", script)
        if (!recordAttempt(prep.evidencePath, want, desire.generation)) {
            AppLog.e(TAG, "TTL_ATTEMPT persisted=no action=no_send source=$source " +
                "evidence=${prep.evidencePath.ifEmpty { "none" }} " +
                "(адрес свидетельства попытки не подтверждён: таблица не меняется)")
            return TtlRunner.Outcome(false, "attempt_not_persisted", "")
        }
        AppLog.i(TAG, "TTL_ATTEMPT op=$opId evidence=${prep.evidencePath} want=$want persisted=ok " +
            "source=$source")
        // ОДНА доставка: тот же результат используется и для исхода, и для разбора вывода.
        // Отправка начинается: фаза «могло исполниться» пишется ДО shell, а не после ответа.
        // iter61 §4.4: если запись фазы НЕ подтверждена, скрипт не отправляется — иначе его исход
        // остался бы без durable-записи и следующий fence увидел бы PREPARED.
        if (!markAttempt(prep.evidencePath, want, desire.generation, TtlState.Phase.MAY_HAVE_RUN)) {
            AppLog.e(TAG, "TTL_PHASE persisted=no phase=may_have_run action=no_send source=$source")
            return TtlRunner.Outcome(false, "phase_not_persisted", "")
        }
        val detailed = AdbClient.executePrepared(prep, 40000)
        val delivery = ScriptDelivery.outcome(detailed, opId)
        val firstOutcome = delivery
        if (firstOutcome is ScriptDelivery.DeliveryOutcome.NotSent) {
            // Доказанное «не уходило» ⇒ попытка закрывается как PROVEN_NOT_SENT, а не блокирует
            // следующую мутацию. Это единственный случай, когда закрытие допустимо без terminal.
            markAttempt(prep.evidencePath, want, desire.generation, TtlState.Phase.PROVEN_NOT_SENT)
            AppLog.w(TAG, "TTL_DELIVERY op=$opId ${firstOutcome.wire()} source=$source " +
                "action=stop (ни один байт скрипта не исполнялся: таблица не менялась)")
            return TtlRunner.Outcome(false, "not_sent:" + firstOutcome.why, firstOutcome.wire())
        }
        if (firstOutcome is ScriptDelivery.DeliveryOutcome.Unknown) {
            // Исход неизвестен: попытка ОСТАЁТСЯ незавершённой, её адрес сохранён в журнале,
            // следующая мутация будет ждать readback ЕЁ terminal (fence выше).
            AppLog.w(TAG, "TTL_DELIVERY op=$opId ${firstOutcome.wire()} source=$source " +
                "action=pending (исход применения неизвестен: «применено» не заявляется, " +
                "факт даст readback/следующий проход)")
            return TtlRunner.Outcome(false, "unknown:${firstOutcome.why}", firstOutcome.wire())
        }
        // iter59 §7: `rc` payload'а отделён от `rc` транспорта. При потере ответа код канала
        // (-1/1) НЕ выдаётся за код скрипта: payload_rc = -1 означает «не доказан».
        var exitCode = if (detailed.payloadRc != ScriptDelivery.RC_UNKNOWN) detailed.payloadRc else -1
        var output = detailed.out
        if (detailed.transportRc != exitCode) {
            AppLog.i(TAG, "TTL_DELIVERY_RC transport_rc=${detailed.transportRc} payload_rc=$exitCode " +
                "rc_from_done=${detailed.rcFromDone} source=$source")
        }
        // iter59 §6: повтор — только по ДОКАЗАННОМУ факту «скрипт завершён и сообщил no_uplink».
        // Дефект iter58: повтор шёл через `executeScript` (`Pair`), поэтому повторялся и после
        // «доставлено, исход неизвестен» — то есть мутация могла выполниться дважды. Теперь
        // решение принимает [TtlAttempt.decide] по типизированному исходу, и каждая новая
        // попытка получает СВОЮ identity (новый nonce/путь), которая снова подтверждается
        // записью до отправки.
        var lastFinishedPath = prep.evidencePath
        if (want) {
            var attempt = 1
            var current = delivery
            while (TtlAttempt.decide(current, output, attempt, TTL_UPLINK_RETRIES) ==
                TtlAttempt.Decision.RETRY
            ) {
                val pauseMs = TtlAttempt.retryDelayMs(
                    attempt, TTL_UPLINK_RETRY_BASE_MS, TTL_UPLINK_RETRY_MAX_MS
                )
                AppLog.i(TAG, "TTL_UPLINK_RETRY attempt=$attempt/$TTL_UPLINK_RETRIES " +
                    "reason=no_uplink pause_ms=$pauseMs source=$source " +
                    "(скрипт доказанно завершён без применения: правила не менялись)")
                runCatching { Thread.sleep(pauseMs) }
                // iter61 §4.4: у КАЖДОЙ повторной попытки своя identity и СВОИ фазы.
                val nextPrep = ScriptDelivery.prepare("ttl_script", script)
                if (!recordAttempt(nextPrep.evidencePath, want, desire.generation)) {
                    AppLog.e(TAG, "TTL_ATTEMPT persisted=no action=no_send attempt=$attempt " +
                        "source=$source (адрес свидетельства не подтверждён: повтор не отправляется)")
                    break
                }
                if (!markAttempt(nextPrep.evidencePath, want, desire.generation,
                        TtlState.Phase.MAY_HAVE_RUN)) {
                    AppLog.e(TAG, "TTL_PHASE persisted=no phase=may_have_run attempt=$attempt " +
                        "action=no_send source=$source")
                    break
                }
                val again = AdbClient.executePrepared(nextPrep, 40000)
                current = ScriptDelivery.outcome(again, opId + "_r" + attempt)
                exitCode = if (again.payloadRc != ScriptDelivery.RC_UNKNOWN) again.payloadRc else -1
                output = again.out
                // Исход ЭТОЙ попытки фиксируется сразу: NotSent/Unknown/DONE — её собственные.
                when (current) {
                    is ScriptDelivery.DeliveryOutcome.NotSent ->
                        markAttempt(nextPrep.evidencePath, want, desire.generation,
                            TtlState.Phase.PROVEN_NOT_SENT)
                    is ScriptDelivery.DeliveryOutcome.Unknown -> { /* остаётся MAY_HAVE_RUN */ }
                    is ScriptDelivery.DeliveryOutcome.Finished ->
                        markAttempt(nextPrep.evidencePath, want, desire.generation,
                            TtlState.Phase.TERMINAL,
                            if (again.payloadRc != ScriptDelivery.RC_UNKNOWN) again.payloadRc else exitCode)
                }
                if (current is ScriptDelivery.DeliveryOutcome.Finished) lastFinishedPath = nextPrep.evidencePath
                attempt++
                if (current !is ScriptDelivery.DeliveryOutcome.Finished) {
                    AppLog.w(TAG, "TTL_UPLINK_RETRY result=${current.wire()} action=stop " +
                        "source=$source (исход повтора не доказан: «применено» не заявляется)")
                    return TtlRunner.Outcome(false, "retry_unknown", current.wire())
                }
            }
        }
        markAttempt(lastFinishedPath, want, desire.generation, TtlState.Phase.TERMINAL,
            if (detailed.payloadRc != ScriptDelivery.RC_UNKNOWN) detailed.payloadRc else exitCode)
        // Расхождение последнего желания и выполненного применения — не «успех»: называем явно,
        // доводит следующий проход по durable-намерению.
        val lastDesire = desiredFile()?.let { TtlState.loadDesired(it) }
        if (lastDesire != null && lastDesire.on != want) {
            AppLog.i(TAG, "TTL_DESIRE_LAG applied=$want desired=${lastDesire.on} " +
                "gen=${lastDesire.generation} action=schedule_next_pass (намерение новее применения)")
            // iter61 §4.4: «следующий проход» должен БЫТЬ, а не подразумеваться. Ставим отложенный
            // проход к последнему желанию (ограниченно, через существующий механизм сети/загрузки).
            scheduleDesiredConvergence("desire_lag")
        }
        val verify = parseVerifyResult(want, output, reg.chain)
        val status = verify.status
        val reason = verify.detail
        // iter48 §Б: OFF с `result=PARTIAL reason=foreign_rules_remain` — СВОИ правила сняты
        // (readback own=0), поэтому желаемое состояние OFF достигнуто; но полным «OK» это не
        // является и в журнале остаётся честная причина. Чужое не удаляли.
        val ownOffReached = !want && status == ToolsStep.Status.PARTIAL
        val ok = status == ToolsStep.Status.OK || ownOffReached
        ttlLastRunAtMs = SystemClock.uptimeMillis()
        // iter63 §P1-2: в отчёт идёт ПУТЬ файла поколения и прочитанное из него значение — без
        // этого «чужой/нечитаемый» файл давал вечный отказ без объяснения.
        val genFile = appCtxRef?.let { slotGenerationPath(it) } ?: GEN_SLOT_FILE_FALLBACK
        val genSeen = TtlGenDiag.marker(output, genFile)
        val facts = verify.facts
        val ownChain = facts["own_chain"] ?: reg.chain ?: "unknown"
        val tokenId = facts["own_token"] ?: "unknown"
        // The payload already has structured phase lines, but the full shell output is not
        // logged (it can contain rule specs and foreign references). Emit only allow-listed
        // branch/uplink/rc/readback facts extracted by TtlVerify.
        AppLog.i(TAG, "TTL_SCRIPT_TRACE op=$opId source=$source gen=${desire.generation} " +
            "gate=${facts["script_gate"] ?: "unknown"} generation_gate=${facts["script_generation_gate"] ?: "unknown"} " +
            "gate_reason=${facts["script_gate_reason"] ?: "unknown"} " +
            "uplink=${facts["script_uplink"] ?: "unknown"} scope=${facts["script_scope_result"] ?: "unknown"} " +
            "uplink_only=${facts["script_scope_uplink_only"] ?: "unknown"} " +
            "add_rule_v4_rc=${facts["script_add_rule_v4_rc"] ?: "unknown"} " +
            "add_jump_v4_rc=${facts["script_add_jump_v4_rc"] ?: "unknown"} " +
            "add_rule_v6_rc=${facts["script_add_rule_v6_rc"] ?: "unknown"} " +
            "add_jump_v6_rc=${facts["script_add_jump_v6_rc"] ?: "unknown"} " +
            "rollback_reason=${facts["script_rollback_reason"] ?: "unknown"} " +
            "rollback_result=${facts["script_rollback_result"] ?: "unknown"} " +
            "rollback_v4_jump_del_rc=${facts["script_rollback_v4_jump_del_rc"] ?: "unknown"} " +
            "rollback_v4_flush_rc=${facts["script_rollback_v4_flush_rc"] ?: "unknown"} " +
            "rollback_v4_chain_del_rc=${facts["script_rollback_v4_chain_del_rc"] ?: "unknown"} " +
            "rollback_v4_state=${facts["script_rollback_v4_chain"] ?: "unknown"} " +
            "rollback_v4_jumps=${facts["script_rollback_v4_jumps"] ?: "unknown"} " +
            "rollback_v4_read_rc=${facts["script_rollback_v4_read_rc"] ?: "unknown"} " +
            "rollback_v6_jump_del_rc=${facts["script_rollback_v6_jump_del_rc"] ?: "unknown"} " +
            "rollback_v6_flush_rc=${facts["script_rollback_v6_flush_rc"] ?: "unknown"} " +
            "rollback_v6_chain_del_rc=${facts["script_rollback_v6_chain_del_rc"] ?: "unknown"} " +
            "rollback_v6_state=${facts["script_rollback_v6_chain"] ?: "unknown"} " +
            "rollback_v6_jumps=${facts["script_rollback_v6_jumps"] ?: "unknown"} " +
            "rollback_v6_read_rc=${facts["script_rollback_v6_read_rc"] ?: "unknown"}")
        AppLog.i(TAG, "TTL_APPLY_RESULT op=$opId source=$source want=$want " +
            "own_chain=$ownChain token_id=$tokenId gen=${desire.generation} " +
            "apply_gen=${facts["apply_gen"] ?: "unknown"} " +
            "chain4=${verify.chain4} chain6=${verify.chain6} " +
            "owner4=${facts["owner_v4"] ?: "?"} owner_basis4=${facts["owner_basis_v4"] ?: "?"} " +
            "owner_reason4=${facts["owner_reason_v4"] ?: "?"} " +
            "rules4=${facts["rule_count_v4"] ?: "?"} rule_sig4=${facts["rule_sig_v4"] ?: "?"} " +
            "jumps4=${facts["jump_count_v4"] ?: "?"} jump_sig4=${facts["jump_sig_v4"] ?: "?"} " +
            "readback4=${facts["snapshot_read_v4"] ?: "?"} refs_out4=${facts["refs_out4"] ?: "?"} " +
            "refs_any4=${facts["refs_any4"] ?: "?"} verify4=${facts["verify_v4"] ?: "?"} " +
            "owner6=${facts["owner_v6"] ?: "?"} owner_basis6=${facts["owner_basis_v6"] ?: "?"} " +
            "owner_reason6=${facts["owner_reason_v6"] ?: "?"} " +
            "rules6=${facts["rule_count_v6"] ?: "?"} rule_sig6=${facts["rule_sig_v6"] ?: "?"} " +
            "jumps6=${facts["jump_count_v6"] ?: "?"} jump_sig6=${facts["jump_sig_v6"] ?: "?"} " +
            "readback6=${facts["snapshot_read_v6"] ?: "?"} refs_out6=${facts["refs_out6"] ?: "?"} " +
            "refs_any6=${facts["refs_any6"] ?: "?"} verify6=${facts["verify_v6"] ?: "?"} " +
            "rc=$exitCode ok=$ok own_off_reached=$ownOffReached ms=${ttlLastRunAtMs - t0} " +
            "reason=«${reason ?: ""}» gen_file=«$genFile» gen_seen=«${genSeen.ifEmpty { "none" }}»")
        return TtlRunner.Outcome(
            ok,
            reason ?: if (ok) "foreign_rules_remain" else status.wire,
            if (ok && status == ToolsStep.Status.PARTIAL) "foreign_rules_remain" else ""
        )
    }

    /**
     * iter59 §6: durable-identity попытки TTL. Адрес свидетельства пишется и подтверждается
     * чтением ДО отправки; файл переживает смерть процесса, поэтому потерянный ответ не
     * оставляет мутацию `iptables` без адреса для readback.
     */
    /** Прежний (iter59) файл одной попытки: только источник миграции, production его не пишет. */
    private fun attemptFile(): File? {
        val ctx = appCtxRef ?: return null
        return File(ctx.filesDir, "ttl_last_attempt")
    }

    /**
     * iter60 §4 / iter61 §4.2: журнал попыток (append-only, last-wins по id) вместо одного
     * перезаписываемого файла. `ttl_last_attempt` остаётся только источником миграции iter59.
     */
    private fun attemptJournal(): File? {
        val ctx = appCtxRef ?: return null
        return File(ctx.filesDir, "ttl_attempts.log")
    }

    private fun desiredFile(): File? {
        val ctx = appCtxRef ?: return null
        return File(ctx.filesDir, "ttl_desired.txt")
    }

    /** Зафиксировать намерение владельца durable (поколение растёт монотонно). */
    private fun persistDesire(on: Boolean): TtlState.Desired? {
        val f = desiredFile() ?: return null
        val d = TtlState.saveDesired(f, on, System.currentTimeMillis()) ?: return null
        AppLog.i(TAG, "TTL_DESIRE on=${d.on} gen=${d.generation} persisted=ok")
        return d
    }

    /**
     * Записать попытку в журнал и ПОДТВЕРДИТЬ полным readback.
     *
     * @return false — identity не подтверждена ⇒ отправки быть не должно.
     */
    private fun recordAttempt(path: String, want: Boolean, generation: Long): Boolean {
        val j = attemptJournal() ?: return false
        val id = "ttl_" + (if (want) "on" else "off") + "_" +
            System.currentTimeMillis() + "_" + generation
        val a = TtlState.Attempt(id, path, want, generation, TtlState.Phase.PREPARED,
            Int.MIN_VALUE, System.currentTimeMillis())
        val ok = TtlState.record(j, a)
        if (ok) {
            AppLog.i(TAG, "TTL_ATTEMPT ${a.evidence()} persisted=ok")
        } else {
            AppLog.e(TAG, "TTL_ATTEMPT path=$path persisted=no (identity не подтверждена)")
        }
        return ok
    }

    /**
     * Сменить фазу попытки в журнале (durable, с readback).
     *
     * iter61 §4.4: возвращает РЕЗУЛЬТАТ. Если фаза не подтверждена, отправлять скрипт нельзя:
     * иначе исход попытки останется без записи, и следующий fence увидит PREPARED.
     */
    private fun markAttempt(path: String, want: Boolean, generation: Long, phase: TtlState.Phase,
                            payloadRc: Int = Int.MIN_VALUE): Boolean {
        val j = attemptJournal() ?: return false
        val records = TtlState.parseJournal(runCatching { j.readText() }.getOrNull())
        val a = records.lastOrNull {
            it.evidencePath == path && it.want == want && it.generation == generation
        } ?: return false
        val next = a.copy(phase = phase, payloadRc = payloadRc, ts = System.currentTimeMillis())
        val ok = TtlState.transition(j, next)
        if (!ok) AppLog.e(TAG, "TTL_ATTEMPT_PHASE ${next.evidence()} persisted=no")
        return ok
    }

    /**
     * iter61 §4.2 — ПЕРЕНОС ПРЕЖНЕЙ ПОПЫТКИ ДО FENCE, идемпотентно и с подтверждением записи.
     *
     * Первый проход после обновления обязан «увидеть» прежнюю (iter59) запись раньше, чем решит,
     * что мутировать можно. Перенос выполняется один раз; при повторе либо он уже в журнале
     * (проверяется по `id`), либо повторяется — но никогда не размножает попытку и не теряет её.
     *
     * @return false — перенос не подтверждён (send запрещён).
     */
    private fun migrateLegacyBeforeFence(generation: Long): Boolean {
        val legacyFile = attemptFile() ?: return true
        val journalFile = attemptJournal() ?: return false
        val exists = runCatching { legacyFile.exists() }.getOrDefault(false)
        if (!exists) return true
        val raw = runCatching { legacyFile.readText() }.getOrNull()
        if (raw == null) {
            // Файл есть, но не читается: это НЕ «нет записи».
            AppLog.e(TAG, "TTL_MIGRATE file=present read=failed action=no_send")
            return false
        }
        val migrated = TtlState.migrateLegacy(raw, generation, "ttl") ?: return true
        val existing = runCatching { journalFile.readText() }.getOrNull()
        if (existing != null && TtlState.parseJournal(existing).any { it.id == migrated.id }) {
            return true   // уже перенесено ранее
        }
        if (!TtlState.record(journalFile, migrated)) {
            AppLog.e(TAG, "TTL_MIGRATE persisted=no attempt=${migrated.id} action=no_send")
            return false
        }
        AppLog.i(TAG, "TTL_MIGRATE ${migrated.evidence()} action=fence_until_resolved")
        return true
    }

    /**
     * iter61 §4.1/§4.3 — сверка прошлых попыток перед мутацией.
     *
     * 1. terminal ЭТОЙ попытки (`DONE=rc=N`) — закрывает её с кодом payload;
     * 2. иначе — ограждение поколением: durable-поколение на устройстве уже другое, и скрипт
     *    попытки откажется применять правила (`VAPP_TTL_SUPERSEDED`, `exit 90`), т.е. безвреден;
     * 3. иначе — попытка остаётся неразрешённой, мутации нет.
     *
     * Отсутствие файлов, `.started` без terminal и нечитаемый ответ доказательством НЕ являются.
     */
    private fun resolvePreviousAttempts(slotGen: Long): Boolean {
        val j = attemptJournal() ?: return false
        val exists = runCatching { j.exists() }.getOrDefault(false)
        val text = runCatching { j.readText() }.getOrNull()
        val journal = TtlState.readJournal(text, exists)
        if (!journal.mutationAllowed) {
            AppLog.e(TAG, "TTL_JOURNAL state=${journal.state.name.lowercase()} " +
                "bad_lines=${journal.badLines} action=no_send " +
                "(журнал недостоверен: неизвестная попытка не исключена)")
            return false
        }
        val pending = TtlState.unresolved(journal.records)
        if (pending.isEmpty()) return true
        // iter62 §A2.3: доказательство для снятия — ПОДТВЕРЖДЁННОЕ ЧТЕНИЕМ поколение на устройстве
        // (readback) плюс генерация строго новее поколения самой попытки. «Прошло N секунд»,
        // timeout и отсутствие файлов доказательством не считаются.
        if (!publishSlotGeneration(slotGen, slotGenerationPath(appCtxRef ?: return false))) {
            AppLog.w(TAG, "TTL_FENCE gen=$slotGen published=no action=wait")
            return false
        }
        for (a in pending) {
            if (a.evidencePath.isEmpty()) {
                AppLog.w(TAG, "TTL_FENCE attempt=${a.id} evidence=none state=unresolved")
                return false
            }
            val r = runCatching {
                AdbClient.executeScript("ttl_evidence", ScriptDelivery.evidenceCommand(a.evidencePath),
                    8000, false)
            }.getOrNull()
            val ev = TtlState.classifyEvidence(r?.takeIf { it.first == 0 }?.second)
            val resolved = TtlState.applyEvidence(a, ev, System.currentTimeMillis())
            if (resolved != null) {
                if (!TtlState.transition(j, resolved)) return false
                AppLog.i(TAG, "TTL_FENCE attempt=${a.id} kind=DONE action=close " +
                    "payload_rc=${resolved.payloadRc}")
                continue
            }
            val proof = TtlState.SupersedeProof(
                gen = slotGen, readbackConfirmed = true,
                why = "gen_published_before_this_send"
            )
            val sup = TtlState.supersede(a, proof, System.currentTimeMillis())
            if (sup == null) {
                AppLog.w(TAG, "TTL_FENCE attempt=${a.id} supersede=refused reason=no_proof action=wait")
                return false
            }
            if (!TtlState.transition(j, sup)) {
                AppLog.e(TAG, "TTL_FENCE attempt=${a.id} persisted=no action=wait")
                return false
            }
            AppLog.i(TAG, "TTL_FENCE attempt=${a.id} kind=${ev::class.simpleName} " +
                "action=superseded gen=$slotGen (поздний скрипт не изменит таблицу)")
        }
        val after = TtlState.readJournal(runCatching { j.readText() }.getOrNull(), true)
        return after.mutationAllowed && TtlState.unresolved(after.records).isEmpty()
    }

    /**
     * iter63 §P1-2 — опубликовать поколение, различая «файла нет / наш / чужой-нечитаемый».
     *
     * Возвращает пару (подтверждено чтением, строка для журнала). Различение состояния файла и
     * разбор ответа — в [TtlGenDiag] (проверяются на JVM-стенде); здесь только исполнение команды.
     * Чужое ЧИТАЕМОЕ значение по-прежнему перекрывается своим — иначе обновление приложения
     * навсегда оставляло бы ограждение закрытым.
     */
    internal fun publishSlotGenerationEx(gen: Long, file: String): Pair<Boolean, String> {
        val r = runCatching { AdbClient.execute(TtlGenDiag.publishCommand(gen, file), 8000, false) }
            .getOrNull() ?: return false to "channel=absent file=$file action=not_published"
        val (ok, why) = TtlGenDiag.parsePublish(r.second, gen, file)
        if (ok) AppLog.i(TAG, "TTL_GEN publish=yes $why") else AppLog.w(TAG, "TTL_GEN publish=no $why")
        return ok to why
    }

    /**
     * Записать durable-поколение на устройстве. Именно оно делает старые скрипты безвредными:
     * скрипт попытки читает файл и при несовпадении выходит с `exit 90` до любой мутации.
     */
    private fun publishSlotGeneration(gen: Long, file: String = GEN_SLOT_FILE_FALLBACK): Boolean =
        publishSlotGenerationEx(gen, file).first

    /**
     * Путь файла поколения в `filesDir` приложения (iter62 §A2.4). `filesDir` переживает
     * обновление приложения; `/data/local/tmp` — нет, поэтому поколение там было бы потеряно
     * именно в момент обновления, когда fencing и нужен.
     */
    internal fun slotGenerationPath(context: Context): String =
        runCatching { File(context.filesDir, "ttl_slot_gen").absolutePath }
            .getOrDefault(GEN_SLOT_FILE_FALLBACK)

    /** Факт применения: значение + поколение + загрузка (все три проверяются при чтении). */
    private fun markAppliedInternal(context: Context, applied: Boolean, reason: String, gen: Long) {
        val save = Prefs2.putStringEx(context, PREF_TTL_65_APPLIED,
            Toggles45.appliedOutcome(isTtl65Active(context), applied))
        Prefs2.putString(context, PREF_TTL_65_PENDING_REASON, if (applied) "" else reason)
        if (applied) {
            Prefs2.putLong(context, PREF_TTL_65_APPLIED_AT, System.currentTimeMillis())
            Prefs2.putLong(context, PREF_TTL_65_APPLIED_BOOT, bootCount(context).toLong())
            Prefs2.putLong(context, PREF_TTL_65_APPLIED_GEN, gen)
        }
        val verifiedState = appliedState(context)
        AppLog.i(TAG, "TTL_STATE desired=${desired(context)} " +
            "applied=${Toggles45.appliedLogValue(verifiedState)} state=$verifiedState " +
            "gen=$gen reason=«${pendingReason(context)}» save=«${save.wire()}» " +
            "(намерение владельца не меняется автоматикой)")
    }

    /**
     * Пользовательский клик. §4.2 iter47: сохранение намерения и применение — один путь
     * ([TtlRunner.request]); отдельный `ttlInFlight` удалён, параллельных shell-операций нет.
     */
    fun setTtl65Active(context: Context, enabled: Boolean): ToolsResult {
        BgWorker.assertNotMain("NetworkTtl.setTtl65Active")
        val app = ensureCtx(context)
        val t0 = SystemClock.uptimeMillis()
        val res = runner.request(enabled, "click")
        val (status, detail) = when (res.request) {
            TtlRunner.Request.CONFLICT -> ToolsStep.Status.BLOCKED to "storage_conflict"
            TtlRunner.Request.INTENT_NOT_SAVED -> ToolsStep.Status.FAILED to "intent_not_saved"
            TtlRunner.Request.QUEUED -> ToolsStep.Status.PARTIAL to "queued_after_current"
            TtlRunner.Request.STARTED ->
                if (res.confirmed) ToolsStep.Status.OK to null
                else ToolsStep.Status.FAILED to res.reason.ifEmpty { "not_confirmed" }
        }
        val (out4, out6) = ttlRuleCounts()
        val step = ToolsStep(
            step = "settings.ttl65",
            command = if (enabled) "iptables -w 5 -t mangle -A TTL --ttl-set 65"
            else "iptables -w 5 -t mangle -D (только свои правила)",
            startedAtMs = t0,
            finishedAtMs = SystemClock.uptimeMillis(),
            exitCode = if (status == ToolsStep.Status.OK) 0 else 1,
            stdout = "",
            stderr = detail ?: "",
            expected = if (enabled) "TTL_V4=1 TTL_V6=1 VERIFY=OK/OK rules=scoped"
            else "TTL_V4=0 TTL_V6=0 rules=none",
            actual = "TTL_V4=$out4 TTL_V6=$out6 gen=${res.gen} passes=${res.passes} " +
                "desired=${desired(app)} applied=${appliedState(app)}",
            status = status
        )
        return ToolsResult("settings.ttl65", "Фиксация TTL 65", listOf(step))
    }

    fun bootRestore(context: Context) {
        BgWorker.assertNotMain("NetworkTtl.bootRestore")
        val app = ensureCtx(context)
        val active = isTtl65Active(app)
        LogKit.stateTtl(active)
        // §5.3 iter46/§4.2 iter47: до проверки факт не подтверждён — честный `pending`.
        if (active) markAppliedInternal(app, false, "boot_unverified", -1L)
        val (cnt4, cnt6) = ttlRuleCounts()
        if (cnt4 < 0 || cnt6 < 0) {
            AppLog.i(TAG, "TTL: SKIP (unknown, channel down) v4=$cnt4 v6=$cnt6")
            AppLog.i(TAG, TtlRules.bootLine(0, 0) + " reason=channel_down")
            return
        }
        if (!active && cnt4 == 0 && cnt6 == 0) {
            AppLog.i(TAG, "TTL_SANITIZED removed=0 v4_removed=0 v6_removed=0 reason=start_nothing_to_remove")
            AppLog.i(TAG, "TTL: SKIP (rule absent, toggle off) v4=$cnt4 v6=$cnt6")
            markAppliedInternal(app, true, "", -1L)
            return
        }
        // §4.2: boot идёт ТЕМ ЖЕ путём, что клик/сеть (проход раннера + проверка правил).
        val res = runner.onBackgroundTrigger("boot")
        val after = ttlRuleCounts()
        // Presence/counts are only candidates for a readback pass. Never turn a foreign legacy
        // chain or a colliding rule into `rules_restored=yes` without the verifier's proof.
        val verifiedOn = res?.let { it.want && it.confirmed } == true
        AppLog.i(TAG, TtlRules.bootLine(after.first, after.second, verifiedOn) + " reason=boot_pass " +
            "active=$active result=${res?.request} confirmed=${res?.confirmed}")
        if (res == null) {
            // Намерение прочитать нельзя — ничего не заявляем и ничего не снимаем вслепую.
            AppLog.i(TAG, "TTL_BOOT action=none desired=unknown (правила не тронуты)")
        }
    }

    /**
     * Read-only кандидаты правил/jump только в цепи из текущего registry (это не proof ownership).
     * При неизвестном registry или недоступном канале возвращает (-1, -1); при пустом registry — (0, 0).
     */
    fun ttlRuleCounts(): Pair<Int, Int> = runCatching {
        // Readback follows the registry-derived installation chain, not the legacy VAPP_TTL
        // constant. If registry identity is unreadable, do not turn the failed lookup into zero.
        // A missing token means there is no current installation chain; never count legacy
        // VAPP_TTL as ours or let it provoke repeated cleanup attempts. Unknown is not empty.
        val reg = TtlOwnership.load(appCtxRef)
        if (reg.state == TtlOwnership.RegistryState.UNKNOWN) return@runCatching Pair(-1, -1)
        val own = reg.chain ?: return@runCatching Pair(0, 0)
        val cmd = """
            read_family() {
              rf_tool=${'$'}1; rf_own=${'$'}2; rf_option=${'$'}3
              if ! rf_out=${'$'}("${'$'}rf_tool" -w 5 -t mangle -S 2>/dev/null); then echo -1; return; fi
              printf '%s\n' "${'$'}rf_out" | awk -v own="${'$'}rf_own" -v opt="${'$'}rf_option" '
                /^-A / {
                  chain=${'$'}2
                  if (chain==own)
                    for(i=3;i<=NF;i++) if(${'$'}i==opt) {rules++;break}
                  if (chain=="POSTROUTING")
                    for(i=3;i<NF;i++) if(${'$'}i=="-j" && ${'$'}(i+1)==own) {jumps++;break}
                }
                END {print rules+jumps+0}'
            }
            read_family iptables '$own' --ttl-set
            if command -v ip6tables >/dev/null 2>&1; then
              read_family ip6tables '$own' --hl-set
            else
              echo 0
            fi
        """.trimIndent()
        val (_, out) = AdbClient.execute(cmd, 5000, expectRoot = false)
        val nums = out.lineSequence().mapNotNull { it.trim().toIntOrNull() }.toList()
        Pair(nums.getOrElse(0) { -1 }, nums.getOrElse(1) { -1 })
    }.getOrDefault(Pair(-1, -1))

    /**
     * iter48 §Б — «канал root вернулся» как РЕАЛЬНОЕ событие, а не таймер.
     *
     * Дефект iter47: `AdbClient.onRootRestored` — одиночный колбэк, и его никто не назначал;
     * для TTL события «root готов» в production не существовало вовсе (тест это имитировал).
     *
     * Теперь подписка процесс-локальная (живёт в `object AdbClient`, переживает lifecycle
     * активити и недоступность канала), а повод — только переход в ROOT. Шторма нет: переход
     * фиксируется на СМЕНЕ состояния; проход идёт на BgWorker, не на main.
     */
    @Volatile private var rootReadyHook: ((String, String) -> Unit)? = null

    fun registerRootReadyHook(context: Context) {
        val app = ensureCtx(context)
        if (rootReadyHook != null) {
            AppLog.i(TAG, "root-ready hook already registered — skip (single instance)")
            return
        }
        val hook: (String, String) -> Unit = { state, reason ->
            if (state == AdbClient.RootState.ROOT.name) {
                BgWorker.post("NetworkTtl.rootReady") {
                    val desired = desiredOrNull(app)
                    AppLog.i(TAG, "TTL_ROOT_READY reason=$reason desired=${desired ?: "unknown"} " +
                        "action=verify (проверка правил; Wi-Fi здесь не включаем и намерение не меняем)")
                    if (desired == null) {
                        AppLog.i(TAG, "TTL_ROOT_READY action=none reason=desired_unknown")
                    } else {
                        val res = runner.onBackgroundTrigger("root_ready")
                        AppLog.i(TAG, "TTL_ROOT_READY result=${res?.request} " +
                            "confirmed=${res?.confirmed} desired=${desired(app)} " +
                            "applied=${appliedState(app)}")
                    }
                }
            }
        }
        rootReadyHook = hook
        AdbClient.addRootStateListener(hook)
        AppLog.i(TAG, "root-ready hook registered (real state transition, not timer)")
    }

    /**
     * Регистрация сетевого ресивера: при поднятии/изменении сети пере-проверяем/
     * пере-применяем правила (чтобы правило пережило перезапуск wlan0).
     *
     * Вызывать один раз из App.onCreate / VoiceAssistantService.onCreate.
     */
    fun registerNetworkReceiver(context: Context) {
        val ctx = context.applicationContext
        // P-фикс: idempotent — если ресивер уже зарегистрирован, не дублировать
        // (иначе на каждом onStartCommand добавлялся ещё один = в логе x6).
        if (networkReceiver != null) {
            AppLog.i(TAG, "network receiver already registered — skip (single instance)")
            return
        }
        val filter = IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION).apply {
            addAction("android.net.conn.CONNECTIVITY_CHANGE")
            addAction("android.net.wifi.STATE_CHANGE")
        }
        val recv = object : BroadcastReceiver() {
            override fun onReceive(rcvCtx: Context, intent: Intent) {
                BgWorker.post("NetworkTtl.netChange") {
                    val active = isTtl65Active(rcvCtx)
                    // §3.3 iter44: снимок сети НЕ зависит от того, включён ли TTL. Раньше при
                    // выключенном TTL функция выходила ДО снимка, и существенное изменение сети
                    // (ассоциация/IP/маршрут/DNS/validated) вообще не попадало в журнал. Снимок
                    // ограничен частотой и single-flight; при пропуске по частоте запрашивается
                    // ОДИН trailing-снимок после затихания шторма (см. JitNet.scheduleTrailing).
                    runCatching {
                        JitNet.requestEventSnapshot(
                            rcvCtx, "net_change:ttl=" + (if (active) "on" else "off"),
                            NetInfoAndroid(rcvCtx)
                        )
                    }
                    if (!active) return@post
                    val cm = rcvCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    val isWifi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        val cap = cm?.getNetworkCapabilities(cm.activeNetwork)
                        cap?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                    } else {
                        @Suppress("DEPRECATION") cm?.activeNetworkInfo?.type == ConnectivityManager.TYPE_WIFI
                    }
                    // §5.2 iter46: событие сети НЕ ТЕРЯЕТСЯ. Раньше при in-flight/30-секундном
                    // окне оно просто отбрасывалось, и «пропущено» означало «потеряно»: правила
                    // оставались снятыми до следующего broadcast. Теперь пропуск ставит флаг
                    // «догнать», а добивание выполняется после текущего применения.
                    // §4.2 iter47: сетевое событие идёт ТЕМ ЖЕ путём, что клик — через
                    // сериализованный раннер. Отдельного `ttlInFlight` больше нет, поэтому
                    // сетевой ON не может пересечься с ручным OFF: проходы не параллельны.
                    val now = SystemClock.uptimeMillis()
                    val since = now - ttlLastRunAtMs
                    if (since in 0 until 30_000L) {
                        // Шторм переподключений: проход не запускаем, но событие НЕ теряем —
                        // один отложенный проход по последнему намерению.
                        AppLog.i(TAG, "TTL_RECEIVER deferred reason=window sinceMs=$since " +
                            "action=schedule_once delay_ms=${30_000L - since} wifi=$isWifi")
                        networkRecheckOnce(rcvCtx, 30_000L - since)
                        return@post
                    }
                    val res = runner.onBackgroundTrigger("network:ttl=on")
                    AppLog.i(TAG, "TTL_RECEIVER ran result=${res?.request} confirmed=${res?.confirmed} " +
                        "desired=${desired(rcvCtx)} applied=${appliedState(rcvCtx)} wifi=$isWifi")
                    if (res != null && !res.confirmed) {
                        AppLog.i(TAG, "TTL_PENDING reason=«${res.reason}» desired=true applied=pending " +
                            "action=wait_network (тумблер остаётся включённым; повтор — по следующему " +
                            "событию сети, не по таймеру)")
                    }
                    runCatching {
                        JitNet.requestEventSnapshot(
                            rcvCtx, "ttl_network_change", NetInfoAndroid(rcvCtx)
                        )
                    }
                }
            }
        }
        try {
            ctx.registerReceiver(recv, filter)
            networkReceiver = recv
            AppLog.i(TAG, "network receiver registered (single instance)")
            // §Б iter48: вместе с сетевыми событиями поднимаем РЕАЛЬНОЕ событие канала root.
            runCatching { registerRootReadyHook(ctx) }
                .onFailure { AppLog.w(TAG, "registerRootReadyHook failed: ${it.message}") }
        } catch (t: Throwable) {
            AppLog.e(TAG, "registerNetworkReceiver failed: ${t.message}", t)
        }
    }

    /** Один отложенный повтор по сетевому событию (без циклов: флаг single-shot). */
    @Volatile private var recheckScheduled = false

    /** Пауза перед доведением последнего намерения (iter61 §4.4). */
    internal var TTL_DESIRE_LAG_DELAY_MS: Long = 5000L

    private fun networkRecheckOnce(ctx: Context, delayMs: Long) {
        if (recheckScheduled) return
        recheckScheduled = true
        BgWorker.postDelayed("NetworkTtl.netRecheck", delayMs) {
            recheckScheduled = false
            runCatching { reapplyForNetwork(ctx) }
        }
    }

    /**
     * iter61 §4.4 — РЕАЛЬНЫЙ следующий проход к последнему намерению владельца.
     *
     * Раньше расхождение «применено ≠ желание» только логировалось (`TTL_DESIRE_LAG`): гарантии,
     * что проход действительно произойдёт, не было. Здесь проход ставится тем же ограниченным
     * механизмом, что и реакция на сеть: один раз, с задержкой, с дедупликацией.
     */
    private fun scheduleDesiredConvergence(reason: String) {
        val ctx = appCtxRef ?: return
        networkRecheckOnce(ctx, TTL_DESIRE_LAG_DELAY_MS)
        AppLog.i(TAG, "TTL_CONVERGE scheduled=1 reason=$reason delay_ms=$TTL_DESIRE_LAG_DELAY_MS")
    }

    /**
     * §5.2 iter46: пере-применение по событию сети (одно событие — один проход).
     * Факт привязывается к текущей проверке: до неё состояние не объявляется «применено».
     */
    private fun reapplyForNetwork(ctx: Context) {
        // §4.2: отложенный повтор — тот же путь. При OFF проход снимает только свои правила
        // (санация) и НИКОГДА не включает Wi-Fi; включать TTL «на всякий случай» нечего.
        val res = runner.onBackgroundTrigger("network_recheck")
        AppLog.i(TAG, "TTL_NET_REAPPLY result=${res?.request} confirmed=${res?.confirmed} " +
            "desired=${desired(ctx)} applied=${appliedState(ctx)}")
    }

    @JvmStatic fun unregisterNetworkReceiver(context: Context) {
        val ctx = context.applicationContext
        val recv = networkReceiver ?: return
        runCatching { ctx.unregisterReceiver(recv) }
        networkReceiver = null
        AppLog.i(TAG, "network receiver unregistered")
    }
}
