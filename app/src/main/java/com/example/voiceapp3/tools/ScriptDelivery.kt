package com.example.voiceapp3.tools

import java.nio.charset.StandardCharsets
import kotlin.random.Random

/**
 * iter52 §4 — ДОСТАВКА сгенерированного скрипта: проверяемая, с явными фазами.
 *
 * Что было (iter51) и почему это не годилось:
 *  • `cleanup` отправлял `rm -f '<path>' 2>/dev/null; echo RM_DONE` и считал успехом `rc=0` +
 *    наличие `RM_DONE`. В POSIX `;` код возврата — от `echo`, поэтому неудачное удаление
 *    выглядело успешным. Воспроизведено на настоящем `sh`: файл остался, `RM_DONE` напечатан,
 *    `rc=0`.
 *  • отсутствие текста `ERR_SCRIPT_UPLOAD` трактовалось как «размер сверен» — даже при
 *    timeout/обрыве, когда сверка могла не выполняться.
 *  • сверялся только РАЗМЕР: одинаковая длина не доказывает те же байты.
 *  • имя файла = 8 случайных hex без атомарного резервирования.
 *
 * Что теперь:
 *  1. **Эксклюзивное создание** файла (`set -C`, noclobber): если имя занято — берём новое,
 *     чужой/старый файл не перезаписывается и не удаляется.
 *  2. **Сверка содержимого** через POSIX `cksum` (есть в toybox/coreutils; CRC-32 считается
 *     здесь же в Kotlin, поэтому ожидаемое значение известно заранее). Нет `cksum` на прошивке
 *     → честный `content_checked=0` и сверка только размера, а не подмена на «содержимое верно».
 *  3. **Различение фаз** ([State]): не отправлено / заливка неполна (скрипт ГАРАНТИРОВАННО не
 *     запускался) / сверено и запуск передан / выполнение подтверждено terminal-файлом /
 *     ИСХОД НЕИЗВЕСТЕН (ответ потерян, запуск мог произойти).
 *  4. **Terminal-файл запуска** (`<path>.done` с `rc=N`): после потери ответа состояние читается
 *     короткой read-only командой ([reconcile]) — «не знаю» заменяется фактом, а не догадкой.
 *  5. **Повтор запрещён**, если запуск мог произойти: retry разрешён только при доказанном
 *     «скрипт не исполнялся» (явный маркер отказа ДО `sh`).
 *  6. **Удаление проверяется фактически**: `rm`, затем проверка существования; отказ виден как
 *     `leftover` и не маскируется.
 */
object ScriptDelivery {

    /** Жёсткий предел одного ADB-пакета в ветке `ROOT_5555` (`A_MAXDATA_LEGACY`). */
    const val MAX_PAYLOAD = 4096

    /** Предел «прямой» отправки (меньше лимита на запас обёртки). */
    const val DIRECT_LIMIT = 3500

    /** Верхняя граница разумного размера скрипта. */
    const val MAX_SCRIPT_BYTES = 512 * 1024

    /** Read-only /proc scan bounds; crossing any bound makes a negative result unknown. */
    const val MAX_PROC_SCAN_ENTRIES = 4096
    const val MAX_PROC_CMDLINE_BYTES = 65536
    const val MAX_PROC_TOTAL_CMDLINE_BYTES = 524288

    enum class Transport { DIRECT, UPLOAD }

    /**
     * Фаза доставки — то, что МОЖНО утверждать.
     *
     * [UPLOAD_INCOMPLETE] — доказано, что `sh` не выполнялся (маркер печатается до запуска).
     * [RUN_SENT] — содержимое сверено, команда запуска передана; ответ есть.
     * [RUN_CONFIRMED] — terminal-файл операции содержит `rc=…` (факт завершения).
     * [RUN_UNKNOWN] — ответ потерян и terminal не прочитан: запуск МОГ произойти.
     */
    enum class State {
        NOT_SENT, UPLOAD_INCOMPLETE, RUN_SENT, RUN_CONFIRMED, RUN_UNKNOWN, TOO_LARGE,

        /**
         * iter60 §6: имя, подтверждённое вызывающим (durable journal), занято чужим файлом.
         * Ничего не отправлено и НЕ отправлено под другим nonce: смена identity внутри отправки
         * сделала бы journal (путь A) ложью, а исполнение произошло бы по пути B.
         */
        COLLISION
    }

    data class Plan(
        val transport: Transport,
        val bytes: Int,
        val chunks: Int,
        val path: String,
        val cksum: Long,
        val reason: String
    ) {
        fun wire(): String =
            "transport=${transport.name.lowercase()} bytes=$bytes chunks=$chunks " +
                "cksum=$cksum path=${path.ifEmpty { "none" }}" +
                (if (reason.isEmpty()) "" else " reason=$reason")
    }

    /** Значение [Result.payloadRc], когда код возврата payload НЕ доказан. */
    const val RC_UNKNOWN: Int = Int.MIN_VALUE

    data class Result(
        val rc: Int,
        val out: String,
        val plan: Plan,
        val attempts: Int,
        val state: State,
        /** Размер сверен на устройстве (маркер с совпавшими числами). */
        val sizeChecked: Boolean,
        /** Содержимое сверено через `cksum` (а не только длина). */
        val contentChecked: Boolean,
        /** Файл остался на устройстве после попытки удаления (честный факт). */
        val leftoverPath: String,
        /** Запуск МОГ произойти (ответ потерян) — повтор запрещён. */
        val mayHaveRun: Boolean,
        /** Каким инструментом сверено содержимое: `cksum`/`md5`/`odsum`/`none`. */
        val contentKind: String = "none",
        /**
         * Файлы-свидетельства (`<path>`, `<path>.started`, `<path>.done`), оставленные на
         * устройстве при неизвестном исходе или до durable commit вызывающего. Пусто — файлов
         * свидетельства не осталось.
         */
        val evidencePath: String = "",
        /**
         * iter59 §7: код ТРАНСПОРТА (ADB/канал), а не код возврата payload.
         * `rc` выше остаётся «лучшим известным ответом», но потребитель, которому важен именно
         * payload, обязан смотреть [payloadRc]: раньше потеря ответа давала в `rc` код канала
         * (`-1`/`1`), и он неотличимо совпадал с кодом скрипта.
         */
        val transportRc: Int = -1,
        /**
         * Код возврата PAYLOAD. [RC_UNKNOWN] — НЕ доказан (не путать с `0 = успех`).
         * Источники по силе: durable `<path>.done` (readback) → маркер завершения этой попытки.
         */
        val payloadRc: Int = RC_UNKNOWN,
        /** Код взят из durable `<path>.done`, а не из stdout. */
        val rcFromDone: Boolean = false
    ) {
        /**
         * iter54 §5: `cksum`/CRC — проверка ЦЕЛОСТНОСТИ заливки, а НЕ криптографическое
         * доказательство. Это поле печатается рядом с `content_checked`, чтобы в журнале не
         * возникало впечатления «содержимое доказано криптографически».
         */
        val contentProof: String get() = when (contentKind) {
            "cksum", "odsum", "md5" -> "integrity_only_not_crypto"
            "direct_marker" -> "no_upload"
            else -> "none"
        }

        val delivered: Boolean get() = state == State.RUN_SENT || state == State.RUN_CONFIRMED
        fun wire(): String =
            "rc=$rc state=${state.name.lowercase()} ${plan.wire()} attempts=$attempts " +
                "size_checked=${if (sizeChecked) 1 else 0} " +
                "content_checked=${if (contentChecked) 1 else 0} " +
                "may_have_run=${if (mayHaveRun) 1 else 0} " +
                "content_kind=$contentKind content_proof=$contentProof " +
                "leftover=${leftoverPath.ifEmpty { "none" }} " +
                "evidence=${evidencePath.ifEmpty { "none" }}"
    }

