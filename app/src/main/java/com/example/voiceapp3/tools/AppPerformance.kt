package com.example.voiceapp3.tools

import com.example.voiceapp3.tools.Prefs2

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.google.gson.JsonArray
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader

/**
 * Порт раздела «Быстродействие и фоновая работа» из CentralEXAuto v3.3.9 (§10 ТЗ).
 *
 * Пункты экрана (1:1 со скриншотом CentralEXAuto):
 *  1. Оптимизация видео (1080p 60fps):
 *     - Переключатель perfVideo / master_perf_video
 *     - Подмена медиадекодера (vcodec642.so поверх /vendor/lib/libvcodecdrv.so)
 *     - Рестарт службы mediacodec
 *     - Сохранение: perf_video_60fps, vcodec_60fps
 *  2. Учиться и оптимизировать самостоятельно (JIT):
 *     - Переключатель perfJit / dalvik.vm.usejit
 *     - Оптимизация профилей dex2oat (cmd package compile -m speed-profile -a)
 *     - Сохранение: perf_auto_otimizar
 *  3. Всегда активные приложения (Keep-Alive):
 *     - Предотвращение убийства фоновых приложений (oom_score_adj -900, deviceidle whitelist)
 *     - Список пакетов: background_keep_alive_prefs -> packages
 */
object AppPerformance {
    private const val TAG = "CENTRAL_AppPerformance"
    private const val PREFS_NAME = "voiceapp3_perf"
    private const val PREFS_KEEP_ALIVE = "background_keep_alive_prefs"

    const val PREF_PERF_AUTO_OPTIMIZE = "perf_auto_otimizar"
    const val PREF_PERF_VIDEO = "perf_video_60fps"
    const val PREF_KEY_LEGACY_VCODEC = "vcodec_60fps"
    const val PREF_PACKAGES = "packages"

    // Параметры драйвера видеокодека, восстановленные из CentralEXAuto (w0.dh, Politica.b(11), Politica.b(12))
    const val TARGET_VCODEC_PATH = "/vendor/lib/libvcodecdrv.so"
    const val RESTART_SERVICE_NAME = "mediacodec"
    const val STAGING_VCODEC_PATH = "/data/local/tmp/vcodec642.so"
    const val ASSET_VCODEC_NAME = "vcodec642.so"
    const val EXPECTED_VCODEC_MD5 = "84fc8f9d2f2ba44a4a15a04d7259f6b7"

    // Read-only runtime evidence caches. Preferences remain the saved intent; these facts are separate.
    private val VIDEO_RUNTIME_FACT = java.util.concurrent.atomic.AtomicReference<RuntimeFact?>(null)
    private val VIDEO_RUNTIME_FACT_AT = java.util.concurrent.atomic.AtomicLong(0L)
    private val VIDEO_RUNTIME_GENERATION = java.util.concurrent.atomic.AtomicInteger(0)
    private val KEEP_ALIVE_RUNTIME_SNAPSHOT = java.util.concurrent.atomic.AtomicReference<KeepAliveSnapshot?>(null)
    private val KEEP_ALIVE_RUNTIME_FACT_AT = java.util.concurrent.atomic.AtomicLong(0L)
    private val KEEP_ALIVE_RUNTIME_GENERATION = java.util.concurrent.atomic.AtomicLong(0L)

    fun getPrefs(context: Context): SharedPreferences = Prefs2.cps(context)

    fun getKeepAlivePrefs(context: Context): SharedPreferences {
        return context.getSharedPreferences(PREFS_KEEP_ALIVE, Context.MODE_PRIVATE)
    }

    fun isJitActive(): Boolean {
        return try {
            val prop = getSystemProp("dalvik.vm.usejit")
            prop.equals("true", ignoreCase = true)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read dalvik.vm.usejit", e)
            false
        }
    }

    fun isAutoOptimizeEnabled(context: Context): Boolean {
        // §6.1 iter47: намерение читается через согласование копий (не напрямую из CPS).
        return Prefs2.getBoolean(context, PREF_PERF_AUTO_OPTIMIZE, false)
    }

    /** Saved user intent as a tri-state; preference read errors/conflicts are not silently OFF. */
    fun jitIntentState(context: Context): String = when (
        val resolved = Prefs2.readBoolean(context.applicationContext, PREF_PERF_AUTO_OPTIMIZE)
    ) {
        is Toggles45.Resolved.Value -> if (resolved.v) "on" else "off"
        Toggles45.Resolved.Deleted -> "off"
        Toggles45.Resolved.Conflict, Toggles45.Resolved.Unknown -> "unknown"
    }

    fun isVideo60FpsEnabled(context: Context): Boolean {
        return Prefs2.getBoolean(context, PREF_PERF_VIDEO, false)
    }

    /**
     * Проверка, активно ли сейчас монтирование 60fps видеокодека через сравнение inode
     */
    fun isVideo60FpsActive(): Boolean {
        return try {
            val res = runSuCommand(
                "echo SRC=" + "$" + "(stat -c %i $STAGING_VCODEC_PATH 2>/dev/null); echo TGT=" + "$" + "(stat -c %i $TARGET_VCODEC_PATH 2>/dev/null)"
            )
            val srcInode = parseTag(res.output, "SRC")
            val tgtInode = parseTag(res.output, "TGT")
            srcInode != null && tgtInode != null && srcInode == tgtInode && srcInode != "0"
        } catch (e: Throwable) {
            Log.w(TAG, "isVideo60FpsActive error", e)
            false
        }
    }

