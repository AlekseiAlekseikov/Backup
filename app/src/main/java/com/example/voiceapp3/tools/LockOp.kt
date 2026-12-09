package com.example.voiceapp3.tools

/**
 * iter51 §3.2/§3.3 — доказательство применения звука замка и журнал операции ДО side effect.
 *
 * Два дефекта, которые закрывает этот модуль:
 *
 * 1. **`applied` при «одна цель verified, вторая unknown».** На HEAD `LockSound` требовал лишь
 *    «есть хотя бы один `MOUNTED_OK`» и сравнивал число ФАКТОВ (`MOUNT_FACT` приходит и со
 *    состоянием `unverified`/`unknown`) с числом целей. Две цели, одна из которых не проверена,
 *    давали `complete=true` — то есть интерфейс и реестр заявляли применение, которого никто не
 *    доказал. Здесь доказательство строится ПО КАЖДОЙ цели: ровно один факт на ожидаемую цель,
 *    состояние `verified`, и ни одной лишней/дублированной цели.
 *
 * 2. **Отсутствие записи об операции до необратимого действия.** Реестр пополнялся уже ПОСЛЕ
 *    `mount`, поэтому потеря ответа/смерть процесса оставляли реально созданные слои без учёта.
 *    Здесь операция (id, поколение, желание, stage, точный набор целей) сериализуется и
 *    записывается ДО отправки bind; если запись не подтверждена чтением, bind не отправляется.
 *
 * Чего модуль НЕ обещает: `writeText` без `fsync` не переживает отключение питания — это
 * записано и в отчёте; журнал не отменяет уже отправленный shell и не превращает
 * «неизвестно» в «применено».
 */
internal object LockOp {

    /** Состояния операции. `UNDEFINED` — ответ потерян/процесс умер: нужна сверка, не успех. */
    enum class State { PLANNED, DONE, UNDEFINED, FAILED }

    /**
     * iter61 §5.1 — ТИПИЗИРОВАННАЯ метка старта. Строка `started` из свидетельства не является
     * решением: `evidenceCommand` печатает `STARTED=0`, когда файла `.started` нет, `STARTED=1`,
     * когда он есть, и НЕ печатает строку вовсе, если команда не выполнилась. Три разных факта:
     *  - [PRESENT] — файл `.started` есть ⇒ исполнение начиналось;
     *  - [ABSENT]  — команда ответила `0` ⇒ файла `.started` НЕТ (это факт о файле);
     *  - [UNKNOWN] — строки нет/значение не `0`/`1` ⇒ свидетельство не прочитано.
     *
     * Отсутствие `.started` само по себе НЕ доказывает, что отправки не было: файл мог быть
     * убран. Доказательство «не отправляли» даёт ТОЛЬКО durable-фаза журнала
     * (`restore_prepared` — до передачи транспорту, `restore_not_sent:*` — исход слоя доставки);
     * отсутствие следов используется лишь как СВЕРКА и при противоречии блокирует.
     */
    enum class StartedMark { PRESENT, ABSENT, UNKNOWN }

    /** Факты, прочитанные из свидетельства доставки (read-only, без мутаций). */
    data class EvidenceFacts(
        val started: String,
        val done: String,
        val scriptPresent: Boolean,
        /** `done` содержит `rc=<число>` → запуск ДОКАЗАННО завершился. */
        val terminalProven: Boolean
    ) {
        val startedMark: StartedMark
            get() = when (started) {
                "1" -> StartedMark.PRESENT
                "0" -> StartedMark.ABSENT
                else -> StartedMark.UNKNOWN
            }

        fun wire(): String = "started=$started done=$done script=$scriptPresent " +
            "terminal=$terminalProven mark=${startedMark.name.lowercase()}"
    }

    /**
     * iter55 §5.2: РАЗБОР read-only свидетельства ([com.example.voiceapp3.tools.ScriptDelivery.evidenceCommand]).
     *
     * `null` — свидетельство не прочитано (нет полей/нет файлов-ответов): тогда исход остаётся
     * `Unknown`, а не превращается в «всё в порядке». `terminalProven` — только при `rc=<число>`
     * в `.done`: пустой/битый `.done` терминалом не считается.
     */
    fun parseEvidence(out: String?): EvidenceFacts? {
        if (out.isNullOrBlank()) return null
        if (!out.contains("STARTED=") && !out.contains("DONE=")) return null
        val started = Regex("STARTED=(\\S*)").find(out)?.groupValues?.get(1).orEmpty()
        val done = Regex("DONE=(.*)").find(out)?.groupValues?.get(1)?.trim().orEmpty()
        val present = Regex("PRESENT=(\\d)").find(out)?.groupValues?.get(1) == "1"
        return EvidenceFacts(
            started = started.ifEmpty { "unknown" },
            done = done.ifEmpty { "none" },
            scriptPresent = present,
            terminalProven = Regex("rc=-?\\d+").containsMatchIn(done)
        )
    }

    /**
     * iter55 §7.1 — МОЖНО ЛИ ОТПРАВЛЯТЬ НОВЫЙ bind.
     *
     * iter54 возвращала из сверки `Boolean` «была ли незавершённая операция», и вызывающий код
     * (production!) этот результат игнорировал. Из-за этого несовместимый bind отправлялся даже
     * при нечитаемом/повреждённом журнале и при неизвестном исходе прошлой операции: старый
     * shell мог выполниться позже и наложить свой слой поверх нового.
     *
     * Три состояния вместо булева флага:
     *  • [Ready]    — история прочитана, незавершённых/конфликтующих операций нет;
     *  • [Pending]  — исход прошлой операции ещё не доказан: bind НЕ отправляется, нужна
     *                 повторная read-only сверка (событие/повтор), свидетельство сохраняется;
     *  • [Conflict] — журнал/слой обычно блокирует действие. Узкое исключение: если ВСЕ
     *                 незавершённые операции — `late_shell_possible`, разрешается только НОВАЯ
     *                 отдельная bind-операция; старые операции остаются UNDEFINED со своим
     *                 evidence до фактического terminal-свидетельства.
     */
    sealed interface SoundRecovery {
        data object Ready : SoundRecovery

        data class Pending(val reason: String, val evidence: String = "") : SoundRecovery

        data class Conflict(
            val reason: String,
            /** Только операции late-shell, которые можно оставить отдельными от нового bind. */
            val lateShellOps: List<String> = emptyList()
        ) : SoundRecovery

        fun wire(): String = when (this) {
            is Ready -> "recovery=ready"
            is Pending -> "recovery=pending reason=$reason" +
                (if (evidence.isEmpty()) "" else " evidence=$evidence")
            is Conflict -> "recovery=conflict reason=$reason" +
                (if (lateShellOps.isEmpty()) "" else
                    " separate_bind=allowed old_ops=${lateShellOps.joinToString(",")}")
        }

        /** Старое правило: обычная сходимость разрешена только после полностью Ready. */
        val mayBind: Boolean get() = this is Ready

        /**
         * Разрешена ли обычная отправка или строго отдельная новая bind-операция.
         * Это НЕ закрывает старые операции и не меняет их evidence/state.
         */
        val mayStartDistinctBind: Boolean get() = this is Ready ||
            (this is Conflict && lateShellOps.isNotEmpty())
    }

    /**
     * Запись операции.
     *
     * @param targets точный набор целей, прочитанный ДО монтирования (не догадка по глобу).
     */
    data class BindOp(
        val id: String,
        val gen: Long,
        val desired: Boolean,
        val stage: String,
        val targets: List<String>,
        val state: State,
        val reason: String = "",
        /**
         * iter55 §5.2/§7.1: путь-свидетельство доставки (`VAPP_*` скрипт и его `.started`/`.done`).
         *
         * Нужен, чтобы после рестарта процесса исход `Unknown` можно было дочитать read-only, а
         * не «забыть»: раньше свидетельство упоминалось только в строке лога и в журнале не
         * сохранялось вовсе.
         */
        val evidence: String = "",
        /**
         * iter57 §5.3 — свидетельство ПОСЛЕДНЕГО отправленного restore этой операции.
         *
         * Restore — тоже shell с side effect (`umount`). Если его ответ потерян, поздний
         * `umount` может выполниться уже ПОСЛЕ нового bind и снять новый слой. Поэтому исход
         * restore типизирован, а его адрес сохраняется: следующая сверка дочитывает terminal,
         * а новый bind до этого не отправляется.
         */
        val restoreEv: String = ""
    ) {
        fun encode(): String = (listOf(
            "id=$id",
            "gen=$gen",
            "desired=${if (desired) 1 else 0}",
            "state=${state.name.lowercase()}",
            "stage=$stage",
            "targets=${targets.joinToString(",")}",
            "reason=$reason"
        ) + (if (evidence.isEmpty()) emptyList() else listOf("ev=$evidence")) +
            (if (restoreEv.isEmpty()) emptyList() else listOf("rev=$restoreEv"))).joinToString(";")

        fun wire(): String =
            "id=$id gen=$gen desired=$desired state=${state.name.lowercase()} " +
                "targets=${targets.size} stage_len=${stage.length}" +
                (if (reason.isEmpty()) "" else " reason=$reason")
    }