    /**
     * iter54 §5 — ССЫЛКА НА СВИДЕТЕЛЬСТВО НА УСТРОЙСТВЕ.
     *
     * Это не «доказательство выполнения», а указание, ГДЕ искать факт: путь скрипта и его
     * служебные файлы `.started`/`.done`. Поздняя сверка ([evidenceCommand]) читает их без
     * повторного side effect.
     */
    data class EvidenceRef(
        val path: String,
        val started: String = "unknown",
        val done: String = "unknown",
        val note: String = ""
    ) {
        fun wire(): String = "evidence_path=${path.ifEmpty { "none" }} " +
            "started=${started.ifEmpty { "unknown" }} done=${done.ifEmpty { "unknown" }}" +
            (if (note.isEmpty()) "" else " note=$note")
    }

    /**
     * iter54 §5 — ИСХОД ДОСТАВКИ В ТЕРМИНАХ, КОТОРЫЕ ДОХОДЯТ ДО ПОТРЕБИТЕЛЯ.
     *
     * Проблема, которую это закрывает: `Result` жил только в `AdbClient`, а потребители
     * (звук замка, TTL) получали `Pair<rc, out>`. `RUN_UNKNOWN` при этом исчезал: «ответ
     * потерян» и «команда не выполнена» выглядели одинаково (`rc != 0`), и вызывающий код
     * мог либо повторять опасную операцию, либо заявить успех.
     *
     * Теперь у каждого потребителя есть ТРИ различимых исхода:
     *  • [NotSent] — доказано, что ни один байт не исполнялся (заливка неполна/не создана);
     *  • [Unknown] — могло исполниться, но факта нет: нужна сверка по [EvidenceRef];
     *  • [Finished] — факт завершения есть (`rc`), это НЕ доказательство нужного эффекта.
     */
    sealed interface DeliveryOutcome {
        data class NotSent(val why: String) : DeliveryOutcome

        data class Unknown(
            val operationId: String,
            val evidence: EvidenceRef,
            val why: String
        ) : DeliveryOutcome

        data class Finished(val operationId: String, val rc: Int) : DeliveryOutcome

        fun wire(): String = when (this) {
            is NotSent -> "outcome=not_sent why=$why"
            is Unknown -> "outcome=unknown op=$operationId why=$why ${evidence.wire()}"
            is Finished -> "outcome=finished op=$operationId rc=$rc"
        }
    }

    /**
     * Отображение фактов доставки в исход для потребителя.
     *
     * Правила намеренно консервативны:
     *  • `RUN_CONFIRMED` → [DeliveryOutcome.Finished] (есть rc — и только это);
     *  • `RUN_SENT` при ПРЯМОЙ отправке → тоже `Finished`: ответ транспорта в этом режиме
     *    содержит rc самого скрипта; при заливке — `Unknown` (запуск передан, но `.done` не
     *    прочитан);
     *  • `RUN_UNKNOWN` → `Unknown` с путём-свидетельством, даже если путь пуст;
     *  • всё остальное — `NotSent` (доказанное «не исполнялось»).
     */
    fun outcome(result: Result, operationId: String): DeliveryOutcome = when (result.state) {
        // iter59 §7: наружу отдаётся код PAYLOAD; если он не доказан, а состояние всё же
        // подтверждено, используется известный rc (иначе потребитель получил бы «-1» как успех).
        State.RUN_CONFIRMED -> DeliveryOutcome.Finished(
            operationId,
            if (result.payloadRc != RC_UNKNOWN) result.payloadRc else result.rc
        )
        // iter55 §5.1: «отправлено» ≠ «завершено». Terminal есть только у RUN_CONFIRMED.
        State.RUN_SENT -> DeliveryOutcome.Unknown(
            operationId, EvidenceRef(result.evidencePath.ifEmpty { result.plan.path }),
            "run_sent_terminal_not_proven"
        )
        State.RUN_UNKNOWN -> DeliveryOutcome.Unknown(
            operationId, EvidenceRef(result.evidencePath.ifEmpty { result.plan.path }),
            if (result.mayHaveRun) "stdout_lost_may_have_run" else "state_unknown"
        )
        State.UPLOAD_INCOMPLETE -> DeliveryOutcome.NotSent("upload_incomplete")
        State.TOO_LARGE -> DeliveryOutcome.NotSent("script_too_large")
        State.NOT_SENT -> DeliveryOutcome.NotSent("not_sent")
        // Коллизия — доказанное «не отправлено»: ни байта скрипта, ни запуска. Повтор допустим
        // только с НОВОЙ identity, подготовленной и записанной вызывающим.
        State.COLLISION -> DeliveryOutcome.NotSent("path_collision_requires_new_identity")
    }

    // ─────────────────────────── имена и содержимое ───────────────────────────

    fun pathFor(name: String, nonce: String): String =
        "/data/local/tmp/voiceapp3_" + sanitize(name) + "_" + sanitize(nonce) + ".sh"

    fun sanitize(s: String): String =
        s.map { if (it.isLetterOrDigit() || it == '_' || it == '-') it else '_' }.joinToString("")

    /** 16 hex вместо 8: вероятность коллизии падает на 8 порядков (и всё равно не «гарантия»). */
    fun newNonce(rnd: Random = Random.Default): String =
        (1..16).map { "0123456789abcdef"[rnd.nextInt(16)] }.joinToString("")

    /**
     * POSIX `cksum` (CRC-32, полином 0x04C11DB7, MSB-first, init 0, финальная инверсия).
     *
     * Нужен, чтобы знать ОЖИДАЕМОЕ значение и сравнить его с выводом `cksum` на устройстве:
     * одинаковая длина не доказывает одинаковые байты.
     */
    fun cksum(bytes: ByteArray): Long {
        var crc = 0L
        for (b in bytes) {
            crc = crc xor ((b.toLong() and 0xffL) shl 24)
            for (i in 0 until 8) {
                crc = if (crc and 0x80000000L != 0L) {
                    ((crc shl 1) xor 0x04C11DB7L) and 0xFFFFFFFFL
                } else {
                    (crc shl 1) and 0xFFFFFFFFL
                }
            }
        }
        // cksum дополняет CRC длиной файла (тоже MSB-first), затем инвертирует.
        var len = bytes.size.toLong()
        while (len != 0L) {
            crc = crc xor ((len and 0xffL) shl 24)
            for (i in 0 until 8) {
                crc = if (crc and 0x80000000L != 0L) {
                    ((crc shl 1) xor 0x04C11DB7L) and 0xFFFFFFFFL
                } else {
                    (crc shl 1) and 0xFFFFFFFFL
                }
            }
            len = len shr 8
        }
        return crc.inv() and 0xFFFFFFFFL
    }