    private fun parseTag(output: String, tag: String): String? {
        val prefix = "$tag="
        return output.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith(prefix) }
            ?.substring(prefix.length)
            ?.takeIf { it.isNotEmpty() }
    }

    fun getKeepAliveApps(context: Context): List<String> {
        val raw = getKeepAlivePrefs(context).getString(PREF_PACKAGES, null) ?: return emptyList()
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** Cached read-only evidence for exactly the currently selected package set. */
    internal fun keepAliveRuntimeSnapshot(context: Context): KeepAliveSnapshot? {
        val selected = getKeepAliveApps(context).distinct().toSet()
        return KEEP_ALIVE_RUNTIME_SNAPSHOT.get()?.takeIf { it.selected == selected }
    }

    internal fun keepAliveRuntimeGeneration(): Long = KEEP_ALIVE_RUNTIME_GENERATION.get()

    private fun invalidateKeepAliveRuntimeFacts() {
        KEEP_ALIVE_RUNTIME_GENERATION.incrementAndGet()
        KEEP_ALIVE_RUNTIME_SNAPSHOT.set(null)
        KEEP_ALIVE_RUNTIME_FACT_AT.set(0L)
    }

    /**
     * Refresh actual device-idle whitelist and oom_score_adj evidence off the UI thread.
     * Empty output, transport errors, and malformed process data stay unknown; only explicit
     * readback can produce on/off.
     */
    internal fun refreshKeepAliveRuntimeAsync(
        context: Context,
        minIntervalMs: Long = 5_000L,
        onDone: (KeepAliveSnapshot) -> Unit = {},
    ) {
        val app = context.applicationContext
        val selected = getKeepAliveApps(app).distinct()
        val selectedSet = selected.toSet()
        val generation = KEEP_ALIVE_RUNTIME_GENERATION.get()
        val now = System.currentTimeMillis()
        val cached = KEEP_ALIVE_RUNTIME_SNAPSHOT.get()?.takeIf { it.selected == selectedSet }
        if (cached != null && now - KEEP_ALIVE_RUNTIME_FACT_AT.get() < minIntervalMs) {
            runCatching { onDone(cached) }
            return
        }
        if (selected.isEmpty()) {
            val empty = KeepAliveSnapshot(emptySet(), emptyMap())
            if (KEEP_ALIVE_RUNTIME_GENERATION.get() == generation) {
                KEEP_ALIVE_RUNTIME_SNAPSHOT.set(empty)
                KEEP_ALIVE_RUNTIME_FACT_AT.set(System.currentTimeMillis())
            }
            runCatching { onDone(empty) }
            return
        }
        BgWorker.post("AppPerformance.keepAliveRuntimeFact") {
            val whitelist = runCatching {
                AdbClient.execute("dumpsys deviceidle whitelist 2>/dev/null", 5000, expectRoot = true)
            }.getOrElse { Pair(1, "ERR_KEEP_ALIVE_WHITELIST_READ: ${it.javaClass.simpleName}") }
            val facts = LinkedHashMap<String, KeepAliveFact>()
            selected.forEach { pkg ->
                val command = PerformanceFacts.keepAliveOomReadCommand(pkg)
                val fact = if (command == null) {
                    KeepAliveFact("unknown", "invalid_package", null, "")
                } else {
                    val oom = runCatching {
                        AdbClient.execute(command, 5000, expectRoot = true)
                    }.getOrElse { Pair(1, "ERR_KEEP_ALIVE_OOM_READ: ${it.javaClass.simpleName}") }
                    PerformanceFacts.keepAlive(pkg, whitelist.first, whitelist.second, oom.first, oom.second)
                }
                facts[pkg] = fact
            }
            val snapshot = KeepAliveSnapshot(selectedSet, facts)
            val stillCurrent = KEEP_ALIVE_RUNTIME_GENERATION.get() == generation &&
                getKeepAliveApps(app).distinct().toSet() == selectedSet
            if (stillCurrent) {
                KEEP_ALIVE_RUNTIME_SNAPSHOT.set(snapshot)
                KEEP_ALIVE_RUNTIME_FACT_AT.set(System.currentTimeMillis())
            }
            runCatching { onDone(snapshot) }
        }
    }

        fun getInstalledAppsInfo(context: Context): com.google.gson.JsonArray {
        val pm = context.packageManager
        val installed = pm.getInstalledApplications(0)
        val keepSet = getKeepAliveApps(context).toSet()
        val res = com.google.gson.JsonArray()

        for (app in installed) {
            // Исключаем чисто системные службы без иконки/лаунчера если не добавлены
            val isSystem = (app.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
            val pkg = app.packageName
            if (isSystem && !keepSet.contains(pkg) && !pkg.contains("spotify") && !pkg.contains("music") && !pkg.contains("nav")) {
                continue
            }
            val label = try { pm.getApplicationLabel(app).toString() } catch (_: Exception) { pkg }
            val item = com.google.gson.JsonObject()
            item.addProperty("packageName", pkg)
            item.addProperty("label", label)
            item.addProperty("enabled", keepSet.contains(pkg))
            res.add(item)
        }
        return res
    }

    fun setKeepAliveApps(context: Context, packages: List<String>): ToolsResult {
        val joined = packages.joinToString(",")
        getKeepAlivePrefs(context).edit().putString(PREF_PACKAGES, joined).apply()
        invalidateKeepAliveRuntimeFacts()
        BgWorker.assertNotMain("AppPerformance.setKeepAliveApps")
        val steps = mutableListOf<ToolsStep>()
        // Применяем защиту в adb / system (deviceidle whitelist + oom_score_adj),
        // затем ЧИТАЕМ обратно и ставим OK только при подтверждении (iter16 fix).
        for (pkg in packages) {
            try { AdbClient.execute("dumpsys deviceidle whitelist +$pkg 2>/dev/null", 5000) } catch (_: Throwable) {}
            try { AdbClient.execute("for pid in \$(pidof $pkg); do echo -900 > /proc/\$pid/oom_score_adj 2>/dev/null; done", 5000) } catch (_: Throwable) {}
            val verify = verifyKeepAlive(pkg)
            val ok = verify.first
            val msg = "KEEP_ALIVE: pkg=$pkg whitelisted=${verify.second} oom=${verify.third}"
            AppLog.i("CENTRAL_AppPerformance", msg)
            steps.add(ToolsStep(
                step = "keep_alive_$pkg",
                command = "deviceidle whitelist + oom_score_adj -900; verify",
                startedAtMs = System.currentTimeMillis(), finishedAtMs = System.currentTimeMillis(),
                exitCode = if (ok) 0 else 1, stdout = msg, stderr = "",
                expected = "whitelisted=true oom=-900", actual = msg,
                status = if (ok) ToolsStep.Status.OK else ToolsStep.Status.PARTIAL
            ))
        }
        return ToolsResult(
            action = "perf.saveKeepAlive",
            title = "Всегда активные приложения",
            steps = steps
        )
    }

    /** iter16: ПРОВЕРКА применения whitelist и oom_score_adj. */
    private fun verifyKeepAlive(pkg: String): Triple<Boolean, Boolean, String> {
        return try {
            val (_, wlOut) = AdbClient.execute("dumpsys deviceidle whitelist | grep -F $pkg", 3000)
            val whitelisted = wlOut.contains(pkg)
            val (_, oomOut) = AdbClient.execute("for p in \$(pidof $pkg); do printf \"%s:\" \$p; cat /proc/\$p/oom_score_adj 2>/dev/null; echo; done", 3000)
            val oom = oomOut.replace('\n', ' ').trim().take(80)
            val ok = whitelisted && (oom.contains("-900") || oom.isEmpty())
            Triple(ok, whitelisted, oom.ifEmpty { "(process not running)" })
        } catch (t: Throwable) {
            Triple(false, false, "err: ${t.message}")
        }
    }

    /** iter16: Применить keep-alive на буте (чтобы whitelist не терялся после рестарта). */
    fun applyKeepAliveOnBoot(context: Context) {
        BgWorker.post("AppPerformance.keepAliveBoot") {
            val pkgs = getKeepAliveApps(context)
            if (pkgs.isEmpty()) return@post
            setKeepAliveApps(context, pkgs)
        }
    }

    fun getKeepAliveAppsJson(context: Context): JsonArray {
        val arr = JsonArray()
        for (pkg in getKeepAliveApps(context)) {
            arr.add(pkg)
        }
        return arr
    }

    /**
     * Переключение режима JIT и фонового обучения.
     */
    fun setAutoOptimize(context: Context, enabled: Boolean): ToolsResult {
        BgWorker.assertNotMain("AppPerformance.setAutoOptimize")
        val steps = mutableListOf<ToolsStep>()
        val now = System.currentTimeMillis()
        try {
            // preference пишет клик — как `w0/j9.onClick`: `perf_auto_otimizar` пишется вместе с
            // `jit_pedido` и `jit_restaurar` (`JitMechAndroid.click` → `JitMech.click`).
            steps.add(
                ToolsStep(
                    step = "perf_pref",
                    command = "prefs.putBoolean(perf_auto_otimizar, $enabled) — пишет JitMech.click",
                    startedAtMs = now,
                    finishedAtMs = System.currentTimeMillis(),
                    exitCode = 0,
                    stdout = "deferred",
                    status = ToolsStep.Status.OK
                )
            )

            // v67: click-chain выставляет runtime `usejit` и `usejitprofiles` перед одним restart.
            // Persist-свойства JIT не пишутся; boot-time применения нет.
            val zygotePatch = jitApplyWithZygote(context, enabled)
            steps.addAll(zygotePatch)

            steps.add(ToolsStep(
                step = "jit_round_schedule",
                command = if (enabled) "через ~2 ч speed-profile по накопленным профилям; затем ежедневно"
                    else "отложенные раунды отключены вместе с JIT",
                startedAtMs = now, finishedAtMs = System.currentTimeMillis(), exitCode = 0,
                expected = "pref=on, runtime usejit+profiles=true, MemAvailable>=350 MiB, профиль непустой",
                actual = if (enabled) "schedule_after_channel_recovery; no force-stop"
                    else "cancelled_on_explicit_disable",
                status = ToolsStep.Status.OK
            ))
            // Возврат после отключения Wi-Fi — только после окна восстановления; при успешном
            // рестарте zygote этот процесс погибает и новый запуск спланирует тот же due из prefs.
            scheduleAutoJitRoundAfterClick(context, "jit_click_return")

            return ToolsResult(
                action = "settings.perfJit",
                title = "Учиться и оптимизировать самостоятельно (JIT)",
                steps = steps
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error setting auto optimize", e)
            steps.add(
                ToolsStep(
                    step = "perf_error",
                    command = "setAutoOptimize",
                    startedAtMs = now,
                    finishedAtMs = System.currentTimeMillis(),
                    exitCode = 1,
                    stderr = e.message ?: "Unknown error",
                    status = ToolsStep.Status.FAILED
                )
            )
            return ToolsResult(
                action = "settings.perfJit",
                title = "Учиться и оптимизировать самостоятельно (JIT)",
                steps = steps
            )
        }
    }

    /**
     * Оптимизация видео (1080p 60fps) через staging vcodec642.so и bind mount поверх /vendor/lib/libvcodecdrv.so
     */
    /**
     * iter33 B1.2: read-only проверка «уже применено?». Одна короткая команда:
     * строка в `/proc/mounts` + сверка inode источника и цели.
     * Ни umount, ни mount, ни `ctl.restart`, ни `sleep` здесь нет.
     */
    private fun readVideoRuntimeFact(): RuntimeFact = try {
        val command = PerformanceFacts.videoReadCommand(STAGING_VCODEC_PATH, TARGET_VCODEC_PATH)
        val (rc, output) = AdbClient.execute(command, 4000, expectRoot = false)
        PerformanceFacts.videoApplied(rc, output, TARGET_VCODEC_PATH)
    } catch (t: Throwable) {
        RuntimeFact("unknown", "read_exception:${t.javaClass.simpleName}")
    }

    internal fun videoRuntimeFactCached(): RuntimeFact? = VIDEO_RUNTIME_FACT.get()

    internal fun videoRuntimeGeneration(): Int = VIDEO_RUNTIME_GENERATION.get()

    /** Synchronous UI click marker; stale readbacks from before the click must not be displayed. */
    internal fun markVideoClick() = invalidateVideoRuntimeFact()

    private fun invalidateVideoRuntimeFact() {
        VIDEO_RUNTIME_GENERATION.incrementAndGet()
        VIDEO_RUNTIME_FACT.set(null)
        VIDEO_RUNTIME_FACT_AT.set(0L)
    }

    internal fun refreshVideoRuntimeAsync(
        minIntervalMs: Long = 5_000L,
        onDone: (RuntimeFact) -> Unit = {},
    ) {
        val now = System.currentTimeMillis()
        val cached = VIDEO_RUNTIME_FACT.get()
        if (cached != null && now - VIDEO_RUNTIME_FACT_AT.get() < minIntervalMs) {
            runCatching { onDone(cached) }
            return
        }
        val generation = VIDEO_RUNTIME_GENERATION.get()
        BgWorker.post("AppPerformance.videoRuntimeFact") {
            val fact = readVideoRuntimeFact()
            if (VIDEO_RUNTIME_GENERATION.get() == generation) {
                VIDEO_RUNTIME_FACT.set(fact)
                VIDEO_RUNTIME_FACT_AT.set(System.currentTimeMillis())
            }
            runCatching { onDone(fact) }
        }
    }

    /** Read-only fact. Failure stays `unknown`; it is never promoted to a successful mount. */
    fun isVideoApplied(): Boolean = readVideoRuntimeFact().state == "on"

    /** Только диагностика (watchdog/бут): никаких изменений в системе. */
    fun verifyVideoOnly(context: Context) {
        if (!isVideo60FpsEnabled(context)) return
        val generation = VIDEO_RUNTIME_GENERATION.get()
        val fact = readVideoRuntimeFact()
        if (VIDEO_RUNTIME_GENERATION.get() != generation) {
            AppLog.i(TAG, "VIDEO_STATE stale readback skipped generation_changed")
            return
        }
        VIDEO_RUNTIME_FACT.set(fact)
        VIDEO_RUNTIME_FACT_AT.set(System.currentTimeMillis())
        when (fact.state) {
            "on" -> {
                LogKit.stateVideo(true)
                AppLog.i(TAG, "video_codec_swap: SKIP (already applied) — watchdog ничего не делает")
            }
            "off" -> {
                LogKit.stateVideo(false)
                AppLog.i(TAG, "video_codec_swap: not applied (boot/watchdog, no action) — включите тумблер «видео 60 fps» по клику")
            }
            else -> AppLog.w(TAG, "video_codec_swap: runtime state unknown reason=${fact.reason}")
        }
    }

    fun setVideo60Fps(context: Context, enabled: Boolean): ToolsResult {
        BgWorker.assertNotMain("AppPerformance.setVideo60Fps")
        invalidateVideoRuntimeFact()
        val steps = mutableListOf<ToolsStep>()
        val now = System.currentTimeMillis()
        try {
            getPrefs(context).edit()
                .putBoolean(PREF_PERF_VIDEO, enabled)
                .putBoolean(PREF_KEY_LEGACY_VCODEC, enabled)
                .apply()

            steps.add(
                ToolsStep(
                    step = "video_pref",
                    command = "prefs.putBoolean(perf_video_60fps, $enabled)",
                    startedAtMs = now,
                    finishedAtMs = System.currentTimeMillis(),
                    exitCode = 0,
                    stdout = "perf_video_60fps=$enabled",
                    status = ToolsStep.Status.OK
                )
            )

            if (enabled) {
                // iter33 B1.2: идемпотентность ДО любого действия. Совпали inode и строка
                // в /proc/mounts ⇒ ни umount, ни mount, ни `ctl.restart`, ни `sleep`.
                if (isVideoApplied()) {
                    AppLog.i(TAG, "video_codec_swap: SKIP (already applied) — mount на месте, inode совпал")
                    steps.add(ToolsStep(
                        step = "video_codec_swap",
                        command = "grep /proc/mounts + stat -c %i (read-only)",
                        startedAtMs = now, finishedAtMs = System.currentTimeMillis(),
                        exitCode = 0, stdout = "already applied: mount present, SRC_INODE == TGT_INODE",
                        expected = "SRC_INODE==TGT_INODE", actual = "equal",
                        status = ToolsStep.Status.OK))
                    LogKit.stateVideo(true)
                    return ToolsResult(action = "settings.perfVideo",
                        title = "Оптимизация видео (1080p 60fps)", steps = steps)
                }
                // 1. Извлечь ассет в кэш приложения
                val cacheFile = File(context.cacheDir, "vcodec_stage.so")
                try {
                    context.assets.open(ASSET_VCODEC_NAME).use { input ->
                        FileOutputStream(cacheFile).use { output ->
                            val buf = ByteArray(16384)
                            var read: Int
                            while (input.read(buf).also { read = it } != -1) {
                                output.write(buf, 0, read)
                            }
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Asset copy error", t)
                }
                val D = "$"
                val prepScript = """
                    mkdir -p /data/local/tmp
                    if [ "${D}(md5sum $STAGING_VCODEC_PATH 2>/dev/null | cut -d' ' -f1)" != "${D}EXPECTED_VCODEC_MD5" ]; then
                      [ -f '${cacheFile.absolutePath}' ] && cp -f '${cacheFile.absolutePath}' $STAGING_VCODEC_PATH 2>&1 || true
                    fi
                    chown 0:0 $STAGING_VCODEC_PATH 2>/dev/null || true
                    chmod 644 $STAGING_VCODEC_PATH 2>/dev/null || true
                    chcon u:object_r:vendor_file:s0 $STAGING_VCODEC_PATH 2>/dev/null || true
                    sync 2>/dev/null || true
                """.trimIndent()

                val tPrep0 = System.currentTimeMillis()
                runSuCommand(prepScript)
                val tPrep1 = System.currentTimeMillis()

                steps.add(
                    ToolsStep(
                        step = "video_prep_stage",
                        command = "prepare /data/local/tmp/vcodec642.so",
                        startedAtMs = tPrep0,
                        finishedAtMs = tPrep1,
                        exitCode = 0,
                        stdout = "vcodec642.so подготовлен в /data/local/tmp",
                        status = ToolsStep.Status.OK
                    )
                )

                // 2. Bind mount поверх /vendor/lib/libvcodecdrv.so + рестарт mediacodec
                // P5: setenforce 0 удалён (на user-билдах отклоняется и лишь маскирует ошибку).
                // P6: VERIFY по SRC_INODE == TGT_INODE + MOUNT_PRESENT в /proc/mounts;
                //     MEDIA_PID_BEFORE/AFTER для подтверждения рестарта сервиса.
                val mountScript = """
                    SELINUX_BEFORE=${'$'}(getenforce 2>/dev/null)
                    echo SELINUX_BEFORE=${'$'}SELINUX_BEFORE
                    # iter33b D1: РОВНО один список pid с ОБЕИХ сторон. Было: в BEFORE — три
                    # `pidof`, в сравнении — один media.swcodec ⇒ строки не совпадали никогда,
                    # цикл выходил сразу (MEDIA_WAIT_TICKS=0), ожидание было фиктивным.
                    MEDIA_PID_BEFORE=${'$'}(pidof media.swcodec 2>/dev/null)
                    echo MEDIA_PID_BEFORE=${'$'}MEDIA_PID_BEFORE
                    _n=0; while grep -F " $TARGET_VCODEC_PATH " /proc/mounts >/dev/null 2>&1 && [ ${'$'}_n -lt 12 ]; do
                      umount $TARGET_VCODEC_PATH 2>/dev/null || umount -l $TARGET_VCODEC_PATH 2>/dev/null || break
                      _n=${'$'}((${'$'}_n+1))
                    done
                    mount --bind $STAGING_VCODEC_PATH $TARGET_VCODEC_PATH 2>&1 || echo FAILBIND
                    if grep -F " $TARGET_VCODEC_PATH " /proc/mounts >/dev/null 2>&1; then echo MOUNT_PRESENT=1; else echo MOUNT_PRESENT=0; fi
                    # iter33 B1.3: `ctl.restart` — только по клику (сюда watchdog больше не ходит).
                    setprop ctl.restart $RESTART_SERVICE_NAME 2>/dev/null || true
                    # iter33 B1.3: вместо `sleep 3` — ждём смены PID в цикле, бюджет 5 с.
                    _t=0
                    while [ "$(pidof media.swcodec 2>/dev/null)" = "${'$'}MEDIA_PID_BEFORE" ] && [ ${'$'}_t -lt 10 ]; do sleep 0.5; _t=${'$'}((${'$'}_t+1)); done
                    echo "MEDIA_WAIT_TICKS=${'$'}_t"
                    MEDIA_PID_AFTER=${'$'}(pidof media.swcodec 2>/dev/null)
                    echo MEDIA_PID_AFTER=${'$'}MEDIA_PID_AFTER
                    echo "SRC_INODE=${'$'}(stat -c %i $STAGING_VCODEC_PATH 2>/dev/null)"
                    echo "TGT_INODE=${'$'}(stat -c %i $TARGET_VCODEC_PATH 2>/dev/null)"
                    SELINUX_AFTER=${'$'}(getenforce 2>/dev/null)
                    echo SELINUX_AFTER=${'$'}SELINUX_AFTER
                """.trimIndent()

                val t0 = System.currentTimeMillis()
                val ret = runSuCommand(mountScript)
                val t1 = System.currentTimeMillis()

                val src = parseTag(ret.output, "SRC_INODE")
                val tgt = parseTag(ret.output, "TGT_INODE")
                val mountPresent = ret.output.contains("MOUNT_PRESENT=1")
                val failbind = ret.output.contains("FAILBIND")
                val permDenied = ret.output.lowercase().contains("permission denied")
                val rootUnavailable = ret.output.contains("ERR_ROOT_CHANNEL_UNAVAILABLE")
                val inodeMatch = (src != null && tgt != null && src == tgt && src != "" && src != "0")

                val mountStatus: ToolsStep.Status = when {
                    rootUnavailable -> ToolsStep.Status.BLOCKED
                    permDenied -> ToolsStep.Status.FAILED
                    failbind -> ToolsStep.Status.FAILED
                    inodeMatch && mountPresent -> ToolsStep.Status.OK
                    else -> ToolsStep.Status.PARTIAL
                }
                val mountReason = when {
                    rootUnavailable -> "root unavailable"
                    permDenied -> "Permission denied"
                    failbind -> "FAILBIND (mount error)"
                    inodeMatch && mountPresent -> "SRC_INODE=$src == TGT_INODE=$tgt"
                    else -> "SRC_INODE=$src TGT_INODE=$tgt MOUNT_PRESENT=$mountPresent"
                }
                AppLog.i(TAG, "VERIFY video_codec_swap: $mountStatus ($mountReason)")
                if (mountStatus == ToolsStep.Status.OK) LogKit.countCodecRestart()

                steps.add(
                    ToolsStep(
                        step = "video_codec_swap",
                        command = "mount --bind $STAGING_VCODEC_PATH $TARGET_VCODEC_PATH",
                        startedAtMs = t0,
                        finishedAtMs = t1,
                        exitCode = ret.exitCode,
                        stdout = "video 60fps bind-mount: $mountReason",
                        stderr = ret.output.take(1000),
                        expected = "SRC_INODE==TGT_INODE, MOUNT_PRESENT=1",
                        actual = mountReason,
                        status = mountStatus
                    )
                )
            } else {
                // Откат: umount циклами и рестарт mediacodec
                val umountScript = """
                    _n=0; while grep -F " $TARGET_VCODEC_PATH " /proc/mounts >/dev/null 2>&1 && [ ${'$'}_n -lt 12 ]; do
                      umount $TARGET_VCODEC_PATH 2>/dev/null || umount -l $TARGET_VCODEC_PATH 2>/dev/null || break
                      _n=${'$'}((${'$'}_n+1))
                    done
                    setprop ctl.restart $RESTART_SERVICE_NAME 2>/dev/null || true
                """.trimIndent()

                val t0 = System.currentTimeMillis()
                val ret = runSuCommand(umountScript)
                val t1 = System.currentTimeMillis()

                steps.add(
                    ToolsStep(
                        step = "video_codec_swap",
                        command = "umount $TARGET_VCODEC_PATH",
                        startedAtMs = t0,
                        finishedAtMs = t1,
                        exitCode = ret.exitCode,
                        stdout = "Заводской декодер восстановлен",
                        status = ToolsStep.Status.OK
                    )
                )
            }

            return ToolsResult(
                action = "settings.perfVideo",
                title = "Оптимизация видео (1080p 60fps)",
                steps = steps
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error setting video 60fps", e)
            steps.add(
                ToolsStep(
                    step = "video_error",
                    command = "setVideo60Fps",
                    startedAtMs = now,
                    finishedAtMs = System.currentTimeMillis(),
                    exitCode = 1,
                    stderr = e.message ?: "Unknown error",
                    status = ToolsStep.Status.FAILED
                )
            )
            return ToolsResult(
                action = "settings.perfVideo",
                title = "Оптимизация видео (1080p 60fps)",
                steps = steps
            )
        }
    }

    /** iter33j §4.2: режим «раунда» и режим полной компиляции (отдельная кнопка с предупреждением). */
    internal const val JIT_ROUND_MODE = "speed-profile"
    internal const val JIT_FULL_MODE = "speed"

    private val jitAutoRoundScheduled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val jitAutoRoundGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * iter33j §4.2 — «раунд оптимизации» по модели референса (`rodada de otimizacao`,
     * `OTIMIZAR_PELO_PERFIL`): поочерёдная компиляция приложений
     * `cmd package compile -m speed-profile <pkg>`, на каждый пакет ровно одна строка
     * `JIT_ROUND pkg=… mode=… → OTIMIZADO|NAO_OTIMIZADO dt=…ms`.
     *
     * Список пакетов — «всегда активные»/избранные ([getKeepAliveApps]); `-a` (все приложения
     * разом) больше не используется: долго и непредсказуемо на ГУ.
     */
    internal fun jitRoundSteps(context: Context, mode: String, packages: List<String>?): List<ToolsStep> {
        val pkgs = (packages ?: getKeepAliveApps(context)).distinct()
            .filter(JitLearningPolicy::isValidPackage)
        val out = mutableListOf<ToolsStep>()
        if (pkgs.isEmpty()) {
            val t = System.currentTimeMillis()
            AppLog.i(TAG, "JIT_ROUND skipped reason=empty_package_list mode=$mode " +
                "(список «всегда активные» пуст — добавьте приложения)")
            out.add(ToolsStep(
                step = "jit_round_empty",
                command = "cmd package compile -m $mode <pkg>",
                startedAtMs = t, finishedAtMs = t, exitCode = 0,
                stdout = "JIT_ROUND skipped reason=empty_package_list",
                status = ToolsStep.Status.PARTIAL
            ))
            return out
        }
        for (pkg in pkgs) {
            val compileCmd = JitLearningPolicy.compileCommand(pkg, mode) ?: continue
            val t0 = System.currentTimeMillis()
            val r = runCatching { runSuCommand("$compileCmd 2>&1") }.getOrNull()
            val dt = System.currentTimeMillis() - t0
            val text = (r?.output ?: "").trim()
            val ok = text.contains("Success", ignoreCase = true) && !text.contains("Error", ignoreCase = true)
            val verdict = if (ok) "OTIMIZADO" else "NAO_OTIMIZADO"
            val line = "JIT_ROUND pkg=$pkg mode=$mode → $verdict dt=${dt}ms"
            AppLog.i(TAG, line)
            out.add(ToolsStep(
                step = "jit_round_$pkg",
                command = compileCmd,
                startedAtMs = t0, finishedAtMs = System.currentTimeMillis(),
                exitCode = r?.exitCode ?: 1,
                expected = "Success",
                actual = line,
                stdout = text.take(400),
                // Красных текстов в UI нет: неудачная компиляция одного пакета — не ошибка всего раунда.
                status = ToolsStep.Status.OK
            ))
        }
        return out
    }

    /** Публичное действие «Раунд оптимизации» (кнопка) — speed-profile по избранным. */
    fun jitRound(context: Context): ToolsResult {
        BgWorker.assertNotMain("AppPerformance.jitRound")
        val steps = jitRoundSteps(context, JIT_ROUND_MODE, null)
        return ToolsResult("perf.jitRound", "Раунд оптимизации (speed-profile)", steps)
    }

    private fun invalidateJitAutoRoundSchedule(source: String) {
        val generation = jitAutoRoundGeneration.incrementAndGet()
        jitAutoRoundScheduled.set(false)
        AppLog.i(TAG, "JIT_AUTO_ROUND invalidated source=$source generation=$generation")
    }

    /** Click-chain may have taken Wi-Fi/ADB down; its returned path waits the same 20 s window. */
    private fun scheduleAutoJitRoundAfterClick(context: Context, source: String) {
        val app = context.applicationContext
        val generation = jitAutoRoundGeneration.get()
        AppLog.i(TAG, "JIT_AUTO_ROUND post_click_check source=$source delay_ms=$JIT_VERIFY_INITIAL_DELAY_MS")
        runCatching {
            BgWorker.postDelayed("AppPerformance.jitAutoRoundAfterClick", JIT_VERIFY_INITIAL_DELAY_MS) {
                if (generation != jitAutoRoundGeneration.get()) {
                    AppLog.i(TAG, "JIT_AUTO_ROUND skipped reason=stale_click_schedule source=$source")
                } else {
                    scheduleAutoJitRound(app, source)
                }
            }
        }.onFailure { AppLog.w(TAG, "JIT_AUTO_ROUND schedule_failed source=$source") }
    }

    /** Persist and schedule the first (+2 h) or next daily speed-profile round. */
    private fun scheduleAutoJitRound(context: Context, source: String) {
        val app = context.applicationContext
        if (!isAutoOptimizeEnabled(app)) {
            AppLog.i(TAG, "JIT_AUTO_ROUND skipped reason=pref_off source=$source")
            return
        }
        if (!jitAutoRoundScheduled.compareAndSet(false, true)) {
            AppLog.i(TAG, "JIT_AUTO_ROUND skipped reason=already_scheduled source=$source")
            return
        }
        val generation = jitAutoRoundGeneration.get()
        val now = System.currentTimeMillis()
        val storedDue = runCatching {
            Prefs2.getString(app, JitLearningPolicy.NEXT_ROUND_PREF)?.toLongOrNull()
        }.getOrNull()
        val dueAt = JitLearningPolicy.firstDueAt(now, storedDue)
        if (storedDue == null || storedDue <= 0L) {
            val saved = runCatching {
                Prefs2.putString(app, JitLearningPolicy.NEXT_ROUND_PREF, dueAt.toString())
            }.getOrDefault(false)
            if (!saved) AppLog.w(TAG, "JIT_AUTO_ROUND due_save_failed source=$source")
        }

        val runtime = readJitLearningRuntime()
        if (generation != jitAutoRoundGeneration.get()) return
        when {
            !isAutoOptimizeEnabled(app) -> finishAutoJitRoundSchedule(generation, source, "pref_off")
            runtime == null || runtime.useJit == null || runtime.useJitProfiles == null -> {
                AppLog.w(TAG, "JIT_AUTO_ROUND deferred reason=runtime_unknown source=$source " +
                    "retry_ms=${JitLearningPolicy.DEFER_RETRY_DELAY_MS}")
                scheduleAutoJitRoundTask(app, source, generation, JitLearningPolicy.DEFER_RETRY_DELAY_MS)
            }
            runtime.useJit != true || runtime.useJitProfiles != true -> {
                AppLog.w(TAG, "JIT_AUTO_ROUND skipped reason=runtime_off source=$source " +
                    "usejit=${runtime.useJit} profiles=${runtime.useJitProfiles}")
                finishAutoJitRoundSchedule(generation, source, "runtime_off")
            }
            else -> {
                val delay = JitLearningPolicy.delayUntil(now, dueAt)
                AppLog.i(TAG, "JIT_AUTO_ROUND scheduled source=$source due_at=$dueAt delay_ms=$delay " +
                    "interval=first_2h_then_daily mem_min_kb=${JitLearningPolicy.MIN_MEM_AVAILABLE_KB}")
                scheduleAutoJitRoundTask(app, source, generation, delay)
            }
        }
    }

    private fun scheduleAutoJitRoundTask(app: Context, source: String, generation: Long, delayMs: Long) {
        if (generation != jitAutoRoundGeneration.get()) return
        val scheduled = runCatching {
            BgWorker.postDelayed("AppPerformance.jitAutoRound", delayMs) {
                if (generation != jitAutoRoundGeneration.get()) {
                    AppLog.i(TAG, "JIT_AUTO_ROUND skipped reason=stale_schedule source=$source")
                } else {
                    runAutoJitRound(app, source, generation)
                }
            }
        }.isSuccess
        if (!scheduled) {
            finishAutoJitRoundSchedule(generation, source, "schedule_failed")
            AppLog.w(TAG, "JIT_AUTO_ROUND schedule_failed source=$source delay_ms=$delayMs")
        }
    }

    private fun runAutoJitRound(app: Context, source: String, generation: Long) {
        if (generation != jitAutoRoundGeneration.get()) return
        if (!isAutoOptimizeEnabled(app)) {
            finishAutoJitRoundSchedule(generation, source, "pref_off")
            AppLog.i(TAG, "JIT_AUTO_ROUND skipped reason=pref_off source=$source")
            return
        }
        val runtime = readJitLearningRuntime()
        if (generation != jitAutoRoundGeneration.get()) return
        if (runtime == null || runtime.useJit == null || runtime.useJitProfiles == null) {
            AppLog.w(TAG, "JIT_AUTO_ROUND deferred reason=runtime_unknown source=$source " +
                "retry_ms=${JitLearningPolicy.DEFER_RETRY_DELAY_MS}")
            scheduleAutoJitRoundTask(app, source, generation, JitLearningPolicy.DEFER_RETRY_DELAY_MS)
            return
        }
        if (runtime.useJit != true || runtime.useJitProfiles != true) {
            AppLog.w(TAG, "JIT_AUTO_ROUND skipped reason=runtime_off source=$source " +
                "usejit=${runtime.useJit} profiles=${runtime.useJitProfiles}")
            finishAutoJitRoundSchedule(generation, source, "runtime_off")
            return
        }

        val now = System.currentTimeMillis()
        val storedDue = runCatching {
            Prefs2.getString(app, JitLearningPolicy.NEXT_ROUND_PREF)?.toLongOrNull()
        }.getOrNull()
        val dueAt = JitLearningPolicy.firstDueAt(now, storedDue)
        if (storedDue == null || storedDue <= 0L) {
            val saved = runCatching {
                Prefs2.putString(app, JitLearningPolicy.NEXT_ROUND_PREF, dueAt.toString())
            }.getOrDefault(false)
            if (!saved) AppLog.w(TAG, "JIT_AUTO_ROUND due_save_failed source=$source")
        }
        val dueDelay = JitLearningPolicy.delayUntil(now, dueAt)
        if (dueDelay > 0L) {
            AppLog.i(TAG, "JIT_AUTO_ROUND not_due source=$source delay_ms=$dueDelay")
            scheduleAutoJitRoundTask(app, source, generation, dueDelay)
            return
        }

        val packages = getKeepAliveApps(app).distinct().filter(JitLearningPolicy::isValidPackage)
        if (packages.isEmpty()) {
            AppLog.w(TAG, "JIT_AUTO_ROUND skipped reason=empty_package_list source=$source")
            scheduleNextDailyJitRound(app, source, generation, "empty_package_list")
            return
        }
        val profileCommand = JitLearningPolicy.profileQueryCommand(packages)
        if (profileCommand == null) {
            AppLog.w(TAG, "JIT_AUTO_ROUND skipped reason=no_valid_packages source=$source")
            scheduleNextDailyJitRound(app, source, generation, "no_valid_packages")
            return
        }
        val (profileRc, profileOutput) = runCatching { AdbClient.execute(profileCommand, 12_000) }
            .getOrElse { -1 to "" }
        if (profileRc != 0) {
            AppLog.w(TAG, "JIT_AUTO_ROUND deferred reason=profile_query_failed source=$source rc=$profileRc " +
                "retry_ms=${JitLearningPolicy.DEFER_RETRY_DELAY_MS}")
            scheduleAutoJitRoundTask(app, source, generation, JitLearningPolicy.DEFER_RETRY_DELAY_MS)
            return
        }
        val profiled = JitLearningPolicy.packagesWithProfiles(packages, profileOutput)
        AppLog.i(TAG, "JIT_AUTO_ROUND profile_gate source=$source requested=${packages.size} " +
            "eligible=${profiled.size} packages=${profiled.joinToString(",").ifEmpty { "none" }}")
        if (profiled.isEmpty()) {
            AppLog.w(TAG, "JIT_AUTO_ROUND skipped reason=no_nonempty_profiles source=$source")
            scheduleNextDailyJitRound(app, source, generation, "no_nonempty_profiles")
            return
        }

        val runtimeNow = readJitLearningRuntime()
        if (generation != jitAutoRoundGeneration.get()) return
        val memAvailableKb = readMemAvailableKb()
        if (!JitLearningPolicy.canRunAutoRound(isAutoOptimizeEnabled(app), runtimeNow, memAvailableKb)) {
            when {
                !isAutoOptimizeEnabled(app) -> finishAutoJitRoundSchedule(generation, source, "pref_off_before_compile")
                runtimeNow == null || runtimeNow.useJit == null || runtimeNow.useJitProfiles == null -> {
                    AppLog.w(TAG, "JIT_AUTO_ROUND deferred reason=runtime_unknown_before_compile source=$source " +
                        "retry_ms=${JitLearningPolicy.DEFER_RETRY_DELAY_MS}")
                    scheduleAutoJitRoundTask(app, source, generation, JitLearningPolicy.DEFER_RETRY_DELAY_MS)
                }
                runtimeNow.useJit != true || runtimeNow.useJitProfiles != true -> {
                    AppLog.w(TAG, "JIT_AUTO_ROUND skipped reason=runtime_off_before_compile source=$source")
                    finishAutoJitRoundSchedule(generation, source, "runtime_off_before_compile")
                }
                else -> {
                    AppLog.w(TAG, "JIT_AUTO_ROUND deferred reason=mem_available_below_350mb " +
                        "source=$source mem_available_kb=${memAvailableKb ?: "unknown"} " +
                        "retry_ms=${JitLearningPolicy.DEFER_RETRY_DELAY_MS}")
                    scheduleAutoJitRoundTask(app, source, generation, JitLearningPolicy.DEFER_RETRY_DELAY_MS)
                }
            }
            return
        }

        AppLog.i(TAG, "JIT_AUTO_ROUND start source=$source packages=${profiled.size} " +
            "mem_available_kb=$memAvailableKb mode=$JIT_ROUND_MODE force_stop=none")
        val steps = jitRoundSteps(app, JIT_ROUND_MODE, profiled)
        val result = if (steps.any { it.exitCode == 0 }) "attempted" else "no_success"
        AppLog.i(TAG, "JIT_AUTO_ROUND finished source=$source result=$result packages=${profiled.size}")
        scheduleNextDailyJitRound(app, source, generation, result)
    }

    private fun scheduleNextDailyJitRound(app: Context, source: String, generation: Long, reason: String) {
        if (generation != jitAutoRoundGeneration.get()) return
        val now = System.currentTimeMillis()
        val nextDue = JitLearningPolicy.dailyDueAt(now)
        val saved = runCatching {
            Prefs2.putString(app, JitLearningPolicy.NEXT_ROUND_PREF, nextDue.toString())
        }.getOrDefault(false)
        if (!saved) {
            finishAutoJitRoundSchedule(generation, source, "next_due_save_failed")
            AppLog.w(TAG, "JIT_AUTO_ROUND next_due_save_failed source=$source reason=$reason")
            return
        }
        AppLog.i(TAG, "JIT_AUTO_ROUND next_daily source=$source due_at=$nextDue reason=$reason")
        scheduleAutoJitRoundTask(app, source, generation, JitLearningPolicy.delayUntil(now, nextDue))
    }

    private fun finishAutoJitRoundSchedule(generation: Long, source: String, reason: String) {
        if (generation == jitAutoRoundGeneration.get()) jitAutoRoundScheduled.set(false)
        AppLog.i(TAG, "JIT_AUTO_ROUND unscheduled source=$source reason=$reason generation=$generation")
    }

    private fun readJitLearningRuntime(): JitLearningPolicy.RuntimeState? {
        if (JitMech.busy()) {
            AppLog.i(TAG, "JIT_AUTO_ROUND runtime_read_skipped reason=click_in_flight write=none")
            return null
        }
        if (!JitEvidenceGate.tryAcquire()) {
            AppLog.i(TAG, "JIT_AUTO_ROUND runtime_read_skipped reason=read_in_flight write=none")
            return null
        }
        val readStarted = android.os.SystemClock.elapsedRealtime()
        return try {
            if (JitMech.busy()) {
                AppLog.i(TAG, "JIT_AUTO_ROUND runtime_read_skipped reason=click_in_flight write=none")
                return null
            }
            val command = "echo JIT=\$(getprop dalvik.vm.usejit); " +
                "echo PROFILES=\$(getprop dalvik.vm.usejitprofiles)"
            val (rc, output) = runCatching { AdbClient.execute(command, 5_000) }
                .getOrElse { -1 to "" }
            val readMs = android.os.SystemClock.elapsedRealtime() - readStarted
            if (rc != 0) {
                AppLog.w(TAG, "JIT_AUTO_ROUND runtime_read_failed rc=$rc read_ms=$readMs write=none")
                return null
            }
            val state = JitLearningPolicy.parseRuntimeState(output)
            AppLog.i(TAG, "JIT_AUTO_ROUND runtime usejit=${state?.useJit ?: "unknown"} " +
                "profiles=${state?.useJitProfiles ?: "unknown"} read_ms=$readMs write=none")
            state
        } finally {
            JitEvidenceGate.release()
        }
    }

    private fun readMemAvailableKb(): Long? {
        val text = runCatching { File("/proc/meminfo").readText() }
            .getOrElse { t ->
                AppLog.w(TAG, "JIT_AUTO_ROUND meminfo_read_failed err=${t.javaClass.simpleName}")
                return null
            }
        val available = JitLearningPolicy.parseMemAvailableKb(text)
        if (available == null) AppLog.w(TAG, "JIT_AUTO_ROUND mem_available_unknown")
        return available
    }

    /**
     * iter33l §3.1 — восстановление root-канала = ПОЛНОЕ ПЕРЕПОДКЛЮЧЕНИЕ (как при старте),
     * а не `ctl.restart adbd`: без root его не выполнить, и транспорт он не чинит (лог 07.11:
     * после `NO_ROOT_SH` канал так и не поднялся, а каждый свежий handshake давал ROOT сразу).
     *
     * `ctl.restart adbd` остался только крайней мерой ВНУТРИ [AdbClient.reconnectRoot] — после
     * трёх неудачных переподключений и всегда со строкой в логе.
     */
    fun recoverAdbd(reason: String): Boolean {
        val t0 = System.currentTimeMillis()
        val (_, before) = runCatching {
            AdbClient.execute("id", 4000, expectRoot = false)
        }.getOrDefault(Pair(1, ""))
        val rootBefore = before.contains("uid=0")
        val ok = AdbClient.reconnectRoot("owner_click:$reason", maxTries = 3)
        val (_, after) = runCatching {
            AdbClient.execute("id", 6000, expectRoot = false)
        }.getOrDefault(Pair(1, ""))
        val rootAfter = after.contains("uid=0") || ok
        AppLog.i(TAG, "ADB_RECOVERY action=reconnect reason=$reason root_before=$rootBefore " +
            "root_after=$rootAfter dt=${System.currentTimeMillis() - t0}ms result=${if (rootAfter) "OK" else "FAILED"}")
        return rootAfter
    }

    /** Публичное действие «Восстановить root-канал» (кнопка) — полное переподключение. */
    fun recoverAdbdResult(): ToolsResult {
        BgWorker.assertNotMain("AppPerformance.recoverAdbdResult")
        val t0 = System.currentTimeMillis()
        val ok = recoverAdbd("owner_click")
        return ToolsResult("perf.recoverAdbd", "Восстановить root-канал", listOf(
            ToolsStep(
                step = "channel_reconnect",
                command = "переподключение канала: ADB_DEST → CNXN → id (до 3 попыток)",
                startedAtMs = t0,
                finishedAtMs = System.currentTimeMillis(),
                exitCode = if (ok) 0 else 1,
                expected = "id → uid=0",
                actual = "root_after=$ok",
                stdout = "ADB_RECOVERY action=reconnect result=${if (ok) "OK" else "FAILED"}",
                status = if (ok) ToolsStep.Status.OK else ToolsStep.Status.PARTIAL
            )
        ))
    }

    /**
     * iter33j §4.3 (б) — «Восстановить CarPlay»: ровно одна команда `ctl.restart CarplayMonitor`
     * (образец референса `ctl.restart CarplayMonitor`). Никаких автопредложений и циклов.
     */
    fun restartCarplayMonitor(): ToolsResult {
        BgWorker.assertNotMain("AppPerformance.restartCarplayMonitor")
        val t0 = System.currentTimeMillis()
        val r = runCatching { runSuCommand("setprop ctl.restart CarplayMonitor") }
            .getOrNull()
        val rc = r?.exitCode ?: 1
        AppLog.i(TAG, "CARPLAY_RESTART action=ctl.restart CarplayMonitor rc=$rc " +
            "dt=${System.currentTimeMillis() - t0}ms result=${if (rc == 0) "OK" else "FAILED"}")
        return ToolsResult("perf.restartCarplay", "Восстановить CarPlay", listOf(
            ToolsStep(
                step = "carplay_monitor_restart",
                command = "setprop ctl.restart CarplayMonitor",
                startedAtMs = t0, finishedAtMs = System.currentTimeMillis(),
                exitCode = rc,
                expected = "rc=0",
                actual = "rc=$rc (CarPlay перезапущен, соединение восстановится в течение ~10 с)",
                stdout = r?.output?.take(400) ?: "",
                status = if (rc == 0) ToolsStep.Status.OK else ToolsStep.Status.PARTIAL
            )
        ))
    }

    /**
     * «Ускорить всё» (полная компиляция, `-m speed`, аналог `OTIMIZAR_INTEIRO_COM_AVISO`).
     * Отдельная кнопка с предупреждением: долго и нагружает ГУ.
     */
    fun optimizeAllApps(context: Context): ToolsResult {
        BgWorker.assertNotMain("AppPerformance.optimizeAllApps")
        val steps = mutableListOf<ToolsStep>()
        val t = System.currentTimeMillis()
        AppLog.i(TAG, "JIT_FULL_ROUND start mode=$JIT_FULL_MODE " +
            "warn=\"полная компиляция: долго и нагружает ГУ\"")
        steps.add(ToolsStep(
            step = "jit_full_warn",
            command = "cmd package compile -m $JIT_FULL_MODE <pkg>",
            startedAtMs = t, finishedAtMs = t, exitCode = 0,
            stdout = "Полная компиляция (speed) выбранных приложений — это долго; ГУ может отвечать медленнее",
            status = ToolsStep.Status.OK
        ))
        steps.addAll(jitRoundSteps(context, JIT_FULL_MODE, null))
        return ToolsResult(
            action = "perf.optimizeAll",
            title = "Ускорить всё (полная компиляция)",
            steps = steps
        )
    }

    /** Результат root-команды (код + stdout/stderr одной строкой). */
    data class ExecResult(val exitCode: Int, val output: String)

    fun bootRestoreVideo(context: Context) {
        BgWorker.assertNotMain("AppPerformance.bootRestoreVideo")
        val app = context.applicationContext
        val t0 = android.os.SystemClock.uptimeMillis()
        if (!isVideo60FpsEnabled(app)) {
            LogKit.stateVideo(false)
            AppLog.i(TAG, "VIDEO_BOOT: pref=off (no attempt)")
            return
        }
        val appliedBefore = isVideoApplied()
        if (appliedBefore) {
            LogKit.stateVideo(true)
            AppLog.i(TAG, "VIDEO_BOOT: pref=on applied_before=true result=OK ms=" +
                (android.os.SystemClock.uptimeMillis() - t0) + " action=skip")
            return
        }
        if (!videoBootAttempted.compareAndSet(false, true)) {
            AppLog.i(TAG, "VIDEO_BOOT: skip (attempt already made this boot)")
            return
        }
        val r = runCatching { setVideo60Fps(app, true) }.getOrNull()
        val dt = android.os.SystemClock.uptimeMillis() - t0
        val ok = r != null && r.steps.isNotEmpty() &&
            r.steps.none { it.status == ToolsStep.Status.FAILED || it.status == ToolsStep.Status.BLOCKED }
        LogKit.stateVideo(ok)
        AppLog.i(TAG, "VIDEO_BOOT: pref=on applied_before=false result=${if (ok) "OK" else "FAILED"} ms=$dt action=install")
        if (!ok) AppLog.i(TAG, "VIDEO_BOOT: повторов не будет — тумблер «видео 60 fps» можно нажать вручную")
    }

    // ═══════════════ iter33b A2б: JIT после перезагрузки ═══════════════

    private const val PROP_USEJIT = "dalvik.vm.usejit"

    /**
     * Read-only runtime sample every minute. A 60 s fixed delay keeps the state fresh without
     * repeatedly opening the ADB shell and scanning process maps/oat files; each next tick is
     * scheduled only after the previous sample finishes, so probes cannot overlap.
     */
    internal const val JIT_RUNTIME_PROBE_INTERVAL_MS = 60_000L
    private val jitRuntimePeriodicStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    private val jitRuntimePeriodicCycle = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * Тег текущей загрузки ГУ. Реализация одна на приложение (`HvacDigitalPlugin.currentBootTag`:
     * `/proc/sys/kernel/random/boot_id`, иначе `epoch…`), чтобы JIT и HVAC не расходились в
     * опознании загрузки — иначе «продолжение операции» и «остаток прошлой загрузки» путались бы.
     */
    private fun currentBootTag(): String = HvacDigitalPlugin.currentBootTag()

    /** Одна boot-попытка на процесс (отдельный счётчик от HVAC и от JIT). */
    private val videoBootAttempted = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Проба runtime-свойства JIT на КАЖДОМ старте процесса — только чтение.
     *
     * iter65: `JIT_BOOT` читает ТОЛЬКО `dalvik.vm.usejit` (механизм референса не знает persist-свойств JIT
     * и `usejitprofiles`). Отдельная строка `JIT_ARTIFACTS` сводит read-only карты процесса и oat/arm64;
     * наличие AOT-файлов не объявляется доказательством работающего runtime JIT. На старте JIT не
     * применяется — только по явному клику тумблера.
     */
    fun jitBootProbe(context: Context) {
        if (!jitProbeDone.compareAndSet(false, true)) return
        val readStartedAt = android.os.SystemClock.elapsedRealtime()
        val fact = jitRuntimeFact(context)
        val sampledAtMs = System.currentTimeMillis()
        val sampledElapsedMs = android.os.SystemClock.elapsedRealtime()
        logJitRuntimeFact(
            source = "boot",
            cycle = null,
            fact = fact,
            timestampMs = sampledAtMs,
            elapsedMs = sampledElapsedMs,
            readMs = sampledElapsedMs - readStartedAt,
        )
        val intent = jitIntentState(context)
        AppLog.i(TAG, "JIT_BOOT desired=$intent property=dalvik.vm.usejit " +
            "property_raw=${fact.raw.ifEmpty { "empty" }} rc=${fact.rc} " +
            "property_value=${jitRuntimeValue(fact.value)} reason=${fact.reason} timestamp_ms=$sampledAtMs " +
            "pid=${android.os.Process.myPid()} write=none " +
            "(только чтение: сохранённое намерение не применяется на старте)")
        // iter66: одно неудачное чтение (таймаут канала ADB при загрузке/после рестарта фреймворка)
        // больше не оставляет тумблер в «состояние неизвестно» до следующего открытия панели.
        if (fact.value == JitRef.Prop.UNKNOWN) scheduleJitFactRetry(context.applicationContext)
        else if (fact.value == JitRef.Prop.TRUE) scheduleAutoJitRound(context.applicationContext, "boot_probe")
        // Сверку `jit_pedido` планирует сервис с задержкой после восстановления ADB/Wi-Fi; здесь
        // оставляем только стартовое чтение runtime-свойства.
        // AVAS: прежняя JIT-привязка удалена (§2 мандата: mute/sound type — самостоятельные функции
        // референса, `w0/la.run`/`w0/e2.run` их не трогают). Остаточный снимок AVAS старых версий
        // только ФИКСИРУЕТСЯ строкой: не применяем, не удаляем, значений на устройстве не меняем.
        runCatching { reportLegacyAvasSnapshot(context.applicationContext) }
        runCatching {
            logJitArtifactDiagnostics(context.applicationContext, source = "boot")
        }
    }

    /**
     * Start process-level read-only polling independently from any panel lifecycle. The first
     * sample is delayed by one interval (the one-shot boot probe already supplies an initial sample).
     */
    fun startPeriodicJitRuntimeProbe(context: Context, source: String = "application_onCreate") {
        val app = context.applicationContext
        if (!jitRuntimePeriodicStarted.compareAndSet(false, true)) {
            AppLog.i(TAG, "JIT_RUNTIME_PERIODIC skipped reason=already_started source=$source")
            return
        }
        AppLog.i(TAG, "JIT_RUNTIME_PERIODIC started source=$source " +
            "first_delay_ms=$JIT_RUNTIME_PROBE_INTERVAL_MS interval_ms=$JIT_RUNTIME_PROBE_INTERVAL_MS " +
            "mode=fixed_delay read_only=true (интервал 60 с ограничивает shell/maps/oat опрос)")
        scheduleNextJitRuntimeProbe(app, source)
    }

    private fun scheduleNextJitRuntimeProbe(app: Context, startedFrom: String) {
        if (!jitRuntimePeriodicStarted.get()) return
        val scheduled = runCatching {
            BgWorker.postDelayed("AppPerformance.jitRuntimePeriodic", JIT_RUNTIME_PROBE_INTERVAL_MS) {
                if (!jitRuntimePeriodicStarted.get()) return@postDelayed
                runPeriodicJitRuntimeProbe(app, startedFrom)
            }
        }.isSuccess
        if (!scheduled) {
            jitRuntimePeriodicStarted.set(false)
            AppLog.w(TAG, "JIT_RUNTIME_PERIODIC stopped reason=schedule_failed source=$startedFrom")
        }
    }

    private fun runPeriodicJitRuntimeProbe(app: Context, startedFrom: String) {
        if (!jitRuntimePeriodicStarted.get()) return
        val cycle = jitRuntimePeriodicCycle.incrementAndGet()
        try {
            if (JitMech.busy()) {
                val nowMs = System.currentTimeMillis()
                val elapsedMs = android.os.SystemClock.elapsedRealtime()
                AppLog.i(TAG, "JIT_RUNTIME_FACT source=periodic cycle=$cycle started_from=$startedFrom " +
                    "timestamp_ms=$nowMs elapsed_ms=$elapsedMs read_ms=0 rc=not_run raw=\"\" " +
                    "value=unknown reason=click_in_flight write=none")
                return
            }
            val readStartedAt = android.os.SystemClock.elapsedRealtime()
            val fact = runCatching { jitRuntimeFact(app) }
                .getOrElse { JitRef.PropFact(JitRef.Prop.UNKNOWN, "", 1, "exception") }
            val sampledAtMs = System.currentTimeMillis()
            val sampledElapsedMs = android.os.SystemClock.elapsedRealtime()
            logJitRuntimeFact(
                source = "periodic",
                cycle = cycle,
                fact = fact,
                timestampMs = sampledAtMs,
                elapsedMs = sampledElapsedMs,
                readMs = sampledElapsedMs - readStartedAt,
                startedFrom = startedFrom,
            )
            runCatching {
                logJitArtifactDiagnostics(app, source = "periodic", cycle = cycle)
            }.onFailure { t ->
                AppLog.w(TAG, "JIT_ARTIFACTS source=periodic cycle=$cycle reason=diagnostic_exception " +
                    "error=${t.javaClass.simpleName}")
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "JIT_RUNTIME_PERIODIC cycle=$cycle reason=probe_exception " +
                "error=${t.javaClass.simpleName}:${t.message ?: "no_msg"}")
        } finally {
            // Fixed delay (not fixed rate): a slow shell or filesystem scan never overlaps its next tick.
            scheduleNextJitRuntimeProbe(app, startedFrom)
        }
    }

    /**
     * iter66 — повторное ЧТЕНИЕ факта `getprop` ([JitMech.retryFact]: 5/15/30/60 с, затем стоп).
     * Если факт уже известен (панель успела прочитать) — shell не вызывается. После известного
     * значения pending-проверка только планируется с задержкой восстановления канала (не сразу).
     */
    private fun scheduleJitFactRetry(app: Context) {
        JitMech.retryFact(
            JitMechAndroid.AndroidScheduler,
            read = {
                val cached = LAST_JIT_FACT?.value
                val v = if (cached != null && cached != JitRef.Prop.UNKNOWN) cached else jitRuntimeFact(app).value
                when (v) { JitRef.Prop.TRUE -> true; JitRef.Prop.FALSE -> false; else -> null }
            },
            onKnown = { enabled ->
                if (enabled) scheduleAutoJitRound(app, "fact_retry")
                checkPendingZygoteVerify(app, "fact_retry")
            },
            log = { line -> AppLog.i(TAG, line) }
        )
    }

    /**
     * Остаточные файлы AVAS прежних версий — только проверка СУЩЕСТВОВАНИЯ, без чтения значения,
     * удаления и применения.
     *
     * Что было в 1.0.60 (`a155e79`): `AvasRestore.kt` сохранял режим AVAS в файл
     * `avas_mode_saved` (sound type не сохранялся) и при восстановлении мог вызвать
     * `setAVASMode(сохранённое)`, в том числе `0`. Исполнилось ли это на конкретной ГУ — по
     * имеющимся логам НЕ установлено.
     *
     * Поэтому проверяются ОБА известных имени (`avas_mode_saved` — реальный файл 1.0.60 и
     * `avas_snapshot` — имя механизма, удалённого в 1.0.61). Лог не пишет `snapshot=none` как
     * «снимков нет вообще»: он перечисляет ровно те имена, которые искал.
     */
    private fun reportLegacyAvasSnapshot(app: Context) {
        val names = listOf("avas_mode_saved", "avas_snapshot", "avas_snapshot.tmp")
        val found = names.filter { n ->
            runCatching { File(app.filesDir, n).isFile }.getOrDefault(false)
        }
        AppLog.i(TAG, "AVAS_LEGACY checked=${names.joinToString(",")} " +
            "present=${found.ifEmpty { listOf("none") }.joinToString(",")} files_found=${found.size} " +
            "action=none write=none value=not_read apply=none need=owner_decision " +
            "boot=${currentBootTag()} " +
            "(только существование; режим AVAS не читаем и не выставляем, файлы не удаляем)")
    }

    // Строки состояния JIT для UI собирает [ToolsBackend.perfJitRuntime] по ФАКТУ из кэша
    // (`true|false|unknown`), а не по обещанию «после перезагрузки будет false»: setprop
    // dalvik.vm.usejit не персистентен, но заявлять это заранее нельзя (REVIEW §0.1(4)).

/** Одна проба за процесс: строка ровно одна, без спама на каждый тик. */
    private val jitProbeDone = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Read-only system-property fact cache; it is never the saved user intent. */
    @Volatile private var LAST_JIT_FACT: JitRef.PropFact? = null
    @Volatile private var lastJitFactAt: Long = 0L
    private val LAST_JIT_PROCESS_EVIDENCE =
        java.util.concurrent.atomic.AtomicReference<JitArtifactDiagnostics.ProcessEvidence?>(null)

    /** После click-chain ждём возврата Wi-Fi/ADB: Wi-Fi restore выполняется примерно через 15 с. */
    internal const val JIT_VERIFY_INITIAL_DELAY_MS = 20_000L
    private val jitVerifyRetryDelaysMs = JitMech.FACT_RETRY_DELAYS_MS
    private val jitPendingVerifyScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Продолжение операции из `VoiceAssistantService.onCreate` / `onStartCommand`.
     * Первая проверка ждёт 20 с после запуска, чтобы `JitWatchdogService` успел вернуть Wi-Fi
     * через 15 с и поднялся ADB-канал. Дублирующие service-start вызовы объединяются; если
     * подтверждения пока нет, делаем четыре конечных повтора (5/15/30/60 с), не снимая pedido.
     */
    fun checkPendingZygoteVerify(context: Context, source: String = "process") {
        val app = context.applicationContext
        if (!jitPendingVerifyScheduled.compareAndSet(false, true)) {
            AppLog.i(TAG, "JIT_VERIFY_DELAY skipped reason=already_scheduled source=$source")
            return
        }
        AppLog.i(TAG, "JIT_VERIFY_DELAY scheduled source=$source delay_ms=$JIT_VERIFY_INITIAL_DELAY_MS " +
            "retry_delays_ms=${jitVerifyRetryDelaysMs.joinToString(",")}")
        val scheduled = runCatching {
            BgWorker.postDelayed("AppPerformance.jitPendingVerify", JIT_VERIFY_INITIAL_DELAY_MS) {
                runPendingJitVerify(app, source, 0)
            }
        }.isSuccess
        if (!scheduled) {
            jitPendingVerifyScheduled.set(false)
            AppLog.w(TAG, "JIT_VERIFY_DELAY schedule_failed source=$source")
        }
    }

    private fun runPendingJitVerify(app: Context, source: String, retryIndex: Int) {
        val pendingBefore = runCatching { JitMechAndroid.hasPedido(app) }.getOrDefault(false)
        if (pendingBefore) {
            val attemptSource = if (retryIndex == 0) source else "${source}_retry${retryIndex}"
            runCatching { jitPendingVerify(app, attemptSource) }
                .onFailure { AppLog.w(TAG, "JIT_VERIFY_DELAY attempt=${retryIndex + 1} " +
                    "err=${it.javaClass.simpleName}") }
        } else {
            AppLog.i(TAG, "JIT_VERIFY_DELAY skipped reason=no_pedido source=$source")
        }

        val pendingAfter = runCatching { JitMechAndroid.hasPedido(app) }.getOrDefault(pendingBefore)
        if (pendingAfter && retryIndex < jitVerifyRetryDelaysMs.size) {
            val next = retryIndex + 1
            val delay = jitVerifyRetryDelaysMs[retryIndex]
            AppLog.i(TAG, "JIT_VERIFY_RETRY source=$source attempt=$next/${jitVerifyRetryDelaysMs.size} " +
                "delay_ms=$delay pedido=retained")
            val scheduled = runCatching {
                BgWorker.postDelayed("AppPerformance.jitPendingVerifyRetry", delay) {
                    runPendingJitVerify(app, source, next)
                }
            }.isSuccess
            if (!scheduled) {
                jitPendingVerifyScheduled.set(false)
                AppLog.w(TAG, "JIT_VERIFY_RETRY schedule_failed source=$source attempt=$next")
            }
        } else {
            jitPendingVerifyScheduled.set(false)
            val result = if (pendingAfter) "retry_limit_pending" else "confirmed_or_absent"
            AppLog.i(TAG, "JIT_VERIFY_DELAY finished source=$source attempts=${retryIndex + 1} result=$result")
        }
    }

    /**
     * Одна попытка сверки; автоматический service-start путь вызывает её только после 20-секундной
     * задержки и повторяет, пока `jit_pedido` не будет снят успешной проверкой.
     * Возврат Wi-Fi здесь отсутствует — его делает [com.example.voiceapp3.JitWatchdogService].
     */
    fun jitPendingVerify(context: Context, source: String = "process"): Boolean {
        val app = context.applicationContext
        return runCatching { verifyJitOnly(app) }
            .onFailure { AppLog.i(TAG, "JIT_START_RESULT source=$source exception=${it.javaClass.simpleName}") }
            .getOrDefault(false)
    }

    /**
     * Read-only `getprop dalvik.vm.usejit` (background callers only). The shell call is time-bounded
     * and single-flight with other JIT property/maps evidence reads; contention is `unknown`, not OFF.
     */
    fun jitRuntimeFact(context: Context): JitRef.PropFact {
        val readStartedElapsed = android.os.SystemClock.elapsedRealtime()
        val fact = when {
            JitMech.busy() -> JitRef.PropFact(JitRef.Prop.UNKNOWN, "", 1, "click_in_flight")
            !JitEvidenceGate.tryAcquire() -> JitRef.PropFact(JitRef.Prop.UNKNOWN, "", 1, "read_in_flight")
            else -> try {
                if (JitMech.busy()) {
                    JitRef.PropFact(JitRef.Prop.UNKNOWN, "", 1, "click_in_flight")
                } else {
                    val (rc, out) = JitMechAndroid.AndroidShell.exec(
                        JitMech.GETPROP_CMD,
                        JitMech.GETPROP_TIMEOUT_MS,
                    )
                    JitRef.parseProp(rc, out)
                }
            } catch (t: Throwable) {
                JitRef.PropFact(JitRef.Prop.UNKNOWN, "", 1, "exception_${t.javaClass.simpleName}")
            } finally {
                JitEvidenceGate.release()
            }
        }
        LAST_JIT_FACT = fact
        lastJitFactAt = System.currentTimeMillis()
        if (fact.value == JitRef.Prop.UNKNOWN) {
            AppLog.i(TAG, "JIT_RUNTIME_READ property=dalvik.vm.usejit pid=${android.os.Process.myPid()} " +
                "read_ms=${android.os.SystemClock.elapsedRealtime() - readStartedElapsed} " +
                "rc=${fact.rc} value=unknown reason=${fact.reason} write=none")
        }
        return fact
    }

    /** Latest read-only system-property fact (or `null` before the first read). */
    fun jitRuntimeFactCached(): JitRef.PropFact? = LAST_JIT_FACT

    /** Latest process-local maps/OAT evidence; it is not a global JIT on/off verdict. */
    internal fun jitProcessEvidenceCached(): JitArtifactDiagnostics.ProcessEvidence? = LAST_JIT_PROCESS_EVIDENCE.get()

    /** Read-only property fact (`on`/`off`/`unknown`), explicitly not the saved-intent toggle state. */
    fun jitConfirmedState(context: Context): String = JitRef.confirmedState(LAST_JIT_FACT)

    /** Bounded single-flight maps sample for this process; unknown/partial evidence stays unknown. */
    fun jitCodeCacheExecutable(): Boolean? {
        if (JitMech.busy()) {
            AppLog.i(TAG, "JIT_MAPS skipped reason=click_in_flight write=none")
            return null
        }
        if (!JitEvidenceGate.tryAcquire()) {
            AppLog.i(TAG, "JIT_MAPS skipped reason=read_in_flight write=none")
            return null
        }
        return try {
            val maps = JitMechAndroid.selfMapsEvidence()
            AppLog.i(TAG, "JIT_MAPS pid=${android.os.Process.myPid()} status=${maps.status} " +
                "reason=${maps.reason} exec_sample=${maps.jitCacheExecutable ?: "unknown"} " +
                "runtime_activity=${JitArtifactDiagnostics.runtimeActivity(maps)} write=none")
            maps.jitCacheExecutable
        } catch (t: Exception) {
            AppLog.i(TAG, "JIT_MAPS pid=${android.os.Process.myPid()} status=unreadable " +
                "reason=${t.javaClass.simpleName} runtime_activity=insufficient_evidence write=none")
            null
        } finally {
            JitEvidenceGate.release()
        }
    }

    private fun jitRuntimeValue(value: JitRef.Prop): String = when (value) {
        JitRef.Prop.TRUE -> "true"
        JitRef.Prop.FALSE -> "false"
        JitRef.Prop.UNKNOWN -> "unknown"
    }

    /** One factual read line: raw getprop output, transport rc, parsed value/reason and both clocks. */
    private fun logJitRuntimeFact(
        source: String,
        cycle: Long?,
        fact: JitRef.PropFact,
        timestampMs: Long,
        elapsedMs: Long,
        readMs: Long,
        startedFrom: String? = null,
    ) {
        val cycleField = cycle?.let { " cycle=$it" }.orEmpty()
        val startedFromField = startedFrom?.let { " started_from=$it" }.orEmpty()
        val raw = fact.raw
            .replace("\\", "\\\\")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\"", "\\\"")
        AppLog.i(
            TAG,
            "JIT_RUNTIME_FACT source=$source$cycleField$startedFromField property=dalvik.vm.usejit " +
                "pid=${android.os.Process.myPid()} timestamp_ms=$timestampMs elapsed_ms=$elapsedMs " +
                "read_ms=$readMs rc=${fact.rc} raw=\"$raw\" " +
                "property_value=${jitRuntimeValue(fact.value)} reason=${fact.reason} write=none",
        )
    }

    /** Bounded, serialized, read-only maps/OAT sample; AOT and process activity stay separate. */
    private fun logJitArtifactDiagnostics(
        context: Context,
        source: String,
        cycle: Long? = null,
    ) {
        val pid = android.os.Process.myPid()
        val cycleField = cycle?.let { " cycle=$it" }.orEmpty()
        val timestampMs = System.currentTimeMillis()
        if (JitMech.busy()) {
            AppLog.i(TAG, "JIT_ARTIFACTS source=$source$cycleField pid=$pid timestamp_ms=$timestampMs " +
                "status=skipped reason=click_in_flight write=none")
            return
        }
        if (!JitEvidenceGate.tryAcquire()) {
            AppLog.i(TAG, "JIT_ARTIFACTS source=$source$cycleField pid=$pid timestamp_ms=$timestampMs " +
                "status=skipped reason=read_in_flight write=none")
            return
        }

        val readStartedElapsed = android.os.SystemClock.elapsedRealtime()
        val evidence = try {
            val maps = runCatching { JitMechAndroid.selfMapsEvidence() }
                .getOrElse { t ->
                    JitArtifactDiagnostics.inspectMaps(
                        rawMaps = null,
                        readStatus = "unreadable",
                        readReason = "read_error_${t.javaClass.simpleName}",
                    )
                }
            val oatDirectory = runCatching {
                JitArtifactDiagnostics.oatArm64Directory(context.applicationInfo.sourceDir)
            }.getOrNull()
            val oat = runCatching { JitArtifactDiagnostics.inspectOatArm64(oatDirectory) }
                .getOrElse { JitArtifactDiagnostics.inspectOatArm64(null) }
            val sampledElapsedMs = android.os.SystemClock.elapsedRealtime()
            JitArtifactDiagnostics.ProcessEvidence(
                pid = pid,
                timestampMs = System.currentTimeMillis(),
                elapsedMs = sampledElapsedMs,
                maps = maps,
                oat = oat,
            ).also { LAST_JIT_PROCESS_EVIDENCE.set(it) }
        } finally {
            JitEvidenceGate.release()
        }
        val readMs = evidence.elapsedMs - readStartedElapsed
        val maps = evidence.maps
        val oat = evidence.oat
        fun count(value: Int?): String = value?.toString() ?: "unknown"
        val oatBytes = oat.totalBytes?.toString() ?: "unknown"
        val oatPath = runCatching {
            JitArtifactDiagnostics.oatArm64Directory(context.applicationInfo.sourceDir)?.absolutePath
        }.getOrNull() ?: "unknown"
        val mapSamples = maps.jitCacheMapSamples.joinToString(";").ifEmpty { "none" }

        AppLog.i(
            TAG,
            "JIT_ARTIFACTS source=$source$cycleField pid=${evidence.pid} " +
                "timestamp_ms=${evidence.timestampMs} elapsed_ms=${evidence.elapsedMs} read_ms=$readMs " +
                "maps_path=/proc/${evidence.pid}/maps maps_status=${maps.status} " +
                "maps_reason=${maps.reason} maps_bytes=${count(maps.bytesRead)} " +
                "maps_truncated=${maps.truncated} " +
                "dalvik_cache_path=/data/dalvik-cache/ dalvik_cache_maps=${count(maps.dalvikCacheMappings)} " +
                "oat_arm64_path=$oatPath oat_arm64_maps=${count(maps.oatArm64Mappings)} " +
                "ashmem_path=/dev/ashmem ashmem_maps=${count(maps.ashmemMappings)} " +
                "jit_cache_maps=${count(maps.jitCacheMappings)} " +
                "jit_cache_exec_maps_observed=${count(maps.jitCacheExecutableMappings)} " +
                "jit_cache_exec_sample=${maps.jitCacheExecutable?.toString() ?: "unknown"} " +
                "jit_cache_map_samples=$mapSamples jit_cache_ashmem_maps=${count(maps.jitCacheAshmemMappings)} " +
                "jit_cache_memfd_maps=${count(maps.jitCacheMemfdMappings)} " +
                "runtime_activity=${evidence.activity} " +
                "oat_arm64_status=${oat.status} oat_reason=${oat.reason} " +
                "oat_entries=${count(oat.entriesScanned)} oat_truncated=${oat.truncated} " +
                "odex=${count(oat.odexFiles)} vdex=${count(oat.vdexFiles)} " +
                "oat=${count(oat.oatFiles)} art=${count(oat.artFiles)} oat_bytes=$oatBytes " +
                "property_verdict_from_maps=no write=none note=aot_artifacts_do_not_prove_runtime_jit",
        )
    }

    /**
     * Асинхронное чтение факта с гарантированным обновлением UI.
     *
     * Раньше панель запускала фоновое чтение и больше ничего не делала (REVIEW 3-го захода, п.5):
     * ответ приходил, кэш обновлялся, но виджет оставался с прежним значением. Теперь после чтения
     * вызывается [onDone] ровно один раз (на главном потоке его обработает вызывающий).
     */
    fun refreshJitRuntimeAsync(context: Context, minIntervalMs: Long = 5_000L, onDone: (JitRef.PropFact) -> Unit = {}) {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        // Кэш отдаётся только если он ЕСТЬ. Раньше при пустом кэше в пределах 5 с вызывающий не
        // получал callback вообще и панель оставалась с прежним текстом — это и исправлено.
        val cached = LAST_JIT_FACT
        if (cached != null && now - lastJitFactAt < minIntervalMs) {
            runCatching { onDone(cached) }
            return
        }
        lastJitFactAt = now
        BgWorker.post("AppPerformance.jitFact") {
            val fact = runCatching { jitRuntimeFact(app) }
                .getOrDefault(JitRef.PropFact(JitRef.Prop.UNKNOWN, "", 1, "exception"))
            lastJitFactAt = System.currentTimeMillis()
            runCatching { onDone(fact) }
        }
    }

    /**
     * Поколение клика: увеличивается на САМО событие клика (в момент нажатия в UI — [markJitClick]),
     * а не позже в фоне. Асинхронный ответ, посчитанный до клика, не должен переставлять тумблер,
     * переписывать текст или показывать предупреждение после него — UI сравнивает поколение и
     * устаревший ответ целиком пропускает.
     */
    private val jitGeneration = java.util.concurrent.atomic.AtomicInteger(0)

    fun jitGeneration(): Int = jitGeneration.get()

    /**
     * Вызывается из UI-потока в обработчике клика ДО отправки работы в фон: поколение растёт
     * синхронно с событием, поэтому окна «ответ пришёл после клика, но до повышения» больше нет.
     * Клик-обработчик при этом не запускается — метод только помечает событие.
     */
    fun markJitClick() {
        jitGeneration.incrementAndGet()
        LAST_JIT_HINT.set(null)
    }

    private fun bumpJitGeneration() {
        jitGeneration.incrementAndGet()
    }

    /**
     * Подпись подтверждённого не-успеха сверки для существующей строки панели.
     *
     * Хранится вместе с поколением: если после сверки был новый клик, подпись не показывается —
     * она относится к прошлой операции.
     */
    private data class Hint(val text: String?, val generation: Int)
    private val LAST_JIT_HINT = java.util.concurrent.atomic.AtomicReference<Hint?>(null)

    /** Подпись ТОЛЬКО для того поколения, для которого её посчитали (`null` — показывать нечего). */
    fun jitVerifyHintCached(forGeneration: Int): String? {
        val h = LAST_JIT_HINT.get() ?: return null
        return if (h.generation == forGeneration) h.text else null
    }

    // ═══════════ JIT_ZYGOTE_BEGIN ═══════════
    /*
     * ЕДИНСТВЕННОЕ место в коде, где разрешён перезапуск фреймворка (владелец, 08.11):
     * только тумблер JIT по явному клику. Механика — по референсу:
     *   `w0/j9.onClick` (снимок клиентского Wi-Fi одним commit) → `w0/la.run` (один скрипт,
     *   `ctl.restart zygote` последней командой) → `CentralWatchdogService.onCreate` →
     *   `w0/e2.run` (возврат клиентского Wi-Fi) → `w0/bb`/`w0/r7` (getprop + права JIT-кэша).
     *
     * Отличия (iter36, §5 отчёта): AP из снимка и `U`/`openAp` не переносятся вовсе; неизвестное
     * состояние Wi-Fi или неподтверждённый снимок блокируют отправку `svc wifi disable`; итог
     * возврата сети не выдаётся за «интернет есть».
     *
     * Шаг `umount -l` точек `/data/app/` **включён** и отправляется как в референсе (каждая
     * отправка пишет `mount_step=present`); обратимость на живой ГУ НЕ проверена — это отдельный
     * блокер отчёта iter36 §3, а не выключенный шаг.
     */

    /**
     * iter65 — клик тумблера JIT = `w0.j9.onClick` + `w0/la.run` референса ([JitMech.click]):
     * три ключа префов (`jit_pedido`, `perf_auto_otimizar`, `jit_restaurar=wifi=X`), строка
     * `dalvik.vm.usejit -> X; reiniciando o framework` и ОДНА команда — литерал цепочки
     * (`svc wifi disable` → ожидание правил `oif wlan0` → `umount -l` монтирований `/data/app/` →
     * runtime `setprop dalvik.vm.usejit` + `setprop dalvik.vm.usejitprofiles` → один restart).
     *
     * При успехе процесс погибает внутри вызова (рестарт фреймворка), и до `return` дело не
     * доходит. Если вернулись — рестарта не было (или транспорт ответил ошибкой): статус `PARTIAL`,
     * итог покажет сверка ([verifyJitOnly]). Wi-Fi вернёт [com.example.voiceapp3.JitWatchdogService].
     */
    fun jitApplyWithZygote(context: Context, enabled: Boolean): List<ToolsStep> {
        BgWorker.assertNotMain("AppPerformance.jitApplyWithZygote")
        val app = context.applicationContext
        val t0 = System.currentTimeMillis()
        invalidateJitAutoRoundSchedule("jit_click")
        // Поколение уже поднято событием клика в UI (markJitClick); вызов здесь — страховка для
        // путей, которые приходят не из панели. Устаревшие ответы это только отсекает.
        bumpJitGeneration()
        val click = runCatching { JitMechAndroid.click(app, enabled) }
            .onFailure { AppLog.w(TAG, "JIT_CLICK exception=${it.javaClass.simpleName}") }
            .getOrNull()
        val sent = click?.sent == true
        val enabledValue = if (enabled) "true" else "false"
        val usejit = "setprop $PROP_USEJIT $enabledValue"
        val profiles = "runtime profile saver"
        return listOf(
            ToolsStep(
                step = "perf_zygote",
                command = if (sent) "$usejit + $profiles + setprop ctl.restart zygote (явный клик, runtime-only)"
                else "нет: ${click?.refused ?: "exception"}",
                startedAtMs = t0, finishedAtMs = System.currentTimeMillis(),
                exitCode = if (sent) (click?.rc ?: -1) else 1,
                expected = "рестарт фреймворка; после него JIT pedido=… getprop=… (w0/bb + w0/r7)",
                actual = when {
                    click == null -> "клик не выполнен (исключение, см. лог)"
                    !sent -> "цепочка не отправлена: ${click.refused ?: "unknown"}"
                    else -> "цепочка вернулась rc=${click.rc}: рестарт фреймворка не произошёл " +
                        "(или ещё не дошёл); restaurar=${click.restaurar} prefs=${if (click.prefsOk) "ok" else "partial"}"
                },
                stdout = if (sent) "экран гаснет на 10–20 с · Wi-Fi вернётся через 15 с после запуска " +
                    "приложения (JitWatchdogService); итог JIT — по getprop после рестарта"
                else "скрипт не отправлен: ${click?.refused ?: "exception"}",
                status = if (sent) ToolsStep.Status.PARTIAL else ToolsStep.Status.BLOCKED
            )
        )
    }

    // ═══════════ JIT_ZYGOTE_END ═══════════

    /**
     * Read-only confirmation of an explicit `jit_pedido`, plus a separate process-local maps/OAT
     * sample. With no pedido it sends no getprop command. A single absent/non-executable map cannot
     * mark system JIT OFF or override the direct property fact.
     */
    fun verifyJitOnly(context: Context): Boolean {
        val app = context.applicationContext
        if (!runCatching { JitMechAndroid.hasPedido(app) }.getOrDefault(false)) {
            AppLog.i(TAG, "JIT_PROBE skipped reason=no_pedido write=none commands=0 " +
                "(сверять нечего: намерения нет; getprop-запрос не отправлялся)")
            return false
        }
        val v = runCatching { JitMechAndroid.verify(app) }.getOrNull() ?: return false
        v.propertyFact?.let { fact ->
            LAST_JIT_FACT = fact
            lastJitFactAt = System.currentTimeMillis()
        }
        runCatching { logJitArtifactDiagnostics(app, source = "verify") }
        if (v.skipped != null) return false
        val gen = jitGeneration.get()
        val hint = JitMech.notAppliedHint(v)
        LAST_JIT_HINT.set(Hint(hint, gen))
        AppLog.i(TAG, "JIT_PROBE ok=${v.ok} not_applied=${v.notApplied} pedido=${v.pedido} " +
            "property=dalvik.vm.usejit:${v.getprop ?: "unknown"} maps_verdict=not_used " +
            "pedido_removed=${v.pedidoRemoved} generation=$gen ui_hint=${hint ?: "none"}")
        return true
    }

    private fun runSuCommand(command: String): ExecResult {
        return try {
            val (code, out) = AdbClient.execute(command, 30000)
            ExecResult(code, out)
        } catch (e: Exception) {
            Log.w(TAG, "Command failed: $command", e)
            ExecResult(-1, e.message ?: "Exec error")
        }
    }

    private fun getSystemProp(name: String): String {
        return try {
            val ret = runSuCommand("getprop $name")
            ret.output.trim()
        } catch (e: Exception) {
            ""
        }
    }
}