    /** `null` — запись отсутствует или повреждена (не «операции не было»). */
    fun decode(raw: String?): BindOp? {
        if (raw.isNullOrBlank()) return null
        val map = raw.split(';').mapNotNull { part ->
            val k = part.substringBefore('=', "")
            if (k.isEmpty()) null else k to part.substringAfter('=', "")
        }.toMap()
        val id = map["id"]?.takeIf { it.isNotEmpty() } ?: return null
        val gen = map["gen"]?.toLongOrNull() ?: return null
        val desired = map["desired"] ?: return null
        val state = map["state"]?.let { s ->
            State.values().firstOrNull { it.name.equals(s, true) }
        } ?: return null
        val targets = map["targets"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return BindOp(
            id = id, gen = gen, desired = desired == "1", stage = map["stage"].orEmpty(),
            targets = targets, state = state, reason = map["reason"].orEmpty(),
            evidence = map["ev"].orEmpty(),
            restoreEv = map["rev"].orEmpty()
        )
    }

    /**
     * iter52 §5.1 — ЖУРНАЛ КАК СПИСОК ОПЕРАЦИЙ, а не один перезаписываемый файл.
     *
     * На HEAD iter51 запись была одна: следующий запуск перетирал незавершённую операцию, и
     * восстановить по ней ничего было нельзя. Здесь каждая строка — отдельное состояние
     * операции; актуальное состояние операции = ПОСЛЕДНЯЯ строка с её `id`.
     *
     * Формат строки: `<время>|<encode()>`; повреждённая строка пропускается, но считается
     * (`broken`), чтобы «не читается» не превращалось в «операций не было».
     */
    data class Journal(
        val ops: Map<String, BindOp>,
        val broken: Int,
        val lines: Int
    ) {
        /** Операции, по которым исход НЕ разрешён: нужна сверка, а не «всё хорошо». */
        fun unresolved(): List<BindOp> = ops.values.filter {
            it.state == State.PLANNED || it.state == State.UNDEFINED
        }

        fun last(): BindOp? = ops.values.maxByOrNull { it.gen }

        fun wire(): String =
            "ops=${ops.size} unresolved=${unresolved().size} broken=$broken lines=$lines"
    }

    /** Разбор журнала: последняя строка по каждому `id` побеждает. */
    fun parseJournal(text: String?): Journal {
        if (text.isNullOrBlank()) return Journal(emptyMap(), 0, 0)
        var broken = 0
        var lines = 0
        val out = LinkedHashMap<String, BindOp>()
        for (raw in text.lineSequence()) {
            val t = raw.trim()
            if (t.isEmpty()) continue
            lines++
            val payload = t.substringAfter('|', "")
            val op = decode(payload)
            if (op == null) {
                broken++
                continue
            }
            out[op.id] = op
        }
        return Journal(out, broken, lines)
    }

    /**
     * iter54 §7.2 — РЕЗУЛЬТАТ ЧТЕНИЯ ЖУРНАЛА: три различимых факта вместо «журнала нет».
     *
     * Дефект: `readOpJournal` читал файл и на ЛЮБУЮ ошибку возвращал пустой журнал. «Файла нет»
     * (ENOENT — операций не было) и «прочитать нельзя» (EACCES/ошибка ввода-вывода) выглядели
     * одинаково, поэтому при недоступном журнале незавершённая операция просто исчезала из
     * сверки, а `unresolved().isEmpty()` объявляло «всё в порядке».
     *
     * Теперь:
     *  • [Absent] — файла действительно НЕТ (ENOENT): операций не было;
     *  • [Unknown] — файл есть, но не читается (EACCES/EIO/исключение): НЕЛЬЗЯ считать пустым;
     *  • [Readable] — прочитан; `broken > 0` означает повреждённые строки (это тоже не «пусто»).
     */
    sealed interface JournalRead {
        val journal: Journal get() = Journal(emptyMap(), 0, 0)

        data object Absent : JournalRead
        data class Unknown(val why: String) : JournalRead
        data class Readable(val value: Journal) : JournalRead {
            override val journal: Journal get() = value
        }

        fun wire(): String = when (this) {
            is Absent -> "journal=absent (ENOENT: операций не было)"
            is Unknown -> "journal=unknown why=$why (читать нельзя — «пусто» не заявляется)"
            is Readable -> "journal=readable ${value.wire()}" +
                (if (value.broken > 0) " corrupt_lines=${value.broken}" else "")
        }
    }

    /**
     * Прочитать журнал, различая «нет файла»/«не читается»/«прочитан».
     *
     * @param read выполняет фактическое чтение (в production — файл, в тестах — подставное).
     */
    fun readJournal(file: java.io.File?): JournalRead {
        if (file == null) return JournalRead.Unknown("no_path")
        if (!file.exists()) {
            // Каталога нет — это не «журнал пуст», а «среда не та»: сюда писать и читать нельзя.
            return if (file.parentFile?.exists() == false) JournalRead.Unknown("parent_missing")
            else JournalRead.Absent
        }
        val text = try {
            file.readText()
        } catch (t: Throwable) {
            // Linux отдаёт EACCES как FileNotFoundException("… (Permission denied)"): по одному
            // типу исключения «нет прав» и «нет файла» не различить, поэтому смотрим текст.
            val msg = t.message.orEmpty()
            return JournalRead.Unknown(
                when {
                    t is SecurityException -> "eacces"
                    msg.contains("Permission denied", true) -> "eacces"
                    t is java.io.FileNotFoundException -> "enoent_race"
                    else -> "io:" + t.javaClass.simpleName
                }
            )
        }
        return JournalRead.Readable(parseJournal(text))
    }

    /** Durable record of a cleanup; the original bytes remain in an adjacent archive. */
    data class CorruptJournalMarker(
        val archiveName: String,
        val removedLines: Int,
        val unresolvedIds: List<String>,
        val originalSha256: String,
        val cleanedSha256: String,
        /** A durable separate bind linked to this archive; empty means recovery is still gated. */
        val recoveryBindOpId: String = ""
    ) {
        fun encode(): String = buildString {
            append("version=1\narchive=").append(archiveName)
            append("\nremoved=").append(removedLines)
            append("\noriginal_sha256=").append(originalSha256)
            append("\ncleaned_sha256=").append(cleanedSha256)
            if (recoveryBindOpId.isNotEmpty()) {
                append("\nrecovery_bind_op=").append(java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(recoveryBindOpId.toByteArray(Charsets.UTF_8)))
            }
            append('\n')
            unresolvedIds.distinct().sorted().forEach { id ->
                append("op=").append(java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(id.toByteArray(Charsets.UTF_8))).append('\n')
            }
        }

        companion object {
            fun decode(raw: String?): CorruptJournalMarker? {
                if (raw.isNullOrBlank()) return null
                val lines = raw.lineSequence().filter { it.isNotEmpty() }.toList()
                if (lines.firstOrNull() != "version=1") return null
                var archive: String? = null
                var removed: Int? = null
                var original: String? = null
                var cleaned: String? = null
                var recoveryBindOpId: String? = null
                val ids = ArrayList<String>()
                for (line in lines.drop(1)) when {
                    line.startsWith("archive=") && archive == null -> archive = line.substringAfter('=')
                    line.startsWith("removed=") && removed == null -> removed = line.substringAfter('=').toIntOrNull()
                    line.startsWith("original_sha256=") && original == null -> original = line.substringAfter('=')
                    line.startsWith("cleaned_sha256=") && cleaned == null -> cleaned = line.substringAfter('=')
                    line.startsWith("recovery_bind_op=") && recoveryBindOpId == null -> {
                        recoveryBindOpId = runCatching {
                            String(java.util.Base64.getUrlDecoder().decode(line.substringAfter('=')), Charsets.UTF_8)
                        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
                    }
                    line.startsWith("op=") -> {
                        val id = runCatching {
                            String(java.util.Base64.getUrlDecoder().decode(line.substringAfter('=')), Charsets.UTF_8)
                        }.getOrNull() ?: return null
                        if (id.isEmpty()) return null
                        ids.add(id)
                    }
                    else -> return null
                }
                val name = archive?.takeIf { it.isNotBlank() && java.io.File(it).name == it } ?: return null
                val count = removed?.takeIf { it > 0 } ?: return null
                val hash = Regex("^[0-9a-f]{64}$")
                val oldHash = original?.takeIf { hash.matches(it) } ?: return null
                val newHash = cleaned?.takeIf { hash.matches(it) } ?: return null
                if (ids.distinct().size != ids.size) return null
                return CorruptJournalMarker(name, count, ids, oldHash, newHash, recoveryBindOpId.orEmpty())
            }
        }
    }

    data class CorruptJournalCleanupResult(
        val removedLines: Int,
        val remainingLines: Int,
        val marker: CorruptJournalMarker? = null,
        val failure: String? = null,
        val changed: Boolean = false,
        /** Recovery-only migration applied to an already cleaned journal. */
        val repairKind: String? = null
    ) {
        val success: Boolean get() = failure == null
    }

    fun corruptJournalMarkerFile(journalFile: java.io.File): java.io.File =
        java.io.File(journalFile.absoluteFile.parentFile, "${journalFile.name}.corrupt.marker")

    private fun readCorruptArchiveBytes(
        journalFile: java.io.File,
        marker: CorruptJournalMarker
    ): ByteArray? {
        if (!marker.archiveName.startsWith(journalFile.name + ".corrupt.") ||
            !marker.archiveName.endsWith(".bak")) return null
        val archive = java.io.File(journalFile.absoluteFile.parentFile, marker.archiveName)
        val bytes = runCatching { archive.takeIf { it.isFile }?.readBytes() }.getOrNull() ?: return null
        if (sha256(bytes) != marker.originalSha256) return null
        val journal = parseJournal(String(bytes, Charsets.UTF_8))
        if (journal.broken != marker.removedLines ||
            journal.unresolved().map { it.id }.distinct().sorted() != marker.unresolvedIds.distinct().sorted()) return null
        return bytes
    }

    private fun readCorruptArchive(journalFile: java.io.File, marker: CorruptJournalMarker): Journal? =
        readCorruptArchiveBytes(journalFile, marker)?.let { parseJournal(String(it, Charsets.UTF_8)) }

    /** Validate marker serialization and its byte-exact evidence archive. */
    fun readCorruptJournalMarker(journalFile: java.io.File): CorruptJournalMarker? {
        val markerFile = corruptJournalMarkerFile(journalFile)
        if (!markerFile.isFile) return null
        val marker = runCatching { CorruptJournalMarker.decode(markerFile.readText(Charsets.UTF_8)) }
            .getOrNull() ?: return null
        return marker.takeIf { readCorruptArchive(journalFile, it) != null }
    }

    private fun sameProtectedBindIdentity(original: BindOp, current: BindOp): Boolean =
        original.id == current.id && original.gen == current.gen && original.desired == current.desired &&
            original.stage == current.stage && original.targets == current.targets &&
            original.evidence == current.evidence

    private fun activeJournalPreservesArchive(
        archive: Journal,
        active: Journal,
        marker: CorruptJournalMarker
    ): Boolean = marker.unresolvedIds.all { id ->
        val original = archive.ops[id] ?: return@all false
        val current = active.ops[id] ?: return@all false
        sameProtectedBindIdentity(original, current)
    }

    /**
     * Rebuild the exact post-cleanup bytes recorded by the marker. This is intentionally the
     * historical cleanup format (including its original final-newline choice), so it can recover
     * journals produced before appendJournalLine started inserting a missing row separator.
     */
    private fun cleanedCorruptArchiveBytes(
        archiveBytes: ByteArray,
        marker: CorruptJournalMarker
    ): ByteArray? {
        val text = String(archiveBytes, Charsets.UTF_8)
        val before = parseJournal(text)
        if (before.broken != marker.removedLines ||
            before.unresolved().map { it.id }.distinct().sorted() != marker.unresolvedIds.distinct().sorted()) {
            return null
        }
        val trailingNewline = text.endsWith('\n')
        val physical = text.split('\n').let { if (trailingNewline) it.dropLast(1) else it }
        val kept = ArrayList<String>()
        var removed = 0
        for (line in physical) {
            if (line.trim().isEmpty()) {
                kept.add(line)
            } else if (decode(line.trim().substringAfter('|', "")) == null) {
                removed++
            } else {
                kept.add(line)
            }
        }
        if (removed != marker.removedLines) return null
        val cleanedText = if (kept.isEmpty()) "" else
            kept.joinToString("\n") + if (trailingNewline) "\n" else ""
        val cleaned = cleanedText.toByteArray(Charsets.UTF_8)
        val after = parseJournal(cleanedText)
        return cleaned.takeIf {
            sha256(it) == marker.cleanedSha256 && after.broken == 0 && before.ops == after.ops
        }
    }

    /**
     * Detect the legacy append-without-separator failure only when the archive proves the exact
     * cleaned prefix and every appended row is independently valid. Inserting this single LF is
     * lossless: the archived operation identity/evidence is restored and the appended operation
     * remains in the active journal as its own row.
     */
    private fun repairLegacyAppendBoundary(
        archiveBytes: ByteArray,
        archive: Journal,
        marker: CorruptJournalMarker,
        activeBytes: ByteArray
    ): ByteArray? {
        val cleanedPrefix = cleanedCorruptArchiveBytes(archiveBytes, marker) ?: return null
        if (cleanedPrefix.isEmpty() || cleanedPrefix.last() == '\n'.code.toByte() ||
            activeBytes.size <= cleanedPrefix.size ||
            !activeBytes.copyOfRange(0, cleanedPrefix.size).contentEquals(cleanedPrefix)) return null

        val suffix = activeBytes.copyOfRange(cleanedPrefix.size, activeBytes.size)
        val suffixText = String(suffix, Charsets.UTF_8)
        if (suffixText.isEmpty() || suffixText.contains('\r') ||
            !suffixText.toByteArray(Charsets.UTF_8).contentEquals(suffix)) return null
        val rows = suffixText.removeSuffix("\n").split('\n')
        if (rows.isEmpty() || rows.any { it.isEmpty() || it != it.trim() }) return null
        for (row in rows) {
            val separator = row.indexOf('|')
            if (separator <= 0 || row.substring(0, separator).toLongOrNull() == null ||
                decode(row.substring(separator + 1)) == null) return null
        }

        val repaired = cleanedPrefix + byteArrayOf('\n'.code.toByte()) + suffix
        val repairedJournal = parseJournal(String(repaired, Charsets.UTF_8))
        if (repairedJournal.broken != 0 || !activeJournalPreservesArchive(archive, repairedJournal, marker)) {
            return null
        }
        return repaired
    }

    private fun isSafeSeparateRecoveryOp(
        op: BindOp,
        marker: CorruptJournalMarker,
        requireMarkerReason: Boolean
    ): Boolean {
        val expectedReason = "journal_corrupt_recovery:${marker.originalSha256}"
        val safeEvidence = Regex("^/data/local/tmp/voiceapp3_lock_bind_[0-9a-f]{8,32}\\.sh$")
            .matches(op.evidence)
        val safeTargets = op.targets.isNotEmpty() && op.targets.all { target ->
            if (!target.startsWith("/vendor/etc/carlock/")) false else {
                val name = target.removePrefix("/vendor/etc/carlock/")
                name.isNotEmpty() && !name.contains('/') && name.endsWith(".wav")
            }
        }
        return op.id.isNotBlank() && op.id !in marker.unresolvedIds && op.desired && safeEvidence &&
            op.stage.startsWith(MountInfo.STAGE_PREFIX) && op.stage.endsWith(".wav") && safeTargets &&
            (!requireMarkerReason || op.reason == expectedReason)
    }

    /** Link a durably journaled separate bind before any device-side effect is sent. */
    fun linkCorruptJournalRecovery(
        journalFile: java.io.File,
        expectedMarker: CorruptJournalMarker,
        recoveryOpId: String
    ): Boolean {
        val markerFile = corruptJournalMarkerFile(journalFile)
        val marker = readCorruptJournalMarker(journalFile) ?: return false
        if (marker != expectedMarker || marker.recoveryBindOpId.isNotEmpty()) return false
        val archive = readCorruptArchive(journalFile, marker) ?: return false
        val activeRead = readJournal(journalFile) as? JournalRead.Readable ?: return false
        val active = activeRead.value
        if (active.broken != 0 || !activeJournalPreservesArchive(archive, active, marker)) return false
        val recovery = active.ops[recoveryOpId] ?: return false
        if (!isSafeSeparateRecoveryOp(recovery, marker, requireMarkerReason = true)) return false
        val expectedUnresolved = marker.unresolvedIds.toSet() + recoveryOpId
        if (active.unresolved().map { it.id }.toSet() != expectedUnresolved) return false
        val linked = marker.copy(recoveryBindOpId = recoveryOpId)
        if (writeAtomically(markerFile, linked.encode().toByteArray(Charsets.UTF_8)) != null) return false
        return readCorruptJournalMarker(journalFile) == linked
    }

    /** Archive the exact original bytes, then atomically replace only malformed physical rows. */
    fun cleanupCorruptedJournal(journalFile: java.io.File): CorruptJournalCleanupResult {
        val markerFile = corruptJournalMarkerFile(journalFile)
        val parent = journalFile.absoluteFile.parentFile
        val prior = if (markerFile.exists()) {
            val marker = runCatching { CorruptJournalMarker.decode(markerFile.readText(Charsets.UTF_8)) }
                .getOrElse { return CorruptJournalCleanupResult(0, 0, failure = "marker_read") }
                ?: return CorruptJournalCleanupResult(0, 0, failure = "marker_invalid")
            if (!marker.archiveName.startsWith(journalFile.name + ".corrupt.") ||
                !marker.archiveName.endsWith(".bak")) {
                return CorruptJournalCleanupResult(0, 0, marker, "marker_archive_unsafe")
            }
            val archived = java.io.File(parent, marker.archiveName)
            val bytes = runCatching { archived.takeIf { it.isFile }?.readBytes() }.getOrNull()
                ?: return CorruptJournalCleanupResult(0, 0, marker, "marker_archive_missing")
            if (sha256(bytes) != marker.originalSha256) {
                return CorruptJournalCleanupResult(0, 0, marker, "marker_archive_mismatch")
            }
            marker
        } else null

        if (!journalFile.exists()) return if (prior == null) CorruptJournalCleanupResult(0, 0)
            else CorruptJournalCleanupResult(0, 0, prior, "active_journal_missing")
        if (!journalFile.isFile) return CorruptJournalCleanupResult(0, 0, prior, "journal_not_regular_file")
        if (!parent.isDirectory) return CorruptJournalCleanupResult(0, 0, prior, "journal_parent_unavailable")
        val original = runCatching { journalFile.readBytes() }.getOrElse {
            return CorruptJournalCleanupResult(0, 0, prior, "journal_read_${it.javaClass.simpleName}")
        }
        val text = String(original, Charsets.UTF_8)
        val before = parseJournal(text)
        val trailingNewline = text.endsWith('\n')
        val physical = text.split('\n').let { if (trailingNewline) it.dropLast(1) else it }
        val kept = ArrayList<String>()
        var removed = 0
        for (line in physical) {
            if (line.trim().isEmpty()) {
                kept.add(line)
            } else if (decode(line.trim().substringAfter('|', "")) == null) {
                removed++
            } else {
                kept.add(line)
            }
        }
        if (removed != before.broken) return CorruptJournalCleanupResult(
            removed, before.lines, prior, "partition_count_mismatch")
        val cleanedText = if (kept.isEmpty()) "" else kept.joinToString("\n") + if (trailingNewline) "\n" else ""
        val cleaned = cleanedText.toByteArray(Charsets.UTF_8)
        var after = parseJournal(cleanedText)
        if (after.broken != 0 || before.ops != after.ops) return CorruptJournalCleanupResult(
            removed, after.lines, prior, "partition_mismatch")
        var ids = before.unresolved().map { it.id }.distinct().sorted()
        val oldHash = sha256(original)
        val newHash = sha256(cleaned)

        if (prior != null) {
            if (before.broken > 0) {
                // Crash after marker persistence but before the active-file rename: finish the
                // exact same transaction only if the active bytes still match the archived source.
                if (prior.recoveryBindOpId.isNotEmpty() || ids != prior.unresolvedIds.sorted() ||
                    before.broken != prior.removedLines || oldHash != prior.originalSha256 ||
                    newHash != prior.cleanedSha256) {
                    return CorruptJournalCleanupResult(prior.removedLines, after.lines, prior,
                        "pending_source_mismatch")
                }
            } else {
                val archiveBytes = readCorruptArchiveBytes(journalFile, prior)
                    ?: return CorruptJournalCleanupResult(prior.removedLines, after.lines, prior,
                        "marker_archive_invalid")
                val archive = parseJournal(String(archiveBytes, Charsets.UTF_8))
                var repairKind: String? = null
                fun priorResult(
                    resultMarker: CorruptJournalMarker,
                    failure: String? = null
                ): CorruptJournalCleanupResult = CorruptJournalCleanupResult(
                    removedLines = if (repairKind == null) prior.removedLines else 0,
                    remainingLines = after.lines,
                    marker = resultMarker,
                    failure = failure,
                    changed = repairKind != null,
                    repairKind = repairKind
                )

                if (!activeJournalPreservesArchive(archive, after, prior)) {
                    val repaired = repairLegacyAppendBoundary(archiveBytes, archive, prior, original)
                        ?: return priorResult(prior, "pending_archive_identity_unproven")
                    val replaceFailure = writeAtomically(journalFile, repaired)
                    if (replaceFailure != null) {
                        val rollback = writeAtomically(journalFile, original)
                        if (rollback != null) repairKind = "legacy_append_boundary_unverified"
                        return priorResult(prior, "boundary_repair_$replaceFailure" +
                            if (rollback == null) "_restored" else "_restore_$rollback")
                    }
                    repairKind = "legacy_append_boundary"
                    val active = runCatching { journalFile.readBytes() }.getOrNull()
                    val repairedJournal = active?.let { parseJournal(String(it, Charsets.UTF_8)) }
                    if (active == null || !active.contentEquals(repaired) || repairedJournal == null ||
                        repairedJournal.broken != 0 || !activeJournalPreservesArchive(archive, repairedJournal, prior)) {
                        val rollback = writeAtomically(journalFile, original)
                        repairKind = if (rollback == null) null else "legacy_append_boundary_unverified"
                        return priorResult(prior, "boundary_repair_readback_mismatch" +
                            if (rollback == null) "_restored" else "_restore_$rollback")
                    }
                    after = repairedJournal
                    ids = after.unresolved().map { it.id }.distinct().sorted()
                }
                if (prior.recoveryBindOpId.isNotEmpty()) {
                    val recovery = after.ops[prior.recoveryBindOpId]
                        ?: return priorResult(prior, "marker_recovery_op_missing")
                    if (!isSafeSeparateRecoveryOp(recovery, prior, requireMarkerReason = false)) {
                        return priorResult(prior, "marker_recovery_op_invalid")
                    }
                    return priorResult(prior)
                }
                if (repairKind == null && ids == prior.unresolvedIds.sorted() &&
                    newHash == prior.cleanedSha256) {
                    return priorResult(prior)
                }
                val candidate = after.ops.values.filter { op ->
                    isSafeSeparateRecoveryOp(op, prior, requireMarkerReason = true)
                }
                val expectedUnresolved = prior.unresolvedIds.toSet() + candidate.singleOrNull()?.id.orEmpty()
                if (candidate.size != 1 || after.unresolved().map { it.id }.toSet() != expectedUnresolved) {
                    return priorResult(prior, "pending_marker_journal_mismatch")
                }
                val linked = prior.copy(recoveryBindOpId = candidate.single().id)
                val writeFailure = writeAtomically(markerFile, linked.encode().toByteArray(Charsets.UTF_8))
                if (writeFailure != null) return priorResult(prior, "marker_link_$writeFailure")
                val readback = readCorruptJournalMarker(journalFile)
                if (readback != linked) return priorResult(linked, "marker_link_readback_mismatch")
                return priorResult(linked)
            }
        } else if (before.broken == 0) {
            return CorruptJournalCleanupResult(0, before.lines)
        }

        val marker = prior ?: run {
            val archive = runCatching { java.io.File.createTempFile("${journalFile.name}.corrupt.", ".bak", parent) }
                .getOrElse { return CorruptJournalCleanupResult(removed, after.lines,
                    failure = "archive_create_${it.javaClass.simpleName}") }
            val archiveFailure = runCatching {
                writeSynced(archive, original)
                check(archive.readBytes().contentEquals(original))
            }.exceptionOrNull()
            if (archiveFailure != null) {
                archive.delete()
                return CorruptJournalCleanupResult(removed, after.lines,
                    failure = "archive_write_${archiveFailure.javaClass.simpleName}")
            }
            val fresh = CorruptJournalMarker(archive.name, before.broken, ids, oldHash, newHash)
            val markerFailure = writeAtomically(markerFile, fresh.encode().toByteArray(Charsets.UTF_8))
            if (markerFailure != null) return CorruptJournalCleanupResult(
                removed, after.lines, fresh, "marker_write_$markerFailure")
            val back = runCatching { CorruptJournalMarker.decode(markerFile.readText(Charsets.UTF_8)) }.getOrNull()
            if (back != fresh) return CorruptJournalCleanupResult(
                removed, after.lines, fresh, "marker_readback_mismatch")
            fresh
        }
        val replaceFailure = writeAtomically(journalFile, cleaned)
        if (replaceFailure != null) return CorruptJournalCleanupResult(
            marker.removedLines, after.lines, marker, "journal_replace_$replaceFailure")
        val active = runCatching { journalFile.readBytes() }.getOrNull()
        val activeJournal = active?.let { parseJournal(String(it, Charsets.UTF_8)) }
        if (active == null || !active.contentEquals(cleaned) || activeJournal?.broken != 0 ||
            activeJournal.ops != before.ops) {
            val rollback = writeAtomically(journalFile, original)
            return CorruptJournalCleanupResult(marker.removedLines, after.lines, marker,
                "journal_readback_mismatch" + if (rollback == null) "_restored" else "_restore_$rollback")
        }
        return CorruptJournalCleanupResult(marker.removedLines, activeJournal.lines, marker, changed = true)
    }

    private fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            "%02x".format(it.toInt() and 0xff)
        }

    private fun writeSynced(file: java.io.File, bytes: ByteArray) {
        java.io.FileOutputStream(file, false).use { out -> out.write(bytes); out.fd.sync() }
    }

    private fun writeAtomically(destination: java.io.File, bytes: ByteArray): String? {
        val parent = destination.absoluteFile.parentFile ?: return "parent_missing"
        val temp = runCatching { java.io.File.createTempFile("${destination.name}.", ".tmp", parent) }
            .getOrElse { return "temp_create_${it.javaClass.simpleName}" }
        return try {
            writeSynced(temp, bytes)
            if (!temp.readBytes().contentEquals(bytes)) return "temp_readback_mismatch"
            java.nio.file.Files.move(temp.toPath(), destination.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            if (!destination.isFile || !destination.readBytes().contentEquals(bytes)) "replace_readback_mismatch" else null
        } catch (t: Throwable) {
            t.javaClass.simpleName
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /** Строка журнала для добавления: время + закодированное состояние. */
    fun journalLine(op: BindOp, now: Long): String = "$now|${op.encode()}"

    /**
     * Append one physical row, inserting a delimiter if an older/cleaned journal has no final LF.
     * The caller serializes journal writes; a missing delimiter must never merge two operations
     * into one parseable row and silently discard the new operation.
     */
    fun appendJournalLine(journalFile: java.io.File, line: String): Boolean {
        if (line.isBlank() || line.contains('\n') || line.contains('\r')) return false
        return runCatching {
            journalFile.parentFile?.mkdirs()
            val hasContent = journalFile.exists() && journalFile.length() > 0L
            val needsSeparator = if (!hasContent) {
                false
            } else {
                java.io.RandomAccessFile(journalFile, "r").use { input ->
                    input.seek(input.length() - 1L)
                    input.read() != '\n'.code
                }
            }
            journalFile.appendText((if (needsSeparator) "\n" else "") + line + "\n")
        }.isSuccess
    }

    /**
     * iter52 §5.1(3) — вердикт сверки незавершённой операции по выводу restore-скрипта.
     *
     * Почему отдельная функция: решение «что делать с потерянной операцией» должно быть
     * проверяемым на РЕАЛЬНОМ выводе скрипта, а не только в тесте с подставленным результатом.
     *
     *  • [STOCK_RESTORED] — своих слоёв не осталось (сняты сейчас или их не было);
     *  • [FOREIGN_LEFT]  — сверху чужой слой: чужое НЕ трогаем, запись остаётся;
     *  • [UNPROVEN]      — таблица/namespace не прочитаны, идентичность не доказана.
     */
    enum class Reconcile { STOCK_RESTORED, FOREIGN_LEFT, UNPROVEN }

    // ───────────── iter57 §5.2/§5.3: РЕШАТЕЛЬ СВЕРКИ (production-путь) ─────────────

    /**
     * Исход сверки ОДНОЙ операции — то, что можно утверждать после чтения свидетельства и restore.
     *
     * [newState]/[reason] идут в журнал, [conflict] агрегируется в [SoundRecovery.Conflict],
     * [unresolved] — «исход не доказан, нужен повторный read-only проход» ([SoundRecovery.Pending]).
     * Отправка нового bind разрешена ТОЛЬКО когда ни одна операция не дала conflict/unresolved.
     */

    /**
     * iter58 §3.1 — ЕДИНСТВЕННОЕ решающее правило агрегатора звука.
     *
     * Собирает итог по всем операциям журнала в одно из трёх состояний. Порядок старшинства
     * намеренно такой: конфликт (нужно решение владельца) → недоказанный исход (нужен ещё один
     * read-only проход) → «этому проходу side effect не разрешён» → `null` (можно сходиться к
     * последнему намерению владельца).
     *
     * Зачем отдельная функция: в iter57 решение считалось в `reconStep`, а агрегатор
     * `LockSound.reconcileLocked` его отбрасывал — и отправлял новый bind (с `reconcileFirst =
     * false`), ставил «применено OFF» и возвращал `Ready`. Теперь production спрашивает ЭТУ
     * функцию и без `null` не делает ни одного side effect.
     *
     * @param unresolved id операций, чей исход не доказан (`reconStep.unresolved`).
     * @param conflict   первый агрегированный конфликт (`reconStep.conflict`), если он есть.
     * @param lateShell  id операций, где поздний shell всё ещё возможен.
     * @param readOnlyPass true для отложенного прохода: он читает свидетельства, но не действует.
     */
    fun recoveryGate(
        unresolved: List<String>,
        conflict: String?,
        lateShell: List<String>,
        readOnlyPass: Boolean
    ): SoundRecovery? {
        val why = conflict ?: lateShell.firstOrNull()?.let { "late_shell_possible:" + it }
        if (why != null) {
            // Separate bind is allowed only on a writable pass with a fully identified unresolved
            // set: either the established late-shell case, or rows preserved by a corruption archive.
            // Unknown journal rows themselves are never treated as operation IDs.
            val unresolvedIds = unresolved.distinct()
            val lateShellIds = lateShell.distinct()
            val onlyLateShell = !readOnlyPass && unresolved.isNotEmpty() && lateShell.isNotEmpty() &&
                unresolvedIds.size == unresolved.size && lateShellIds.size == lateShell.size &&
                unresolvedIds.toSet() == lateShellIds.toSet()
            val journalCorruptConflict = conflict?.startsWith("journal_corrupt:") == true
            val onlyJournalCorrupt = !readOnlyPass && unresolved.isNotEmpty() &&
                unresolvedIds.size == unresolved.size && unresolvedIds.all { it.isNotBlank() } &&
                journalCorruptConflict
            val conflictMatchesLateShell = conflict == null ||
                (conflict.startsWith("late_shell_possible:") &&
                    conflict.substringAfter("late_shell_possible:").let { it.isNotBlank() && it in lateShellIds })
            val separateBindOps = when {
                onlyJournalCorrupt -> unresolvedIds
                onlyLateShell && conflictMatchesLateShell -> lateShellIds
                else -> emptyList()
            }
            return SoundRecovery.Conflict(why, lateShellOps = separateBindOps)
        }
        if (unresolved.isNotEmpty()) {
            return SoundRecovery.Pending("unresolved:" + unresolved.joinToString(","))
        }
        if (readOnlyPass) return SoundRecovery.Pending("read_only_pass")
        return null
    }

    data class ReconStep(
        val opId: String,
        val newState: State,
        val reason: String,
        val conflict: String? = null,
        val unresolved: Boolean = false,
        /** Поздний shell (bind или restore) всё ещё возможен — новый bind запрещён. */
        val lateShell: Boolean = false,
        /** Запись, которую надо сохранить (изменённый restoreEv/причина), или `null`. */
        val persist: BindOp? = null,
        /** Нужен ли read-only повтор: true — планируется следующая сверка, петли нет. */
        val deferReread: Boolean = false,
        val note: String = ""
    ) {
        fun wire(): String = "op=$opId state=${newState.name.lowercase()} reason=$reason" +
            (if (conflict != null) " conflict=$conflict" else "") +
            (if (unresolved) " unresolved=1" else "") +
            (if (lateShell) " late_shell=1" else "")

        /**
         * iter58 §3.1: можно ли строить новый bind по итогу ЭТОЙ операции — только доказанный
         * сток (DONE) без конфликта и без неразрешённого исхода. Раньше агрегатор это не
         * спрашивал и отправлял bind поверх нерешённого late shell.
         */
        val mayBind: Boolean get() = newState == State.DONE && conflict == null && !unresolved
    }

    /**
     * Порты устройства для сверки. Реализация — в [com.example.voiceapp3.tools.LockSound]
     * (настоящий ADB); в тестах — управляемая подмена. Решение принимает ТОЛЬКО код ниже,
     * поэтому тест исполняет тот же production-путь, а не его копию.
     */
    interface ReconPorts {
        /** `null` — свидетельства нет/не читается: это НЕ «всё в порядке». */
        fun evidence(op: BindOp, path: String): EvidenceFacts?

        /**
         * Выполнить restore, чья identity УЖЕ подготовлена и записана в журнал.
         *
         * [attempt] — точный путь свидетельства ЭТОЙ попытки. Реализация обязана отправлять
         * именно его: подмена пути в момент отправки превращает терминальный факт в догадку.
         *
         * Возвращает типизированный исход: `sent=false` — доказано, что shell не уходил;
         * `unknown=true` — исход неизвестен; иначе — `rc`+`out` фактического исполнения.
         */
        fun restore(op: BindOp, attempt: String): RestoreOutcome

        /**
         * Подготовить identity НОВОЙ попытки restore и durable-подтвердить её запись
         * (сравнением всех значимых полей). Пустая строка — отправки НЕ будет.
         */
        fun prepareRestore(op: BindOp): String

        /**
         * iter59 §3.2: этому проходу запрещены device-side mutation (снятие слоёв, bind,
         * отправка restore). Разрешено читать свидетельства и состояние.
         */
        fun readOnly(): Boolean = false

        /**
         * ТОЛЬКО ЧТЕНИЕ фактического состояния целей: остались ли НАШИ слои.
         * `null` — прочитать нельзя (это не «сток» и не «слой есть»).
         */
        fun observe(op: BindOp): Reconcile? = null
    }

    data class RestoreOutcome(
        val sent: Boolean,
        val unknown: Boolean,
        val rc: Int,
        val out: String,
        val evidence: String = "",
        val why: String = ""
    )

    /**
     * Сверка ОДНОЙ операции. Порядок проверок — от «нельзя утверждать ничего» к «можно закрыть».
     *
     * 1. Нет целей/stage → конфликт `no_targets`: снимать наугад нельзя, но и считать
     *    разрешённым нельзя (именно здесь iter56 делал `continue` и ниже возвращал `Ready`).
     * 2. Нет/не читается свидетельство bind → конфликт `evidence_*`: поздний bind не исключён.
     * 3. Свидетельство прочитано, terminal НЕ доказан → `late_shell_unproven`; restore ещё
     *    выполняется (снять СВОЙ слой), но операция НЕ закрывается, даже если сейчас stock.
     * 4. Restore не отправлен → retry безопасен, состояние не меняем (остаётся UNKNOWN).
     * 5. Restore отправлен, исход неизвестен → `restore_outcome_unknown`, адрес сохраняется.
     * 6. Restore завершился (rc известен) и terminal bind доказан → вердикт по целям:
     *    `STOCK_RESTORED` закрывает операцию, `FOREIGN_LEFT`/`UNPROVEN` — конфликт.
     */
    /** Метка «автоматический повтор завершения уже был» в durable-причине операции. */
    const val COMPLETION_USED = "restore_completion_used:"

    fun reconStep(op: BindOp, ports: ReconPorts): ReconStep {
        if (op.targets.isEmpty() || op.stage.isEmpty()) {
            return ReconStep(
                op.id, State.UNDEFINED, "no_targets", conflict = "no_targets:" + op.id,
                unresolved = true, persist = op.copy(reason = "no_targets"),
                note = "в записи нет целей/staging: снять наугад нельзя"
            )
        }

        // ── 1) BIND: пока его terminal не доказан, НИЧЕГО не отправляем ──────────────────────
        // iter59 §3.2.5: дефект iter58 — `prepareRestore`/`ports.restore` вызывались ДО этой
        // проверки, поэтому поздний bind мог накрыть уже восстановленное состояние. Теперь
        // сначала решается «можно ли действовать», и только потом действие.
        val bindFacts = if (op.evidence.isEmpty()) null else ports.evidence(op, op.evidence)
        val bindTerminal = bindFacts?.terminalProven == true
        if (!bindTerminal) {
            val why = if (bindFacts == null) "evidence_absent_or_unreadable" else "late_shell_unproven"
            val conflict = if (bindFacts == null) "evidence_unknown:" + op.id
                           else "late_shell_possible:" + op.id
            return ReconStep(
                op.id, State.UNDEFINED, why, conflict = conflict, unresolved = true, lateShell = true,
                persist = op.copy(reason = why), deferReread = op.evidence.isNotEmpty(),
                note = "terminal bind не доказан facts=${bindFacts?.wire() ?: "unreadable"}: " +
                    "restore и новый bind не отправляются"
            )
        }

        // ── 2) ПРЕДЫДУЩАЯ попытка restore: её terminal относится к НЕЙ, а не к новой ─────────
        // iter59 §3.2.1: дефект iter58 — `restoreTerminal` вычислялся по старому `restoreEv` и
        // затем применялся к исходу НОВОЙ отправки. Здесь terminal проверяется только для того,
        // чтобы решить, можно ли начинать следующую попытку.
        val prevEv = op.restoreEv
        val prevFacts = if (prevEv.isEmpty()) null else ports.evidence(op, prevEv)
        val prevTerminal = prevFacts?.terminalProven == true
        // iter60 §5: `NotSent` с НЕПУСТЫМ `restoreEv` больше не превращается в «вечный»
        // `previous_restore_unresolved`. Если прошлая попытка доказанно не уходила, terminal у неё
        // не появится НИКОГДА, и требовать его — значит запрещать восстановление звука бессрочно
        // (дефект iter59: `restore_not_sent` сохранял путь, а следующая сверка падала в шаг 2).
        // iter61 §5.2: доказательство «не отправляли» берётся ИЗ ЖУРНАЛА, а не из отсутствия
        // следов на устройстве.
        //  • `restore_not_sent:*` — слой доставки вернул NotSent (durable-фаза);
        //  • `restore_prepared` — identity записана, но передача транспорту НЕ начиналась:
        //    `LockSound.restore` пишет durable-фазу `restore_handoff:<path>` ПЕРЕД вызовом
        //    транспорта, поэтому запись без handoff означает «до отправки не дошли»;
        //  • `restore_handoff:*` — передача начиналась ⇒ terminal обязателен, иначе запрет.
        // Следы на устройстве — СВЕРКА: если журнал говорит «не отправляли», а скрипт/`.started`
        // /terminal на месте, это противоречие ⇒ исход НЕ доказан (блокируем и просим разбор).
        val journalProvesNoHandoff = op.reason == "restore_prepared"
        val journalProvesNotSent = op.reason.startsWith("restore_not_sent")
        val evidenceContradicts = prevFacts != null && (
            prevFacts.startedMark != StartedMark.ABSENT || prevFacts.terminalProven ||
                prevFacts.scriptPresent
            )
        val prevProvenNotSent = prevEv.isNotEmpty() && (
            journalProvesNotSent ||
                (journalProvesNoHandoff && !evidenceContradicts)
            )
        // iter62 §A3.2 — ОГРАНИЧЕННЫЙ БЕЗОПАСНЫЙ ПУТЬ ЗАВЕРШЕНИЯ для handoff-Unknown.
        //
        // Дефект iter61 (`:496–503`): crash ПОСЛЕ durable `restore_handoff` и до исполнения
        // оставлял операцию навсегда `previous_restore_unresolved` с `deferReread` — владелец видел
        // «звук не вернулся», и действия не было. Монтирования идемпотентны: повторный restore тех
        // же целей — нормальная операция, поэтому разрешён РОВНО ОДИН автоматический повтор той же
        // identity (новый handoff), после чего состояние становится названным, а не бесконечным:
        // читающий проход может закрыть операцию по наблюдаемому стоку.
        val prevIsHandoff = op.reason.startsWith("restore_handoff")
        val completionUsed = op.reason.startsWith(COMPLETION_USED)
        if (prevEv.isNotEmpty() && !prevTerminal && !prevProvenNotSent) {
            if (prevIsHandoff && !completionUsed) {
                // Продолжаем ниже: одна идемпотентная попытка завершения.
            } else if (ports.readOnly()) {
                // Читающий проход: закрыть можно ТОЛЬКО по наблюдаемому стоку.
                if (ports.observe(op) == Reconcile.STOCK_RESTORED) {
                    return ReconStep(
                        op.id, State.DONE, "observed_stock_after_unknown_restore",
                        persist = op.copy(reason = ""),
                        note = "слоёв нет по факту чтения: операция закрыта без mutation"
                    )
                }
                return ReconStep(
                    op.id, State.UNDEFINED, "previous_restore_unresolved",
                    conflict = "previous_restore_unresolved:" + op.id, unresolved = true,
                    lateShell = true, persist = op.copy(reason = "previous_restore_unresolved"),
                    note = "прежний restore не терминален; сток не наблюдается"
                )
            } else {
                return ReconStep(
                    op.id, State.UNDEFINED, "previous_restore_unresolved",
                    conflict = "previous_restore_unresolved:" + op.id, unresolved = true,
                    lateShell = true, persist = op.copy(reason = "previous_restore_unresolved"),
                    deferReread = true,
                    note = "прежний restore не терминален: новая попытка не отправляется"
                )
            }
        }

        // ── 3) ЧИТАЮЩИЙ проход: mutation запрещены, но операция может быть ЗАКРЫТА по факту ──
        // iter59 §3.2.7: дефект iter58 — в read-only проходе `prepareRestore` возвращал пустую
        // строку, и запись навсегда оставалась `restore_evidence_not_prepared`. Теперь проход
        // читает РЕАЛЬНОЕ состояние целей и закрывает операцию только по доказанному стоку.
        if (ports.readOnly()) {
            val obs = ports.observe(op)
            return when (obs) {
                Reconcile.STOCK_RESTORED -> ReconStep(
                    op.id, State.DONE, "observed_stock", persist = op.copy(reason = ""),
                    note = "слоёв нет по факту чтения (без device-side mutation)"
                )
                Reconcile.FOREIGN_LEFT -> ReconStep(
                    op.id, State.UNDEFINED, "observed_foreign_above",
                    conflict = "foreign_above:" + op.id, unresolved = true,
                    persist = op.copy(reason = "observed_foreign_above"),
                    note = "сверху чужой слой: не снимаем"
                )
                else -> ReconStep(
                    op.id, State.UNDEFINED, "observed_unproven", unresolved = true,
                    persist = op.copy(reason = "observed_unproven"), deferReread = true,
                    note = "прочитать состояние не удалось: нужен обычный проход"
                )
            }
        }

        // ── 4) НОВАЯ попытка: identity готовится и подтверждается ДО отправки ─────────────────
        val attempt = ports.prepareRestore(op)
        if (attempt.isEmpty()) {
            return ReconStep(
                op.id, State.UNDEFINED, "restore_evidence_not_prepared",
                unresolved = true, persist = op.copy(reason = "restore_evidence_not_prepared"),
                note = "identity новой попытки не подтверждена: отправки нет"
            )
        }
        // С этого места КАЖДАЯ запись журнала несёт identity этой попытки. Дефект iter58:
        // последующие ветки возвращали `persist = op.copy(...)` (старый/пустой `restoreEv`), и
        // последняя строка журнала затирала только что сохранённый путь (parseJournal = last wins).
        // Попытка завершения handoff-Unknown помечается durable, чтобы автоматический повтор был
        // РОВНО один (иначе «безопасный повтор» сам стал бы вечным pending).
        val withAttempt = op.copy(
            restoreEv = attempt,
            reason = if (prevIsHandoff && !completionUsed) COMPLETION_USED + attempt else ""
        )

        // Метка «повтор завершения уже был» должна переживать НЕУДАЧНЫЙ исход: иначе следующий
        // проход снова разрешил бы повтор, и «однократность» стала бы вечной.
        fun keepMark(base: String): String =
            if (withAttempt.reason.startsWith(COMPLETION_USED)) withAttempt.reason + " " + base
            else base

        val out = ports.restore(op, attempt)
        if (!out.sent && !out.unknown) {
            // Фаза «доказано не отправлено» durable: следующий проход НЕ требует terminal этой
            // попытки (его не будет) и может повторить restore безопасно.
            return ReconStep(
                op.id, State.UNDEFINED, "restore_not_sent:" + out.why.ifEmpty { "unknown" },
                unresolved = true,
                persist = withAttempt.copy(reason = "restore_not_sent:" + out.why.ifEmpty { "unknown" }),
                note = "restore доказанно не уходил: повтор возможен, побочных действий не было"
            )
        }
        // terminal ЭТОЙ попытки: `Finished` от слоя доставки означает, что terminal-файл
        // (`<path>.done` с rc) этого самого пути прочитан. Исход Unknown остаётся Unknown
        // независимо от того, что прежняя попытка когда-то завершилась (дефект iter58: там
        // terminal СТАРОЙ попытки разрешал новую).
        if (out.unknown) {
            // Отличие от crash-до-send: здесь отправка НАЧАЛАСЬ (identity ушла в shell), поэтому
            // фаза — «могло исполниться», и требуется terminal ЭТОЙ попытки.
            val why = "restore_outcome_unknown"
            return ReconStep(
                op.id, State.UNDEFINED, why, conflict = "restore_unknown:" + op.id,
                unresolved = true, lateShell = true,
                persist = withAttempt.copy(reason = keepMark(why)), deferReread = true,
                note = "поздний umount этой попытки возможен: новый bind не отправляется"
            )
        }
        // ── 5) terminal bind И terminal этой попытки доказаны → можно судить по фактам ─────────
        val detail = reconcileDetail(out.rc, out.out, op.targets)
        return when (detail.verdict) {
            Reconcile.STOCK_RESTORED -> ReconStep(
                op.id, State.DONE, "reconciled_restore", persist = withAttempt.copy(reason = ""),
                note = "сток по всем целям при доказанных terminal bind и restore"
            )
            Reconcile.FOREIGN_LEFT -> ReconStep(
                op.id, State.UNDEFINED, "foreign_above_left", conflict = "foreign_above:" + op.id,
                unresolved = true, persist = withAttempt.copy(reason = keepMark("foreign_above_left")),
                note = "поверх чужой слой: снимать нельзя"
            )
            Reconcile.UNPROVEN -> ReconStep(
                op.id, State.UNDEFINED, "reconcile_unproven", conflict = "unproven:" + op.id,
                unresolved = true, persist = withAttempt.copy(reason = keepMark("reconcile_unproven")),
                note = "снятие не подтверждено по всем целям"
            )
        }
    }

    /**
     * ЯВНЫЙ путь разрешения неразрешимого по доказательствам случая (легаси-запись без
     * свидетельства, нечитаемый канал и т.п.).
     *
     * Вызывается только по решению владельца (`owner=explicit`) и оставляет след: состояние
     * `DONE`, причина `owner_resolved_unprovable:<class>`. Это НЕ доказательство стока — это
     * отказ от дальнейших автоматических попыток по этой записи, чтобы функция не была
     * заблокирована навсегда.
     */
    fun ownerResolve(op: BindOp, why: String): BindOp = op.copy(
        state = State.DONE,
        reason = "owner_resolved_unprovable:" + why.ifEmpty { "explicit" }
    )

    /**
     * Разбор вывода сверки ПО КАЖДОЙ ОЖИДАЕМОЙ ЦЕЛИ (iter53 §7.2).
     *
     * iter52 возвращал `STOCK_RESTORED` при наличии ХОТЯ БЫ ОДНОГО `STOCK_OK`/`UMOUNTED_OK`, не
     * сверяя, что ответ содержит итог для КАЖДОЙ ожидаемой цели, и проверял `rc` только после
     * поиска успешных маркеров. Частичный/обрезанный ответ либо один успешный `umount` перед
     * последующим отказом давали DONE. Lazy detach тоже не равен доказанному штатному состоянию.
     *
     * Теперь:
     *  • `rc != 0` проверяется ПЕРВЫМ — при ненулевом коде успех не заявляется вообще;
     *  • каждая ожидаемая цель обязана иметь РОВНО ОДИН маркер;
     *  • `UMOUNT_DETACHED` (lazy) и маркеры по целям ВНЕ ожидаемого набора не дают DONE;
     *  • пустой ожидаемый набор → [Reconcile.UNPROVEN]: доказать нечего.
     *
     * @return подробный результат: что именно доказано, чего не хватает, что лишнее.
     */
    data class Reconciled(
        val verdict: Reconcile,
        val expected: List<String>,
        val proven: List<String>,
        val missing: List<String>,
        val extra: List<String>,
        val duplicates: List<String>,
        val detached: List<String>,
        val note: String
    ) {
        fun wire(): String =
            "verdict=${verdict.name.lowercase()} expected=${expected.size} proven=${proven.size} " +
                "missing=${missing.ifEmpty { listOf("none") }.joinToString(",")} " +
                "extra=${extra.ifEmpty { listOf("none") }.joinToString(",")} " +
                "dup=${duplicates.ifEmpty { listOf("none") }.joinToString(",")} " +
                "detached=${detached.ifEmpty { listOf("none") }.joinToString(",")} note=$note"
    }

    private val TARGET_MARKER = Regex("^(STOCK_OK|UMOUNTED_OK|UMOUNT_DETACHED):(\\S+)\\s*(.*)$")

    /**
     * iter59 §3.2.3 — ПОЛНАЯ сверка записанной операции с тем, что прочиталось из журнала.
     *
     * Дефект iter58 (`appendOp`, LockSound.kt:1556–1570): подтверждением записи считалось
     * совпадение `state`+`gen`. Этого мало: последняя строка журнала побеждает при разборе, и
     * копия БЕЗ новой identity (`restoreEv`) спокойно проходила проверку — новый адрес
     * свидетельства затирался, а crash после этого оставлял поздний `umount` без адреса.
     *
     * Сравниваются ВСЕ поля, которые участвуют в решении (identity попытки, цели, staging,
     * свидетельство bind). `ts` намеренно не сравнивается: он не влияет на решения.
     */
    fun sameIdentity(written: BindOp, back: BindOp): Boolean =
        written.id == back.id &&
            written.state == back.state &&
            written.gen == back.gen &&
            written.stage == back.stage &&
            written.targets == back.targets &&
            written.evidence == back.evidence &&
            written.restoreEv == back.restoreEv &&
            written.reason == back.reason

    fun reconcileDetail(rc: Int, out: String, expected: Collection<String>): Reconciled {
        val exp = expected.filter { it.isNotBlank() }.distinct()
        fun r(v: Reconcile, note: String, proven: List<String> = emptyList(),
              missing: List<String> = exp, extra: List<String> = emptyList(),
              dup: List<String> = emptyList(), det: List<String> = emptyList()) =
            Reconciled(v, exp, proven, missing, extra, dup, det, note)

        // 1) Отказы, при которых чужое/неизвестное НЕ трогаем (это не «успех», rc их не отменяет).
        if (out.contains("FOREIGN_MOUNT:") || out.contains("STOCK_FOREIGN_LEFT:"))
            return r(Reconcile.FOREIGN_LEFT, "foreign_above")
        if (out.contains("STOCK_UNPROVEN:") || out.contains("RESTORE_BLOCKED"))
            return r(Reconcile.UNPROVEN, "unproven_marker")
        // 2) Код возврата — ДО поиска успешных маркеров: при rc≠0 «STOCK_OK» ничего не доказывает
        //    (именно этот порядок был дефектом: успех искали первым и находили).
        if (rc != 0) return r(Reconcile.UNPROVEN, "rc=$rc")
        // 3) По маркерам на цель.
        val stock = LinkedHashMap<String, MutableList<String>>()
        for (line in out.lineSequence()) {
            val m = TARGET_MARKER.matchEntire(line.trim()) ?: continue
            stock.getOrPut(m.groupValues[2]) { mutableListOf() }.add(m.groupValues[1])
        }
        val proven = mutableListOf<String>()
        val missing = mutableListOf<String>()
        val dup = mutableListOf<String>()
        val det = mutableListOf<String>()
        for (t in exp) {
            val marks = stock[t] ?: run { missing += t; null } ?: continue
            // `UMOUNTED_OK` — это шаг снятия, `STOCK_OK` — итоговое состояние цели после снятия.
            // Доказательством служит РОВНО ОДИН итоговый `STOCK_OK`; повтор того же маркера или
            // второй итог по той же цели — уже не доказательство (подмена/склейка вывода).
            val finals = marks.count { it == "STOCK_OK" }
            val umounts = marks.count { it == "UMOUNTED_OK" }
            if (finals > 1 || umounts > 1) dup += t
            if (marks.any { it == "UMOUNT_DETACHED" }) det += t
            if (finals == 1) proven += t
        }
        val extra = stock.keys.filter { it !in exp }
        val ok = exp.isNotEmpty() && missing.isEmpty() && dup.isEmpty() &&
            extra.isEmpty() && det.isEmpty() && proven.size == exp.size
        return if (ok) r(Reconcile.STOCK_RESTORED, "all_targets", proven, emptyList())
        else r(Reconcile.UNPROVEN, "incomplete", proven, missing, extra, dup, det)
    }

    /**
     * Совместимость: тот же вердикт, но БЕЗ набора ожидаемых целей доказать нельзя — поэтому
     * при пустом [expected] результат всегда [Reconcile.UNPROVEN] (раньше одиночный `STOCK_OK`
     * считался доказательством «всё снято»).
     */
    fun reconcileVerdict(rc: Int, out: String, expected: Collection<String> = emptyList()): Reconcile =
        reconcileDetail(rc, out, expected).verdict

    /** Состояние журнала, соответствующее вердикту (для честного статуса операции). */
    fun stateForVerdict(v: Reconcile): State = when (v) {
        Reconcile.STOCK_RESTORED -> State.DONE
        Reconcile.FOREIGN_LEFT, Reconcile.UNPROVEN -> State.UNDEFINED
    }

    /**
     * Доказательство по каждой цели.
     *
     * `complete` = набор целей известен достоверно, на каждую ожидаемую цель есть РОВНО один
     * факт `verified`, и нет фактов на цели, которых не было в ожидаемом наборе.
     */
    data class Evidence(
        val expected: Int,
        val verified: Int,
        val unverified: Int,
        val unknown: Int,
        val missing: List<String>,
        val duplicates: List<String>,
        val extra: List<String>,
        val reason: String
    ) {
        val complete: Boolean get() = reason.isEmpty() && missing.isEmpty() &&
            duplicates.isEmpty() && extra.isEmpty() && verified == expected && expected > 0

        fun wire(): String =
            "expected=$expected verified=$verified unverified=$unverified unknown=$unknown " +
                "missing=${missing.size} duplicates=${duplicates.size} extra=${extra.size}" +
                (if (reason.isEmpty()) "" else " reason=$reason")
    }

    /**
     * @param expected цели, прочитанные с устройства ДО монтирования.
     * @param targetsReadable результат чтения списка целей (`ls`): при `false` доказать нечего.
     */
    fun evidence(
        expected: List<String>,
        facts: List<MountInfo.MountFact>,
        targetsReadable: Boolean
    ): Evidence {
        if (!targetsReadable) {
            return Evidence(0, 0, 0, 0, expected, emptyList(), facts.map { it.target }, "targets_unreadable")
        }
        if (expected.isEmpty()) {
            return Evidence(0, 0, 0, 0, emptyList(), emptyList(), facts.map { it.target }, "no_targets")
        }
        val expectedSet = expected.toSet()
        val ours = facts.filter { it.target in expectedSet }
        val extra = facts.map { it.target }.filterNot { it in expectedSet }.distinct()
        val byTarget = ours.groupBy { it.target }
        val duplicates = byTarget.filterValues { it.size > 1 }.keys.toList()
        val verifiedTargets = byTarget.filterValues { fs ->
            fs.size == 1 && fs[0].state == MountInfo.FactState.VERIFIED
        }.keys
        val unverified = ours.count { it.state == MountInfo.FactState.UNVERIFIED }
        val unknown = ours.count { it.state == MountInfo.FactState.UNKNOWN }
        val missing = expected.filterNot { it in verifiedTargets }
        val reason = when {
            duplicates.isNotEmpty() -> "duplicate_targets"
            extra.isNotEmpty() -> "unexpected_targets"
            missing.isNotEmpty() && unverified > 0 -> "unverified_targets"
            missing.isNotEmpty() && unknown > 0 -> "unknown_targets"
            missing.isNotEmpty() -> "not_mounted"
            else -> ""
        }
        return Evidence(
            expected = expected.size,
            verified = verifiedTargets.size,
            unverified = unverified,
            unknown = unknown,
            missing = missing,
            duplicates = duplicates,
            extra = extra,
            reason = reason
        )
    }

    /** Текст для журнала: одна строка, без содержимого WAV и без путей вне carlock. */
    fun evidenceLine(tag: String, e: Evidence): String = "LOCKSOUND_EVIDENCE $tag ${e.wire()}"

    /**
     * Нужно ли вообще отправлять bind: цель должна быть известна ДО монтирования, а журнал —
     * подтверждён записью. Оба условия проверяются вызывающим, это чистый предикат для теста.
     */
    fun maySendBind(desired: Boolean, expected: List<String>, journalConfirmed: Boolean): Pair<Boolean, String> =
        when {
            !desired -> false to "desired_off"
            !journalConfirmed -> false to "journal_not_confirmed"
            expected.isEmpty() -> false to "no_targets"
            else -> true to ""
        }

    // ─────────────────────────── iter53 §7.1: миграция старой записи ───────────────────────────

    /**
     * Результат разбора СТАРОЙ записи `locksound_op.txt` (одна операция в одном файле).
     *
     * Смысл разделения: «файла нет», «запись разобрана» и «файл есть, но не разобран» — ТРИ
     * разных факта. Последний НЕЛЬЗЯ превращать в «операций не было»: под ним может стоять
     * реально созданный слой.
     */
    sealed interface LegacyRead {
        /** Файла нет (или он пуст по факту отсутствия). */
        data object Absent : LegacyRead
        /** Валидная запись: переносится в журнал как есть (незавершённая — со своим состоянием). */
        data class Parsed(val op: BindOp) : LegacyRead
        /** Файл есть и не пуст, но не разобран: сохраняется как операция «неизвестно». */
        data class Unknown(val raw: String, val why: String) : LegacyRead
    }

    /**
     * Разбор старой записи.
     *
     * Принимаются оба встречавшихся вида: строка журнала (`<время>|id=…`) и «голая» строка
     * `id=…;gen=…`. Всё прочее — [LegacyRead.Unknown]. Запись без целей/`stage` допустима: она
     * останется UNDEFINED и попадёт в сверку как «снять нечего — нужен ручной разбор», а не как
     * доказанное отсутствие слоя.
     */
    fun parseLegacyOp(raw: String?): LegacyRead {
        if (raw == null) return LegacyRead.Absent
        val text = raw.trim()
        if (text.isEmpty()) return LegacyRead.Absent
        val payload = if (text.contains('|')) text.substringAfterLast('|').trim() else text
        val op = decode(payload)
            ?: return LegacyRead.Unknown(text.take(300), "not_our_format")
        // Старое состояние `done`/`failed` сохраняется; всё остальное — требует сверки.
        val state = when (op.state) {
            State.DONE, State.FAILED -> op.state
            else -> State.UNDEFINED
        }
        return if (op.targets.isEmpty() || op.stage.isEmpty()) {
            LegacyRead.Parsed(op.copy(state = State.UNDEFINED, reason = "legacy_no_targets"))
        } else {
            LegacyRead.Parsed(op.copy(state = state, reason = "legacy_migrated"))
        }
    }

    /**
     * Как перенести старую запись в журнал: append И ТОЛЬКО ПОТОМ переименование оригинала.
     *
     * Идемпотентность: журнал хранит последнюю строку по `id`, поэтому повторный перенос той же
     * записи (сбой между append и rename) не создаёт дубля операции. Если append не подтвердился
     * чтением, оригинал НЕ переименовывается и не удаляется.
     *
     * @param appended true — строка реально подтверждена чтением журнала.
     */
    fun migrationStep(read: LegacyRead, appended: Boolean): MigrationAction = when (read) {
        is LegacyRead.Absent -> MigrationAction.Nothing
        is LegacyRead.Parsed, is LegacyRead.Unknown ->
            if (appended) MigrationAction.RenameLegacy else MigrationAction.KeepLegacy
    }

    enum class MigrationAction { Nothing, RenameLegacy, KeepLegacy }
}