    /**
     * MD5 в hex — второй по доступности инструмент (`md5sum` есть в toybox большинства прошивок).
     *
     * Нужен как fallback, когда `cksum` в системе отсутствует: молча запускать непроверенный
     * файл нельзя (iter53 §6.2.4), но и «проверки нет» — плохой ответ для звука замка.
     */
    fun md5Hex(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("MD5").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /**
     * Универсальный fallback без внешних утилит: `od -An -tu1 -v < файл | awk …`.
     *
     * Считается 32-битная полиномиальная сумма по байтам с умножением на 131 и модулем 2^32.
     * `od` и `awk` есть в toybox практически всегда. Это НЕ криптография: цель — обнаружить
     * обрезанную/подменённую заливку, а не защититься от противника.
     */
    fun odsum(bytes: ByteArray): Long {
        var s = 0L
        for (b in bytes) {
            s = (s * 131L + (b.toLong() and 0xffL)) % 4294967296L
        }
        return s
    }

    /**
     * Обёртка ПРЯМОЙ отправки: маркеры до и после скрипта.
     *
     * Зачем: без них «ответ транспорта есть» приходилось трактовать как «скрипт выполнился».
     * Маркер `VAPP_DIRECT_DONE rc=…` делает завершение фактом, а его отсутствие при потерянном
     * ответе — честной неизвестностью (iter54 §5).
     */
    fun directScript(
        script: String,
        nonce: String = newNonce(),
        terminalPath: String = ""
    ): String {
        val n = sanitize(nonce)
        if (terminalPath.isEmpty()) {
            // Compatibility path for callers without a prepared durable identity.
            return "( echo VAPP_DIRECT_STARTED_" + n + "; " + script + "\n) ; echo " +
                "\"VAPP_DIRECT_DONE_" + n + " rc=\$?\""
        }
        // Keep the exact prepared evidence path as a standalone argv token ($0) for the full
        // wrapper lifetime. A command-string substring is not process evidence.
        val body = """
            p=${'$'}0
            if [ -e "${'$'}p" ] || [ -L "${'$'}p" ] || [ -e "${'$'}p.started" ] ||
               [ -L "${'$'}p.started" ] || [ -e "${'$'}p.done" ] || [ -L "${'$'}p.done" ]; then
              echo "VAPP_DIRECT_COLLISION_${n} reason=evidence_exists"
              exit 96
            fi
            if (set -C; printf 'started=1\n' > "${'$'}p.started") 2>/dev/null; then
              _S=${'$'}(cat "${'$'}p.started" 2>/dev/null)
              _SL=${'$'}(wc -l < "${'$'}p.started" 2>/dev/null | tr -d '[:space:]')
              _SB=${'$'}(wc -c < "${'$'}p.started" 2>/dev/null | tr -d '[:space:]')
              if [ "${'$'}_S" != "started=1" ] || [ "${'$'}_SL" != "1" ] || [ "${'$'}_SB" != "10" ]; then
                echo "VAPP_DIRECT_COLLISION_${n} reason=started_readback"
                exit 96
              fi
            else
              echo "VAPP_DIRECT_COLLISION_${n} reason=started_exists"
              exit 96
            fi
            (
              echo VAPP_DIRECT_STARTED_${n}
              $script
            )
            _VRC=${'$'}?
            if (set -C; printf 'rc=%s\n' "${'$'}_VRC" > "${'$'}p.done") 2>/dev/null; then
              _D=${'$'}(cat "${'$'}p.done" 2>/dev/null)
              _DL=${'$'}(wc -l < "${'$'}p.done" 2>/dev/null | tr -d '[:space:]')
              _DB=${'$'}(wc -c < "${'$'}p.done" 2>/dev/null | tr -d '[:space:]')
              _EXPECT=${'$'}(( ${'$'}{#_D} + 1))
              if [ "${'$'}_D" = "rc=${'$'}_VRC" ] && [ "${'$'}_DL" = "1" ] && [ "${'$'}_DB" = "${'$'}_EXPECT" ]; then
                _TERM=1
              else
                _TERM=0
              fi
            else
              _TERM=0
            fi
            echo "VAPP_DIRECT_DONE_${n} rc=${'$'}_VRC"
            echo "VAPP_DIRECT_TERMINAL_${n} written=${'$'}_TERM"
            exit "${'$'}_VRC"
        """.trimIndent()
        return "sh -c " + shellQuote(body) + " " + shellQuote(terminalPath)
    }

    /**
     * Разбор прямой отправки по фактам её вывода.
     *
     * iter55 §5.1: отсутствие маркера завершения — это `RUN_UNKNOWN`, а НЕ «отправлено и
     * выполнено». Прежний код возвращал `RUN_SENT`, и `outcome` превращал его в `Finished`:
     * пустой/обрезанный ответ без единого `ERR_ADB_*` (другой код ошибки, потеря вывода,
     * завершение канала) объявлялся успешным выполнением скрипта.
     *
     * Маркер ищется вместе с НОМЕРОМ ПОПЫТКИ ([nonce]), поэтому строка маркера, напечатанная
     * самим payload или предыдущей попыткой, за terminal не принимается.
     */
    fun directResult(
        name: String,
        script: String,
        rc: Int,
        out: String,
        nonce: String = "",
        prepared: Prepared? = null
    ): Result {
        val plan = prepared?.plan ?: plan(name, script)
        val n = sanitize(nonce)
        val hasPreparedEvidence = prepared?.evidencePath?.isNotEmpty() == true
        val terminalLines = if (nonce.isEmpty()) emptyList() else
            Regex("(?m)^VAPP_DIRECT_TERMINAL_${Regex.escape(n)} written=1$")
                .findAll(out).toList()
        val termWritten = hasPreparedEvidence && terminalLines.size == 1
        val evidence = if (hasPreparedEvidence) prepared!!.evidencePath else ""
        val collision = hasPreparedEvidence && Regex(
            "(?m)^VAPP_DIRECT_COLLISION_${Regex.escape(n)} reason=[^\\r\\n]+$"
        ).containsMatchIn(out)
        val lost = out.contains("ERR_ADB_TIMEOUT") || out.contains("ERR_ADB_")
        val marker = if (nonce.isEmpty()) Regex("(?m)^VAPP_DIRECT_DONE rc=(-?\\d+)$")
        else Regex("(?m)^VAPP_DIRECT_DONE_" + Regex.escape(n) + " rc=(-?\\d+)$")
        val doneLines = marker.findAll(out).toList()
        return when {
            collision -> Result(
                rc, out, plan, 1, State.COLLISION, false, false, "", false,
                contentKind = "direct_collision", evidencePath = evidence,
                transportRc = rc, payloadRc = RC_UNKNOWN
            )
            // Prepared identities are confirmed only when the wrapper's exact .done readback
            // succeeded; an stdout DONE marker by itself is not durable evidence.
            doneLines.size == 1 && (!hasPreparedEvidence || termWritten) -> {
                val payload = doneLines.first().groupValues[1].toIntOrNull()
                Result(
                    payload ?: rc, out, plan, 1,
                    State.RUN_CONFIRMED, true, false, "", false, contentKind = "direct_marker",
                    evidencePath = evidence,
                    transportRc = rc,
                    payloadRc = payload ?: RC_UNKNOWN
                )
            }
            else -> Result(
                rc, out, plan, 1, State.RUN_UNKNOWN, false, false, "", true,
                contentKind = if (lost) "direct_none" else "direct_no_terminal",
                evidencePath = evidence,
                transportRc = rc, payloadRc = RC_UNKNOWN
            )
        }
    }

    /** Выбор транспорта по ФАКТИЧЕСКОЙ длине UTF-8. */
    fun plan(name: String, script: String, nonce: String = newNonce()): Plan {
        val bytes = script.toByteArray(StandardCharsets.UTF_8)
        return when {
            bytes.size > MAX_SCRIPT_BYTES -> Plan(
                Transport.UPLOAD, bytes.size, 0, "", 0L, "script_too_large>${MAX_SCRIPT_BYTES}"
            )
            bytes.size <= DIRECT_LIMIT -> Plan(
                Transport.DIRECT, bytes.size, 0, "", cksum(bytes), ""
            )
            else -> Plan(
                Transport.UPLOAD, bytes.size, ScriptChunker.chunks(script).size,
                pathFor(name, nonce), cksum(bytes), ""
            )
        }
    }

    // ─────────────────── iter57 §5.1: ПОДГОТОВКА ДО ОТПРАВКИ ───────────────────

    /**
     * ПОДГОТОВЛЕННАЯ доставка: имя, nonce, транспорт и ПУТЬ СВИДЕТЕЛЬСТВА известны ДО того, как
     * на устройство уйдёт первый байт.
     *
     * Зачем это отдельный тип. В iter56 потребитель (звук) писал в журнал `PLANNED` без пути
     * свидетельства, отправлял скрипт и только по возвращении `Unknown` узнавал путь — из
     * результата. Смерть процесса между отправкой и возвратом оставляла возможный старый shell
     * БЕЗ адреса, по которому его terminal можно дочитать: операция оставалась «неизвестной»
     * навсегда, а новый bind при этом мог быть отправлен.
     *
     * Теперь путь входит в [Plan] до отправки (`pathFor(name, nonce)`), потребитель сохраняет его
     * в журнале и передаёт в [com.example.voiceapp3.tools.AdbClient.executePrepared] — то есть
     * отправляется РОВНО тот nonce, чьё свидетельство записано. Повторной «скрытой» identity нет.
     */
    data class Prepared(
        val name: String,
        val nonce: String,
        val script: String,
        val plan: Plan,
        /** Durable side-effect operation: force file transport and retain all evidence files. */
        val preserveEvidence: Boolean = false
    ) {
        /**
         * Путь устройства, по которому лежит (или не лежит) свидетельство исполнения:
         * `<path>` — скрипт, `<path>.started`, `<path>.done` — terminal с `rc=`.
         *
         * Для ПРЯМОЙ отправки iter57 тоже пишет device-side `.done` (см. [directScript]):
         * раньше «прямой» путь не оставлял на устройстве ничего, и потерянный ответ нельзя было
         * разрешить иначе, чем повторной опасной отправкой.
         */
        val evidencePath: String get() = plan.path

        fun wire(): String =
            "name=$name nonce=$nonce ${plan.wire()} evidence=${evidencePath.ifEmpty { "none" }} " +
                "preserve_evidence=${if (preserveEvidence) 1 else 0}"
    }

    /** Подготовить доставку (без отправки). Один nonce на попытку и на её свидетельство. */
    fun prepare(
        name: String,
        script: String,
        nonce: String = newNonce(),
        preserveEvidence: Boolean = false
    ): Prepared {
        val safeName = sanitize(name)
        val safeNonce = sanitize(nonce)
        val plan0 = plan(safeName, script, safeNonce)
        // A durable side-effect operation must have a real, retained .sh and sidecar markers.
        // It therefore uses the collision-checked upload path even when the payload is small.
        val plan = when {
            plan0.reason.startsWith("script_too_large") -> plan0
            preserveEvidence && plan0.transport == Transport.DIRECT -> plan0.copy(
                transport = Transport.UPLOAD,
                chunks = ScriptChunker.chunks(script).size,
                path = pathFor(safeName, safeNonce)
            )
            plan0.transport == Transport.DIRECT -> plan0.copy(path = pathFor(safeName, safeNonce))
            else -> plan0
        }
        return Prepared(safeName, safeNonce, script, plan, preserveEvidence)
    }

    // ─────────────────────────── команды устройства ───────────────────────────

    /**
     * Эксклюзивное создание файла (`set -C` = noclobber).
     *
     * `CREATED` — файл наш и пуст; `EXISTS` — имя занято (чужой/старый файл): НЕ перезаписываем
     * и НЕ удаляем, берём другой nonce.
     */
    fun createCommand(path: String): String {
        val qPath = shellQuote(path)
        val qStarted = shellQuote("$path.started")
        val qDone = shellQuote("$path.done")
        return "if [ -e $qPath ] || [ -L $qPath ] || [ -e $qStarted ] || [ -L $qStarted ] || " +
            "[ -e $qDone ] || [ -L $qDone ]; then echo EXISTS; " +
            "elif (set -C; : > $qPath) 2>/dev/null; then echo CREATED; else echo EXISTS; fi"
    }

    /**
     * Verify the uploaded file, then run it. Durable operations retain the script and both
     * no-clobber markers, and keep [path] as an exact $0 argv token for the whole wrapper.
     */
    fun runCommand(
        path: String,
        expectedBytes: Int,
        expectedCksum: Long,
        expectedMd5: String = "",
        expectedOdsum: Long = -1L,
        retainEvidence: Boolean = false
    ): String {
        val odExpr = "{for(i=1;i<=NF;i++){s=(s*131+${'$'}i)%4294967296}} END{printf \"%d\\n\", s}"
        if (retainEvidence) {
            val qPath = shellQuote(path)
            val body = """
                p=${'$'}0
                if [ -L "${'$'}p" ] || [ ! -f "${'$'}p" ]; then
                  echo "ERR_SCRIPT_EVIDENCE_PATH reason=not_regular"
                  exit 99
                fi
                if [ -e "${'$'}p.started" ] || [ -L "${'$'}p.started" ] ||
                   [ -e "${'$'}p.done" ] || [ -L "${'$'}p.done" ]; then
                  echo "ERR_SCRIPT_EVIDENCE_COLLISION reason=sidecar_exists"
                  exit 96
                fi
                SZ=${'$'}(wc -c < "${'$'}p" 2>/dev/null | tr -d '[:space:]')
                echo "SCRIPT_BYTES=${'$'}SZ EXPECTED=$expectedBytes"
                if [ "${'$'}SZ" != "$expectedBytes" ]; then
                  echo "ERR_SCRIPT_UPLOAD size expected=$expectedBytes actual=${'$'}SZ"
                  exit 99
                fi
                KIND=none; GOT=none
                if command -v cksum >/dev/null 2>&1; then
                  GOT=${'$'}(cksum < "${'$'}p" 2>/dev/null | awk '{print ${'$'}1}')
                  [ -n "${'$'}GOT" ] && KIND=cksum
                fi
                if [ "${'$'}KIND" = none ] && command -v md5sum >/dev/null 2>&1; then
                  GOT=${'$'}(md5sum < "${'$'}p" 2>/dev/null | awk '{print ${'$'}1}')
                  [ -n "${'$'}GOT" ] && KIND=md5
                fi
                ${if (expectedOdsum >= 0L) "if [ \"${'$'}KIND\" = none ]; then GOT=\$(od -An -tu1 -v < \"${'$'}p\" 2>/dev/null | awk '$odExpr'); [ -n \"${'$'}GOT\" ] && KIND=odsum; fi" else ""}
                echo "SCRIPT_CONTENT_KIND=${'$'}KIND GOT=${'$'}GOT EXPECT_CS=$expectedCksum EXPECT_MD5=$expectedMd5 EXPECT_OD=${if (expectedOdsum >= 0L) expectedOdsum else -1}"
                BAD=0
                case "${'$'}KIND" in
                  cksum) [ "${'$'}GOT" = "$expectedCksum" ] || BAD=1 ;;
                  ${if (expectedMd5.isNotEmpty()) "md5) [ \"${'$'}GOT\" = \"$expectedMd5\" ] || BAD=1 ;;" else ""}
                  ${if (expectedOdsum >= 0L) "odsum) [ \"${'$'}GOT\" = \"$expectedOdsum\" ] || BAD=1 ;;" else ""}
                  *) BAD=2 ;;
                esac
                if [ "${'$'}BAD" != 0 ]; then
                  echo "ERR_SCRIPT_UPLOAD content kind=${'$'}KIND got=${'$'}GOT"
                  if [ "${'$'}BAD" = 2 ]; then exit 97; else exit 98; fi
                fi
                echo "SCRIPT_CONTENT_OK checked=1 kind=${'$'}KIND"
                if (set -C; printf 'started=1\n' > "${'$'}p.started") 2>/dev/null; then
                  _S=${'$'}(cat "${'$'}p.started" 2>/dev/null); _SRC=${'$'}?
                  _SL=${'$'}(wc -l < "${'$'}p.started" 2>/dev/null | tr -d '[:space:]')
                  _SB=${'$'}(wc -c < "${'$'}p.started" 2>/dev/null | tr -d '[:space:]')
                  if [ "${'$'}_SRC" != "0" ] || [ "${'$'}_S" != "started=1" ] ||
                     [ "${'$'}_SL" != "1" ] || [ "${'$'}_SB" != "10" ]; then
                    echo "ERR_SCRIPT_EVIDENCE_START reason=readback_mismatch"
                    exit 96
                  fi
                else
                  echo "ERR_SCRIPT_EVIDENCE_COLLISION reason=started_exists"
                  exit 96
                fi
                echo "SCRIPT_EVIDENCE_STARTED path=${'$'}p"
                sh "${'$'}p"
                RC=${'$'}?
                if (set -C; printf 'rc=%s\n' "${'$'}RC" > "${'$'}p.done") 2>/dev/null; then
                  _D=${'$'}(cat "${'$'}p.done" 2>/dev/null); _DRC=${'$'}?
                  _DL=${'$'}(wc -l < "${'$'}p.done" 2>/dev/null | tr -d '[:space:]')
                  _DB=${'$'}(wc -c < "${'$'}p.done" 2>/dev/null | tr -d '[:space:]')
                  _EXPECT=$((${'$'}{#RC} + 4))
                  if [ "${'$'}_DRC" = "0" ] && [ "${'$'}_D" = "rc=${'$'}RC" ] &&
                     [ "${'$'}_DL" = "1" ] && [ "${'$'}_DB" = "${'$'}_EXPECT" ]; then
                    TERM=1
                  else
                    TERM=0
                  fi
                else
                  TERM=0
                fi
                echo "SCRIPT_RUN_DONE rc=${'$'}RC terminal_written=${'$'}TERM"
                exit "${'$'}RC"
            """.trimIndent().replace("${'$'}", "${'$'}")
            return "sh -c " + shellQuote(body) + " " + qPath
        }

        // Generic non-durable delivery retains its existing cleanup policy.
        return "chmod 700 $path 2>/dev/null; " +
            "SZ=\$(wc -c < $path 2>/dev/null); " +
            "echo \"SCRIPT_BYTES=\$SZ EXPECTED=$expectedBytes\"; " +
            "if [ \"\$SZ\" != \"$expectedBytes\" ]; then " +
            "echo \"ERR_SCRIPT_UPLOAD size expected=$expectedBytes actual=\$SZ\"; " +
            "rm -f $path 2>/dev/null; _rmc=\$?; [ \"\$_rmc\" = 0 ] && [ ! -e $path ] && RM=1 || RM=0; " +
            "echo \"CLEANUP_PROVEN not_started=1 removed=\$RM rc=\$_rmc\"; exit 99; fi; " +
            "KIND=none; GOT=none; " +
            "if command -v cksum >/dev/null 2>&1; then " +
            "  GOT=\$(cksum < $path 2>/dev/null | awk '{print \$1}'); [ -n \"\$GOT\" ] && KIND=cksum; fi; " +
            "if [ \"\$KIND\" = none ] && command -v md5sum >/dev/null 2>&1; then " +
            "  GOT=\$(md5sum < $path 2>/dev/null | awk '{print \$1}'); [ -n \"\$GOT\" ] && KIND=md5; fi; " +
            (if (expectedOdsum >= 0L) "if [ \"\$KIND\" = none ]; then " +
                "  GOT=\$(od -An -tu1 -v < $path 2>/dev/null | awk '" + odExpr + "'); " +
                "  [ -n \"\$GOT\" ] && KIND=odsum; fi; " else "") +
            "echo \"SCRIPT_CONTENT_KIND=\$KIND GOT=\$GOT EXPECT_CS=$expectedCksum " +
            "EXPECT_MD5=$expectedMd5 EXPECT_OD=${if (expectedOdsum >= 0L) expectedOdsum else -1}\"; " +
            "BAD=0; " +
            "case \"\$KIND\" in " +
            "  cksum) [ \"\$GOT\" != \"$expectedCksum\" ] && BAD=1 ;; " +
            (if (expectedMd5.isNotEmpty()) "  md5) [ \"\$GOT\" != \"$expectedMd5\" ] && BAD=1 ;; " else "") +
            (if (expectedOdsum >= 0L) "  odsum) [ \"\$GOT\" != \"$expectedOdsum\" ] && BAD=1 ;; " else "") +
            "  *) BAD=2 ;; " +
            "esac; " +
            "if [ \"\$BAD\" != 0 ]; then " +
            "  echo \"ERR_SCRIPT_UPLOAD content kind=\$KIND got=\$GOT expect=$expectedCksum/$expectedMd5/" +
            "${if (expectedOdsum >= 0L) expectedOdsum else -1} \"; " +
            "  rm -f $path 2>/dev/null; _rmc=\$?; [ \"\$_rmc\" = 0 ] && [ ! -e $path ] && RM=1 || RM=0; " +
            "  echo \"CLEANUP_PROVEN not_started=1 removed=\$RM rc=\$_rmc\"; " +
            "  if [ \"\$BAD\" = 2 ]; then exit 97; else exit 98; fi; fi; " +
            "echo \"SCRIPT_CONTENT_OK checked=1 kind=\$KIND\"; " +
            "echo \"started=1\" > $path.started 2>/dev/null; " +
            "sh $path; RC=\$?; echo \"rc=\$RC\" > $path.done 2>/dev/null; " +
            "echo \"SCRIPT_RUN_DONE rc=\$RC\"; rm -f $path 2>/dev/null; exit \$RC"
    }

    /**
     * Удаление с ДОКАЗАТЕЛЬСТВОМ: код возврата `rm` и фактическая проверка существования.
     *
     * `withTerminal=false` удаляет ТОЛЬКО скрипт и его служебные файлы, но не `<path>.done`:
     * terminal — свидетельство исхода, и уничтожать его можно лишь там, где исход уже прочитан
     * и учтён (iter53 §6.2.3).
     */
    fun cleanCommand(path: String, withTerminal: Boolean = true): String {
        val targets = if (withTerminal) "$path $path.done $path.started" else "$path $path.started"
        val check = if (withTerminal)
            "[ -e $path ] || [ -e $path.done ] || [ -e $path.started ]"
        else "[ -e $path ]"
        return "rm -f $targets 2>/dev/null; RMC=\$?; " +
            "if $check; then echo \"RM_FAIL rc=\$RMC exists=1\"; else echo \"RM_OK rc=\$RMC exists=0\"; fi"
    }

    /** Read-only evidence read plus an exact NUL-delimited argv scan. */
    fun evidenceCommand(
        path: String,
        procRoot: String = "/proc",
        maxEntries: Int = MAX_PROC_SCAN_ENTRIES,
        maxCmdlineBytes: Int = MAX_PROC_CMDLINE_BYTES,
        maxTotalCmdlineBytes: Int = MAX_PROC_TOTAL_CMDLINE_BYTES
    ): String {
        val qPath = shellQuote(path)
        val qStarted = shellQuote("$path.started")
        val qDone = shellQuote("$path.done")
        val parentPath = path.substringBeforeLast('/', ".").ifEmpty { "/" }
        val qParent = shellQuote(parentPath)
        val qProcRoot = shellQuote(procRoot)
        val limit = maxEntries.coerceIn(1, MAX_PROC_SCAN_ENTRIES)
        val byteLimit = maxCmdlineBytes.coerceIn(1, MAX_PROC_CMDLINE_BYTES)
        val totalByteLimit = maxTotalCmdlineBytes.coerceIn(1, MAX_PROC_TOTAL_CMDLINE_BYTES)
        return """
            p=$qPath
            parent=$qParent
            if [ -L $qStarted ]; then
              STARTED=unknown
            elif [ -e $qStarted ]; then
              if [ ! -f $qStarted ] || [ ! -r $qStarted ]; then STARTED=unknown
              else
                _S=${'$'}(cat $qStarted 2>/dev/null); _SRC=${'$'}?
                _SL=${'$'}(wc -l < $qStarted 2>/dev/null | tr -d '[:space:]')
                _SB=${'$'}(wc -c < $qStarted 2>/dev/null | tr -d '[:space:]')
                if [ "${'$'}_SRC" = "0" ] && [ "${'$'}_S" = "started=1" ] &&
                   [ "${'$'}_SL" = "1" ] && [ "${'$'}_SB" = "10" ]; then STARTED=1
                else STARTED=unknown; fi
              fi
            elif [ -d ${'$'}parent ] && [ -r ${'$'}parent ] && [ -x ${'$'}parent ]; then
              STARTED=0
            else STARTED=unknown; fi

            if [ -L $qDone ]; then
              DONE=unknown
            elif [ -e $qDone ]; then
              if [ ! -f $qDone ] || [ ! -r $qDone ]; then DONE=unknown
              else
                _D=${'$'}(awk 'NR == 1 && ${'$'}0 ~ /^rc=-?[0-9]+${'$'}/ { value=${'$'}0; next }
                  { bad=1 }
                  END { if (NR == 1 && bad != 1 && value != "") print value; else exit 1 }' $qDone 2>/dev/null)
                _DRC=${'$'}?
                _DL=${'$'}(wc -l < $qDone 2>/dev/null | tr -d '[:space:]')
                _DB=${'$'}(wc -c < $qDone 2>/dev/null | tr -d '[:space:]')
                _EXPECT=$((${'$'}{#_D} + 1))
                if [ "${'$'}_DRC" = "0" ] && [ "${'$'}_DL" = "1" ] &&
                   [ "${'$'}_DB" = "${'$'}_EXPECT" ]; then DONE=${'$'}_D
                else DONE=malformed; fi
              fi
            elif [ -d ${'$'}parent ] && [ -r ${'$'}parent ] && [ -x ${'$'}parent ]; then
              DONE=
            else DONE=unknown; fi

            if [ -L $qPath ]; then PRESENT=unknown
            elif [ -f $qPath ]; then PRESENT=1
            elif [ -e $qPath ]; then PRESENT=unknown
            elif [ -d ${'$'}parent ] && [ -r ${'$'}parent ] && [ -x ${'$'}parent ]; then PRESENT=0
            else PRESENT=unknown; fi
            echo "DONE=${'$'}DONE"
            echo "STARTED=${'$'}STARTED"
            echo "PRESENT=${'$'}PRESENT"

            root=$qProcRoot
            self=${'$'}${'$'}
            active=0; scanned=0; unreadable=0; limited=0; total_bytes=0
            root_readable=0; target_hex=; target_hex_rc=1
            if [ -d "${'$'}root" ] && [ -r "${'$'}root" ] && [ -x "${'$'}root" ]; then root_readable=1; fi
            target_hex=${'$'}(printf '%s' "${'$'}p" | od -An -v -tx1 2>/dev/null | tr -d '[:space:]')
            target_hex_rc=${'$'}?
            if [ "${'$'}target_hex_rc" != "0" ] || [ -z "${'$'}target_hex" ]; then unreadable=${'$'}((unreadable+1)); fi
            if [ "${'$'}root_readable" = "1" ]; then
              for d in "${'$'}root"/[0-9]*; do
                pid=${'$'}{d##*/}
                case "${'$'}pid" in ''|*[!0-9]*) continue ;; esac
                [ "${'$'}pid" = "${'$'}self" ] && continue
                if [ ! -d "${'$'}d" ]; then
                  if [ -e "${'$'}d" ] || [ -L "${'$'}d" ]; then unreadable=${'$'}((unreadable+1)); fi
                  continue
                fi
                if [ "${'$'}scanned" -ge "$limit" ]; then limited=1; break; fi
                scanned=${'$'}((scanned+1))
                f="${'$'}d/cmdline"
                if [ -L "${'$'}f" ] || [ ! -e "${'$'}f" ] || [ ! -r "${'$'}f" ]; then
                  if [ -d "${'$'}d" ]; then unreadable=${'$'}((unreadable+1)); fi
                  continue
                fi
                cmd_bytes=${'$'}(wc -c < "${'$'}f" 2>/dev/null | tr -d '[:space:]')
                case "${'$'}cmd_bytes" in ''|*[!0-9]*) unreadable=${'$'}((unreadable+1)); continue ;; esac
                if [ "${'$'}cmd_bytes" -gt "$byteLimit" ]; then unreadable=${'$'}((unreadable+1)); continue; fi
                next_total=${'$'}((total_bytes + cmd_bytes))
                if [ "${'$'}next_total" -gt "$totalByteLimit" ]; then limited=1; break; fi
                total_bytes=${'$'}next_total
                cmd_hex=${'$'}(od -An -v -tx1 "${'$'}f" 2>/dev/null); od_rc=${'$'}?
                if [ "${'$'}od_rc" != "0" ]; then
                  if [ -d "${'$'}d" ]; then unreadable=${'$'}((unreadable+1)); fi
                  continue
                fi
                token=; found=0; bad_hex=0
                for byte in ${'$'}cmd_hex; do
                  case "${'$'}byte" in
                    00)
                      if [ "${'$'}token" = "${'$'}target_hex" ]; then found=1; fi
                      token=
                      ;;
                    [0123456789abcdef][0123456789abcdef]) token="${'$'}{token}${'$'}byte" ;;
                    *) bad_hex=1; break ;;
                  esac
                done
                if [ "${'$'}bad_hex" = "0" ] && [ -n "${'$'}token" ] &&
                   [ "${'$'}token" = "${'$'}target_hex" ]; then found=1; fi
                if [ "${'$'}found" = "1" ]; then active=1; break; fi
                if [ "${'$'}bad_hex" = "1" ] || [ -n "${'$'}token" ]; then
                  unreadable=${'$'}((unreadable+1))
                fi
              done
            else
              unreadable=${'$'}((unreadable+1))
            fi
            if [ "${'$'}active" = "1" ]; then
              echo "PROCESS_SCAN=active_found"
            elif [ "${'$'}root_readable" = "1" ] && [ "${'$'}unreadable" = "0" ] &&
                 [ "${'$'}limited" = "0" ] && [ "${'$'}scanned" -gt "0" ]; then
              echo "PROCESS_SCAN=complete"
            else
              echo "PROCESS_SCAN=incomplete"
            fi
            echo "ACTIVE=${'$'}active SCANNED=${'$'}scanned UNREADABLE=${'$'}unreadable LIMITED=${'$'}limited"
        """.trimIndent().replace("${'$'}", "${'$'}")
    }

    /** POSIX shell quoting for paths read from a journal. */
    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    /** Read-only terminal read: only the exact, one-line no-clobber `.done` format is accepted. */
    fun doneCommand(path: String): String {
        val qPath = shellQuote(path)
        val qDone = shellQuote("$path.done")
        return """
            d=$qDone
            if [ -L "${'$'}d" ]; then DONE=unknown
            elif [ -f "${'$'}d" ] && [ -r "${'$'}d" ]; then
              _D=${'$'}(awk 'NR == 1 && ${'$'}0 ~ /^rc=-?[0-9]+${'$'}/ { value=${'$'}0; next }
                { bad=1 }
                END { if (NR == 1 && bad != 1 && value != "") print value; else exit 1 }' "${'$'}d" 2>/dev/null)
              _DRC=${'$'}?
              _DL=${'$'}(wc -l < "${'$'}d" 2>/dev/null | tr -d '[:space:]')
              _DB=${'$'}(wc -c < "${'$'}d" 2>/dev/null | tr -d '[:space:]')
              _EXPECT=${'$'}(( ${'$'}{#_D} + 1))
              if [ "${'$'}_DRC" = "0" ] && [ "${'$'}_DL" = "1" ] &&
                 [ "${'$'}_DB" = "${'$'}_EXPECT" ]; then DONE=${'$'}_D
              else DONE=malformed; fi
            elif [ -e "${'$'}d" ]; then DONE=unknown
            else DONE=none; fi
            echo "DONE=${'$'}DONE"
            p=$qPath
            if [ -L "${'$'}p" ]; then PRESENT=unknown
            elif [ -f "${'$'}p" ]; then PRESENT=1
            elif [ -e "${'$'}p" ]; then PRESENT=unknown
            else PRESENT=0; fi
            echo "PRESENT=${'$'}PRESENT"
        """.trimIndent().replace("${'$'}", "${'$'}")
    }

    // ─────────────────────────── доставка ───────────────────────────

    fun deliver(
        name: String,
        script: String,
        timeoutMs: Int,
        expectRoot: Boolean,
        exec: (String, Int, Boolean) -> Pair<Int, String>,
        tries: Int = 3,
        nonce: String = newNonce(),
        /** Keep the terminal until the caller durably commits its operation journal. */
        preserveEvidenceOnSuccess: Boolean = false
    ): Result {
        val durableEvidence = preserveEvidenceOnSuccess
        val prepared = prepare(name, script, nonce, preserveEvidence = durableEvidence)
        val plan = prepared.plan
        if (plan.reason.startsWith("script_too_large")) {
            return Result(1, "ERR_SCRIPT_TOO_LARGE: bytes=${plan.bytes} limit=$MAX_SCRIPT_BYTES",
                plan, 0, State.TOO_LARGE, false, false, "", false,
                transportRc = 1, payloadRc = RC_UNKNOWN)
        }
        if (plan.transport == Transport.DIRECT) {
            // iter54 §5: прямая отправка тоже несёт маркеры начала/завершения — иначе
            // «ответ есть» выдавалось за «скрипт выполнился».
            // Один номер попытки и для маркера, и для разбора: terminal принадлежит ИМЕННО ей.
            val (rc, out) = exec(directScript(script, nonce), timeoutMs, expectRoot)
            return directResult(name, script, rc, out, nonce)
        }

        var lastRc = 1
        var lastOut = ""
        var attempts = 0
        var path = plan.path

        for (attempt in 1..tries) {
            attempts = attempt
            // 1) Эксклюзивное создание. iter60 §6: имя НЕ меняется внутри отправки.
            //
            // Дефект iter59 (`:582–591`): при `EXISTS` здесь генерировался НОВЫЙ nonce, и скрипт
            // исполнялся по пути, которого нет в durable журнале вызывающего (там записан путь A).
            // Свидетельство тогда указывало не туда, а «исход неизвестен» становился неразрешимым.
            // Правильное разделение: caller готовит B (prepare B → journal B → upload B), а
            // отправка A честно сообщает COLLISION и НИЧЕГО не делает.
            val (rcCreate, outCreate) = exec(createCommand(path), 8000, expectRoot)
            val created = rcCreate == 0 && outCreate.contains("CREATED")
            if (!created && outCreate.contains("EXISTS")) {
                // Ни upload, ни run: чужая запись не тронута, новых файлов не появилось.
                return Result(
                    rc = rcCreate, out = "ERR_SCRIPT_PATH_COLLISION: $outCreate",
                    plan = plan.copy(path = path), attempts = attempt,
                    state = State.COLLISION, sizeChecked = false, contentChecked = false,
                    leftoverPath = path, mayHaveRun = false,
                    contentKind = "path_collision", evidencePath = path,
                    transportRc = rcCreate, payloadRc = RC_UNKNOWN
                )
            }
            if (!created) {
                lastRc = rcCreate
                lastOut = "ERR_SCRIPT_UPLOAD_CREATE: $outCreate"
                continue
            }

            // 2) Заливка чанками. Любой отказ — скрипт НЕ запускался (файла целиком нет).
            var chunkFailed = false
            for (c in ScriptChunker.chunks(script)) {
                val (rcChunk, outChunk) = exec(ScriptChunker.chunkCommand(path, c), 15000, expectRoot)
                if (rcChunk != 0) {
                    lastRc = rcChunk
                    lastOut = "ERR_SCRIPT_CHUNK: $outChunk"
                    chunkFailed = true
                    break
                }
            }
            if (chunkFailed) {
                if (durableEvidence) {
                    return Result(
                        rc = lastRc, out = lastOut, plan = plan.copy(path = path), attempts = attempt,
                        state = State.UPLOAD_INCOMPLETE, sizeChecked = false, contentChecked = false,
                        leftoverPath = path, mayHaveRun = false, contentKind = "chunk_incomplete",
                        evidencePath = path, transportRc = lastRc, payloadRc = RC_UNKNOWN
                    )
                }
                cleanup(path, exec, expectRoot)
                continue
            }

            // 3) Сверка + запуск. Ответ мог потеряться ПОСЛЕ запуска — это отдельная фаза.
            val bytes = script.toByteArray(StandardCharsets.UTF_8)
            val (rcRun, outRun) = exec(
                runCommand(path, plan.bytes, plan.cksum, md5Hex(bytes), odsum(bytes),
                    retainEvidence = durableEvidence),
                timeoutMs + 15000, expectRoot
            )
            lastRc = rcRun
            lastOut = outRun
            val noRunMarker = Regex(
                "(?m)^ERR_SCRIPT_(?:UPLOAD|EVIDENCE_(?:START|COLLISION|PATH))(?:\\s+[^\\r\\n]*)?$"
            ).containsMatchIn(outRun)
            val startedLine = Regex("(?m)^SCRIPT_EVIDENCE_STARTED path=${Regex.escape(path)}$")
                .containsMatchIn(outRun)
            val runDoneLine = Regex("(?m)^SCRIPT_RUN_DONE rc=-?\\d+ terminal_written=[01]$")
                .containsMatchIn(outRun)
            val explicitNoRun = when {
                !noRunMarker || startedLine || runDoneLine -> false
                durableEvidence -> {
                    // stdout is not authority: a payload can print an error-looking line, and a
                    // partial response can lose the wrapper's earlier markers. For durable LOCK_SOUND,
                    // accept NotSent only after read-only evidence proves no start and a complete
                    // negative /proc scan; unreadable/missing evidence stays Unknown.
                    if (rcRun !in 96..99 || outRun.contains("ERR_ADB_")) false
                    else {
                        val facts = runCatching {
                            val (readRc, readOut) = exec(evidenceCommand(path), 8000, false)
                            if (readRc != 0 || readOut.contains("ERR_")) null
                            else LockOp.parseEvidence(readOut)
                        }.getOrNull()
                        facts?.let {
                            it.startedMark == LockOp.StartedMark.ABSENT &&
                                it.processActive == false && !it.terminalProven
                        } == true
                    }
                }
                else -> !outRun.contains("SCRIPT_CONTENT_OK checked=1")
            }
            val sizeMarker = Regex("SCRIPT_BYTES=(\\d+) EXPECTED=(\\d+)").find(outRun)
            val sizeOk = sizeMarker != null &&
                sizeMarker.groupValues[1] == sizeMarker.groupValues[2]
            val contentKind = Regex("SCRIPT_CONTENT_KIND=(\\w+)").find(outRun)
                ?.groupValues?.get(1) ?: "none"
            val contentOk = outRun.contains("SCRIPT_CONTENT_OK checked=1")

            if (explicitNoRun) {
                // Durable LOCK_SOUND keeps even proven-not-started files as evidence. A retry
                // needs a new caller-owned identity; this prepared path is never overwritten.
                if (durableEvidence) {
                    return Result(
                        rc = rcRun, out = outRun, plan = plan.copy(path = path), attempts = attempt,
                        state = State.UPLOAD_INCOMPLETE, sizeChecked = sizeOk, contentChecked = false,
                        leftoverPath = path, mayHaveRun = false, contentKind = contentKind,
                        evidencePath = path, transportRc = rcRun, payloadRc = RC_UNKNOWN
                    )
                }
                // Generic non-durable delivery retains its existing verified cleanup policy.
                val cleaned = cleanup(path, exec, expectRoot)
                if (!outRun.contains("CLEANUP_PROVEN") || cleaned.isNotEmpty()) {
                    // Удаление не доказано (или маркера нет): файл остаётся свидетельством.
                    return Result(
                        rc = rcRun, out = outRun, plan = plan.copy(path = path), attempts = attempt,
                        state = State.UPLOAD_INCOMPLETE, sizeChecked = sizeOk,
                        contentChecked = false, leftoverPath = cleaned, mayHaveRun = false,
                        contentKind = contentKind, evidencePath = if (cleaned.isEmpty()) "" else path,
                        transportRc = rcRun, payloadRc = RC_UNKNOWN
                    )
                }
                continue
            }
            if (durableEvidence) {
                // For LOCK_SOUND, stdout can contain payload-authored marker-looking lines.
                // The payload rc is accepted only from the exact, read-only `.done` readback.
                val durableRc = reconcile(path, exec, expectRoot)
                if (durableRc != null) {
                    return Result(
                        rc = durableRc, out = outRun, plan = plan.copy(path = path), attempts = attempt,
                        state = State.RUN_CONFIRMED, sizeChecked = sizeOk, contentChecked = contentOk,
                        leftoverPath = "", mayHaveRun = false, contentKind = contentKind,
                        evidencePath = path, transportRc = rcRun, payloadRc = durableRc, rcFromDone = true
                    )
                }
                return Result(
                    rc = rcRun, out = outRun, plan = plan.copy(path = path), attempts = attempt,
                    state = State.RUN_UNKNOWN, sizeChecked = sizeOk, contentChecked = contentOk,
                    leftoverPath = "", mayHaveRun = true, contentKind = contentKind,
                    evidencePath = path, transportRc = rcRun, payloadRc = RC_UNKNOWN
                )
            }
            if (outRun.contains("SCRIPT_CONTENT_OK") && sizeOk) {
                val finished = Regex("SCRIPT_RUN_DONE rc=(-?\\d+)").find(outRun)
                if (finished != null) {
                    // У потребителя с durable-журналом terminal должен пережить возврат из этой
                    // функции: crash до записи DONE тогда разрешается по сохранённому .done.
                    val leftover = if (preserveEvidenceOnSuccess) "" else cleanup(path, exec, expectRoot)
                    return Result(
                        rc = finished.groupValues[1].toIntOrNull() ?: rcRun,
                        out = outRun, plan = plan.copy(path = path), attempts = attempt,
                        state = State.RUN_CONFIRMED, sizeChecked = true, contentChecked = contentOk,
                        leftoverPath = leftover, mayHaveRun = false,
                        contentKind = contentKind,
                        evidencePath = if (preserveEvidenceOnSuccess || leftover.isNotEmpty()) path else "",
                        transportRc = rcRun,
                        payloadRc = finished.groupValues[1].toIntOrNull() ?: RC_UNKNOWN
                    )
                }
                // Запуск начался, но `SCRIPT_RUN_DONE` не доехал: сначала read-only сверка.
                val rec = reconcile(path, exec, expectRoot)
                if (rec != null) {
                    val leftover = if (preserveEvidenceOnSuccess) "" else cleanup(path, exec, expectRoot)
                    return Result(
                        rc = rec, out = outRun, plan = plan.copy(path = path), attempts = attempt,
                        state = State.RUN_CONFIRMED, sizeChecked = true, contentChecked = contentOk,
                        leftoverPath = leftover, mayHaveRun = false,
                        contentKind = contentKind,
                        evidencePath = if (preserveEvidenceOnSuccess || leftover.isNotEmpty()) path else "",
                        transportRc = rcRun, payloadRc = rec, rcFromDone = true
                    )
                }
                // iter53 §6.2.2: исход НЕИЗВЕСТЕН — свидетельства НЕ удаляются.
                return Result(
                    rc = rcRun, out = outRun, plan = plan.copy(path = path), attempts = attempt,
                    state = State.RUN_UNKNOWN, sizeChecked = true, contentChecked = contentOk,
                    leftoverPath = "", mayHaveRun = true,
                    contentKind = contentKind, evidencePath = path,
                    transportRc = rcRun, payloadRc = RC_UNKNOWN
                )
            }
            // Ни маркера содержимого, ни явного отказа: ответ потерян. Запуск МОГ произойти.
            val reconciled = reconcile(path, exec, expectRoot)
            if (reconciled != null) {
                // Исход доказан terminal-файлом. Для caller с durable-журналом сохраняем
                // свидетельство до его commit; остальные потребители чистят по-прежнему.
                val leftover = if (preserveEvidenceOnSuccess) "" else cleanup(path, exec, expectRoot)
                return Result(
                    rc = reconciled, out = outRun, plan = plan.copy(path = path), attempts = attempt,
                    state = State.RUN_CONFIRMED, sizeChecked = sizeOk, contentChecked = false,
                    leftoverPath = leftover, mayHaveRun = false,
                    contentKind = contentKind,
                    evidencePath = if (preserveEvidenceOnSuccess || leftover.isNotEmpty()) path else "",
                    transportRc = rcRun, payloadRc = reconciled, rcFromDone = true
                )
            }
            // iter53 §6.2.2: `cleanup` здесь БОЛЬШЕ НЕ ВЫЗЫВАЕТСЯ. Скрипт и terminal остаются на
            // устройстве: удалённый shell мог стартовать позже, а `.done` мог появиться уже после
            // нашей попытки. Поздняя сверка ([evidenceCommand]) разрешит исход без повторного
            // side effect.
            return Result(
                rc = rcRun, out = outRun, plan = plan.copy(path = path), attempts = attempt,
                state = State.RUN_UNKNOWN, sizeChecked = sizeOk, contentChecked = contentOk,
                leftoverPath = "", mayHaveRun = true,
                contentKind = contentKind, evidencePath = path,
                transportRc = rcRun, payloadRc = RC_UNKNOWN
            )
        }
        // Ни одна попытка не дошла до запуска: это ДОКАЗАННЫЙ «не отправлено/не запущено».
        // LOCK_SOUND never deletes a prepared identity, even when no run was possible.
        val leftover = if (durableEvidence) "" else cleanup(path, exec, expectRoot)
        return Result(lastRc, lastOut, plan.copy(path = path), attempts,
            State.UPLOAD_INCOMPLETE, false, false,
            if (durableEvidence) path else leftover, false,
            evidencePath = if (durableEvidence || leftover.isNotEmpty()) path else "",
            transportRc = lastRc, payloadRc = RC_UNKNOWN)
    }

    /**
     * Прочитать terminal-файл запуска. `null` — файла нет или прочитать нельзя (НЕ «не выполнено»).
     */
    fun reconcile(
        path: String,
        exec: (String, Int, Boolean) -> Pair<Int, String>,
        expectRoot: Boolean
    ): Int? {
        val r = runCatching { exec(doneCommand(path), 8000, expectRoot) }.getOrNull() ?: return null
        if (r.first != 0 || r.second.contains("ERR_")) return null
        val fields = Regex("(?m)^DONE=([^\\r\\n]*)$").findAll(r.second).toList()
        if (fields.size != 1) return null
        val value = fields.single().groupValues[1]
        if (!Regex("^rc=-?\\d+$").matches(value)) return null
        return value.removePrefix("rc=").toIntOrNull()
    }

    /** Удалить ТОЛЬКО свои файлы; без доказательства удаления вернуть путь как leftover. */
    private fun cleanup(
        path: String,
        exec: (String, Int, Boolean) -> Pair<Int, String>,
        expectRoot: Boolean,
        withTerminal: Boolean = true
    ): String {
        val r = runCatching { exec(cleanCommand(path, withTerminal), 8000, expectRoot) }.getOrNull()
            ?: return path
        if (r.first != 0) return path
        return if (r.second.contains("RM_OK")) "" else path
    }
}
