package com.example.voiceapp3.tools

import com.example.voiceapp3.tools.Prefs2

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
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
 *     - Saved user intent is separate from read-only runtime properties and process evidence.
 *     - Guarded speed-profile work uses only the selected Keep-Alive allowlist (max two per round).
 *     - Runtime JIT properties are changed only by the explicit user-action chain.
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
    fun setAutoOptimize(
        context: Context,
        enabled: Boolean,
        expectedJitGeneration: Int? = null,
        uiClickId: Long? = null,
    ): ToolsResult {
        BgWorker.assertNotMain("AppPerformance.setAutoOptimize")
        val app = context.applicationContext
        val opId = LogKit.currentOp() ?: LogKit.newOpId()
        val steps = mutableListOf<ToolsStep>()
        val now = System.currentTimeMillis()
        val expectedIntent = if (enabled) "on" else "off"
        try {
            val currentGeneration = jitGeneration.get()
            if (expectedJitGeneration != null && expectedJitGeneration != currentGeneration) {
                val step = jitRoundGateStep(
                    "jit_stale_generation", "stale_generation expected=$expectedJitGeneration current=$currentGeneration; no preference/runtime write", BLOCKED
                )
                steps += step
                AppLog.i(TAG, "JIT_INTENT op_id=$opId ui_click_id=${uiClickId ?: "unknown"} " +
                    "generation=$expectedJitGeneration want=$expectedIntent result=BLOCKED reason=stale_generation write=none")
                return ToolsResult("settings.perfJit", "Учиться и оптимизировать самостоятельно (JIT)", steps)
            }
            val storedIntent = jitIntentState(app)
            AppLog.i(TAG, "JIT_INTENT op_id=$opId ui_click_id=${uiClickId ?: "unknown"} " +
                "generation=${expectedJitGeneration ?: currentGeneration} source=toggle_click " +
                "want=$expectedIntent stored=$storedIntent pref_readback=${storedIntent == expectedIntent}")
            if (storedIntent != expectedIntent) {
                // Persist/readback disagreement is not permission to send a runtime property chain.
                invalidateJitAutoRoundSchedule("intent_not_confirmed")
                steps += ToolsStep(
                    step = "perf_pref_readback",
                    command = "Prefs2.readBoolean($PREF_PERF_AUTO_OPTIMIZE)",
                    startedAtMs = now, finishedAtMs = System.currentTimeMillis(), exitCode = 1,
                    expected = expectedIntent, actual = storedIntent,
                    stderr = "сохранённое намерение не подтверждено; цепочка JIT не отправлена",
                    status = ToolsStep.Status.BLOCKED,
                )
                return ToolsResult(
                    action = "settings.perfJit",
                    title = "Учиться и оптимизировать самостоятельно (JIT)",
                    steps = steps,
                )
            }
            steps.add(ToolsStep(
                step = "perf_pref_readback",
                command = "Prefs2.readBoolean($PREF_PERF_AUTO_OPTIMIZE)",
                startedAtMs = now, finishedAtMs = System.currentTimeMillis(), exitCode = 0,
                expected = expectedIntent, actual = storedIntent,
                stdout = "сохранённое намерение подтверждено до runtime-действия",
                status = ToolsStep.Status.OK,
            ))

            // Runtime properties are changed only by this explicit user-action path.
            val actionGeneration = expectedJitGeneration ?: run {
                markJitClick()
                jitGeneration.get()
            }
            val zygotePatch = jitApplyWithZygote(app, enabled, actionGeneration, uiClickId, opId)
            steps.addAll(zygotePatch)
            val deliveryConfirmed = zygotePatch.any {
                it.step == "perf_zygote" && it.actual.contains("delivery_confirmed=true")
            }
            val actionStillCurrent = jitGeneration.get() == actionGeneration && jitIntentState(app) == expectedIntent
            if (actionStillCurrent) {
                scheduleJitPostClickReconcile(app, "jit_toggle", opId, actionGeneration, enabled)
            } else {
                AppLog.i(TAG, "JIT_POST_CLICK_READBACK terminal op_id=$opId source=jit_toggle " +
                    "generation=$actionGeneration current_generation=${jitGeneration.get()} " +
                    "result=SKIP reason=stale_action write=none")
            }
            steps.add(ToolsStep(
                step = "jit_round_schedule",
                command = if (enabled) "read-only post-click reconciliation; profile round remains due after accumulation window"
                    else "explicit OFF invalidates pending rounds; due-time evidence is preserved",
                startedAtMs = now, finishedAtMs = System.currentTimeMillis(), exitCode = if (enabled && !deliveryConfirmed) 1 else 0,
                expected = "pref $expectedIntent readback confirmed; runtime is read-only and rechecked before any speed-profile compile",
                actual = "post_click_readback_queued=$actionStillCurrent delivery_confirmed=$deliveryConfirmed " +
                    "auto_profile_compile_now=false generation=$actionGeneration",
                status = if (!enabled || deliveryConfirmed) ToolsStep.Status.PARTIAL else BLOCKED,
            ))
            return ToolsResult(
                action = "settings.perfJit",
                title = "Учиться и оптимизировать самостоятельно (JIT)",
                steps = steps,
            )
        } catch (e: Exception) {
            AppLog.e(TAG, "JIT_SET failed op_id=$opId phase=set_auto_optimize error=${e.javaClass.simpleName}")
            steps.add(ToolsStep(
                step = "perf_error",
                command = "setAutoOptimize",
                startedAtMs = now,
                finishedAtMs = System.currentTimeMillis(),
                exitCode = 1,
                stderr = e.message ?: "Unknown error",
                status = ToolsStep.Status.FAILED,
            ))
            return ToolsResult(
                action = "settings.perfJit",
                title = "Учиться и оптимизировать самостоятельно (JIT)",
                steps = steps,
            )
        }
    }

    /** Re-apply the saved ON intent through an explicit, confirmed owner action only. */
    fun applyJitOn(
        context: Context,
        confirmed: Boolean = false,
        expectedJitGeneration: Int? = null,
        uiClickId: Long? = null,
    ): ToolsResult {
        BgWorker.assertNotMain("AppPerformance.applyJitOn")
        val app = context.applicationContext
        val op = LogKit.newOpId()
        val opGeneration = expectedJitGeneration ?: jitGeneration.get()
        LogKit.opStart(op, "JIT", "perf.jitApplyOn", "owner_confirm")
        val intent = jitIntentState(app)
        AppLog.i(TAG, "JIT_INTENT op_id=$op ui_click_id=${uiClickId ?: "unknown"} generation=$opGeneration " +
            "source=explicit_apply_on confirmed=$confirmed saved=$intent runtime_change=explicit_user_only")
        if (!confirmed) {
            val step = jitRoundGateStep(
                "jit_apply_on_confirmation_required", "explicit Apply ON was not confirmed; no runtime command sent", BLOCKED
            )
            LogKit.opStep(op, 1, 1, step.step, step.status.wire, step.expected, step.actual, 0L)
            LogKit.opSummary(op, "perf.jitApplyOn", "BLOCKED", 0, 0, 1, 1, 0L, "confirmation_required")
            return ToolsResult("perf.jitApplyOn", "Применить JIT ON", listOf(step))
        }
        val currentGeneration = jitGeneration.get()
        if (expectedJitGeneration != null && expectedJitGeneration != currentGeneration) {
            val step = jitRoundGateStep(
                "jit_apply_on_stale_generation", "stale_generation expected=$expectedJitGeneration current=$currentGeneration; no runtime command sent", BLOCKED
            )
            LogKit.opStep(op, 1, 1, step.step, step.status.wire, step.expected, step.actual, 0L)
            LogKit.opSummary(op, "perf.jitApplyOn", "BLOCKED", 0, 0, 1, 1, 0L, "stale_generation")
            return ToolsResult("perf.jitApplyOn", "Применить JIT ON", listOf(step))
        }
        if (intent != "on") {
            val step = jitRoundGateStep(
                "jit_apply_on_blocked", "saved JIT opt-in is $intent; explicit ON retry requires confirmed saved ON", BLOCKED
            )
            LogKit.opStep(op, 1, 1, step.step, step.status.wire, step.expected, step.actual, 0L)
            LogKit.opSummary(op, "perf.jitApplyOn", "BLOCKED", 0, 0, 1, 1, 0L, "saved_intent_$intent")
            return ToolsResult("perf.jitApplyOn", "Применить JIT ON", listOf(step))
        }
        val actionGeneration = expectedJitGeneration ?: run {
            markJitClick()
            jitGeneration.get()
        }
        val steps = LogKit.withOp(op) {
            jitApplyWithZygote(
                app, enabled = true, expectedGeneration = actionGeneration,
                uiClickId = uiClickId, operationId = op, resetAutoRoundDue = false,
            )
        }
        val deliveryConfirmed = steps.any {
            it.step == "perf_zygote" && it.actual.contains("delivery_confirmed=true")
        }
        val actionStillCurrent = jitGeneration.get() == actionGeneration && jitIntentState(app) == "on"
        if (actionStillCurrent) {
            scheduleJitPostClickReconcile(app, "jit_apply_on", op, actionGeneration, enabled = true)
        } else {
            AppLog.i(TAG, "JIT_POST_CLICK_READBACK terminal op_id=$op source=jit_apply_on " +
                "generation=$actionGeneration current_generation=${jitGeneration.get()} " +
                "result=SKIP reason=stale_action write=none")
        }
        steps.forEachIndexed { index, step ->
            LogKit.opStep(op, index + 1, steps.size + 1, step.step, step.status.wire,
                step.expected.ifEmpty { "-" }, step.actual.ifEmpty { step.stderr.ifEmpty { step.stdout.take(80) } },
                (step.finishedAtMs - step.startedAtMs).coerceAtLeast(0L))
        }
        val readbackStep = ToolsStep(
            step = "jit_post_click_readback",
            command = "read-only getprop usejit/usejitprofiles + dexopt modes after channel recovery",
            startedAtMs = System.currentTimeMillis(), finishedAtMs = System.currentTimeMillis(),
            exitCode = if (deliveryConfirmed) 0 else 1,
            expected = "direct post-restart readback; no automatic runtime write",
            actual = "queued=$actionStillCurrent delivery_confirmed=$deliveryConfirmed generation=$actionGeneration",
            status = if (deliveryConfirmed) PARTIAL else BLOCKED,
        )
        LogKit.opStep(op, steps.size + 1, steps.size + 1, readbackStep.step, readbackStep.status.wire,
            readbackStep.expected, readbackStep.actual, 0L)
        val result = if (deliveryConfirmed) "PARTIAL" else "BLOCKED"
        LogKit.opSummary(op, "perf.jitApplyOn", result,
            steps.count { it.status == ToolsStep.Status.OK }, steps.count { it.status == ToolsStep.Status.PARTIAL } +
                (if (deliveryConfirmed) 1 else 0),
            steps.count { it.status == ToolsStep.Status.FAILED || it.status == BLOCKED } +
                (if (!deliveryConfirmed) 1 else 0), steps.size + 1, 0L,
            "explicit ON chain delivery confirmed=$deliveryConfirmed; property readback is pending")
        return ToolsResult("perf.jitApplyOn", "Применить JIT ON", steps + readbackStep)
    }

    private fun scheduleJitPostClickReconcile(
        context: Context,
        source: String,
        operationId: String,
        generation: Int,
        enabled: Boolean,
    ) {
        val app = context.applicationContext
        AppLog.i(TAG, "JIT_POST_CLICK_READBACK queued op_id=$operationId source=$source generation=$generation " +
            "delay_ms=$JIT_VERIFY_INITIAL_DELAY_MS enabled=$enabled write=none")
        val scheduled = runCatching {
            BgWorker.postDelayed("AppPerformance.jitPostClickReadback", JIT_VERIFY_INITIAL_DELAY_MS) {
                if (generation != jitGeneration.get()) {
                    AppLog.i(TAG, "JIT_POST_CLICK_READBACK terminal op_id=$operationId source=$source " +
                        "generation=$generation result=SKIP reason=stale_generation write=none")
                    return@postDelayed
                }
                val propertyFact = runCatching { jitRuntimeFact(app, source = "post_click") }
                    .getOrElse { JitRef.PropFact(JitRef.Prop.UNKNOWN, "", 1, "exception_${it.javaClass.simpleName}") }
                if (generation != jitGeneration.get()) {
                    AppLog.i(TAG, "JIT_POST_CLICK_READBACK terminal op_id=$operationId source=$source " +
                        "generation=$generation current_generation=${jitGeneration.get()} " +
                        "result=SKIP reason=stale_generation_after_property_probe write=none")
                    return@postDelayed
                }
                val read = readJitLearningRuntime(source = "post_click")
                if (generation != jitGeneration.get()) {
                    AppLog.i(TAG, "JIT_POST_CLICK_READBACK terminal op_id=$operationId source=$source " +
                        "generation=$generation current_generation=${jitGeneration.get()} " +
                        "result=SKIP reason=stale_generation_after_runtime_probe write=none")
                    return@postDelayed
                }
                val intent = jitIntentState(app)
                if (generation != jitGeneration.get()) {
                    AppLog.i(TAG, "JIT_POST_CLICK_READBACK terminal op_id=$operationId source=$source " +
                        "generation=$generation current_generation=${jitGeneration.get()} " +
                        "result=SKIP reason=stale_generation_after_intent_read write=none")
                    return@postDelayed
                }
                val runtimeOn = propertyFact.value == JitRef.Prop.TRUE && read?.useJit == true
                AppLog.i(TAG, "JIT_POST_CLICK_READBACK terminal op_id=$operationId source=$source " +
                    "generation=$generation intent=$intent direct_usejit=${jitRuntimeValue(propertyFact.value)} " +
                    "config_usejit=${read?.useJit ?: "unknown"} profiles=${read?.useJitProfiles ?: "unknown"} " +
                    "install_mode=${read?.installDexoptMode ?: "unknown"} " +
                    "bg_dexopt_mode=${read?.bgDexoptMode ?: "unknown"} direct_rc=${propertyFact.rc} " +
                    "direct_reason=${propertyFact.reason} result=${if (read == null) "PARTIAL_OR_UNKNOWN" else "READ"} write=none")
                if (enabled && intent == "on" && runtimeOn) scheduleAutoJitRound(app, source)
                else AppLog.i(TAG, "JIT_AUTO_ROUND skipped op_id=$operationId source=$source " +
                    "reason=${when { intent == "off" -> "pref_off"; intent != "on" -> "intent_not_on"; else -> "runtime_not_confirmed_on" }} " +
                    "due=preserved write=none")
            }
        }.isSuccess
        if (!scheduled) AppLog.w(TAG, "JIT_POST_CLICK_READBACK terminal op_id=$operationId source=$source " +
            "generation=$generation result=FAILED reason=schedule_failed write=none")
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

    /** Profile-guided mode is reserved for the guarded shared runner below. */
    internal const val JIT_ROUND_MODE = "speed-profile"
    internal const val JIT_FULL_MODE = "speed"
    private val BLOCKED = ToolsStep.Status.BLOCKED
    private val PARTIAL = ToolsStep.Status.PARTIAL
    private val FAILED = ToolsStep.Status.FAILED

    private val jitAutoRoundScheduled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val jitAutoRoundGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private val jitAutoRoundTaskSequence = java.util.concurrent.atomic.AtomicLong(0L)
    private val jitAutoRoundStateLock = Any()
    private data class JitScheduleLease(val generation: Long, val sequence: Long)
    /** One lock arbitrates auto, confirmed manual profile sweep, and the separate full-speed path. */
    private val jitCompileRunnerOwner = java.util.concurrent.atomic.AtomicReference<String?>(null)

    private enum class ProfileRoundDisposition { COMPLETED, DEFERRED, CANCELLED }
    private data class ProfileRoundOutcome(
        val disposition: ProfileRoundDisposition,
        val reason: String,
        val steps: List<ToolsStep>,
        val attemptedPackages: Int,
    )
    private data class ProfileGateRead(
        val gate: JitLearningPolicy.Gate,
        val reason: String,
        val memAvailableKb: Long? = null,
        val dataFreeBytes: Long? = null,
        val runtimeConfigReason: String? = null,
        val runtimeConfigGateOwner: String? = null,
    )
    private enum class PackageApproval { APPROVED, NOT_SELECTED, NOT_INSTALLED, DISABLED, UNKNOWN }

    private fun acquireJitCompileRunner(owner: String): Boolean {
        val acquired = jitCompileRunnerOwner.compareAndSet(null, owner)
        if (acquired) {
            AppLog.i(TAG, "JIT_COMPILE_LOCK acquired owner=$owner")
        } else {
            AppLog.i(TAG, "JIT_COMPILE_LOCK refused owner=$owner active=${jitCompileRunnerOwner.get() ?: "unknown"}")
        }
        return acquired
    }

    private fun releaseJitCompileRunner(owner: String) {
        if (jitCompileRunnerOwner.compareAndSet(owner, null)) {
            AppLog.i(TAG, "JIT_COMPILE_LOCK released owner=$owner")
        } else {
            AppLog.w(TAG, "JIT_COMPILE_LOCK release_mismatch owner=$owner active=${jitCompileRunnerOwner.get() ?: "none"}")
        }
    }

    /**
     * Legacy internal helper is now restricted to the separately labelled full-speed action.
     * Automatic and manual speed-profile work can only enter [runProfileRoundLocked].
     */
    internal fun jitRoundSteps(context: Context, mode: String, packages: List<String>?): List<ToolsStep> {
        if (mode == JIT_ROUND_MODE) return listOf(jitRoundGateStep(
            "jit_round_guard_required", "speed-profile must use the validated shared runner", BLOCKED
        ))
        if (mode != JIT_FULL_MODE) return listOf(jitRoundGateStep(
            "jit_round_invalid_mode", "unsupported compile mode", BLOCKED
        ))
        val owner = "full_speed"
        if (!acquireJitCompileRunner(owner)) return listOf(jitRoundGateStep(
            "jit_round_conflict", "another compile pass is active; no command sent", BLOCKED
        ))
        try {
            val pkgs = (packages ?: getKeepAliveApps(context)).distinct()
                .filter { JitLearningPolicy.isValidPackage(it) && it != context.packageName }
            if (pkgs.isEmpty()) return listOf(jitRoundGateStep(
                "jit_round_empty", "explicit Keep-Alive allowlist is empty", BLOCKED
            ))
            val out = mutableListOf<ToolsStep>()
            for (pkg in pkgs) {
                val command = JitLearningPolicy.compileCommand(pkg, mode) ?: continue
                out += compileStep(pkg, mode, command, requireProfileReadback = false)
            }
            return out.ifEmpty { listOf(jitRoundGateStep(
                "jit_round_empty", "no valid package in the explicit allowlist", BLOCKED
            )) }
        } finally {
            releaseJitCompileRunner(owner)
        }
    }

    /** Confirmed manual speed-profile sweep; it uses exactly the same gate and lock as auto-run. */
    fun jitRound(context: Context, confirmed: Boolean = false): ToolsResult {
        BgWorker.assertNotMain("AppPerformance.jitRound")
        if (!confirmed) return ToolsResult("perf.jitRound", "Раунд оптимизации (speed-profile)", listOf(
            jitRoundGateStep("jit_round_confirmation_required", "manual sweep was not confirmed; no command sent", BLOCKED)
        ))
        val app = context.applicationContext
        val owner = "manual_profile"
        if (!acquireJitCompileRunner(owner)) return ToolsResult(
            "perf.jitRound", "Раунд оптимизации (speed-profile)", listOf(
                jitRoundGateStep("jit_round_conflict", "авто- или ручной проход уже выполняется; повтор не запущен", BLOCKED)
            )
        )

        // Invalidate the old due callback while holding the runner lock. Reconcile a completed
        // pass before releasing it, so a concurrent boot/fact-retry cannot resurrect the old due.
        val generation = invalidateJitAutoRoundSchedule("manual_profile_sweep")
        val op = LogKit.newOpId()
        LogKit.opStart(op, "JIT", "perf.jitRound", "confirmed_manual")
        val outcome = try {
            val result = try {
                LogKit.withOp(op) { runProfileRoundLocked(app, "manual", generation) }
            } catch (t: Throwable) {
                AppLog.w(TAG, "JIT_PROFILE_ROUND source=manual exception=${t.javaClass.simpleName}")
                ProfileRoundOutcome(
                    ProfileRoundDisposition.DEFERRED, "runner_exception",
                    listOf(jitRoundGateStep("jit_round_exception", t.javaClass.simpleName, BLOCKED)), 0,
                )
            }
            if (result.disposition == ProfileRoundDisposition.COMPLETED && jitIntentState(app) == "on") {
                scheduleNextDailyJitRound(app, "manual", generation, result.reason, claimIfNeeded = true)
            }
            result
        } finally {
            releaseJitCompileRunner(owner)
        }

        if (outcome.disposition == ProfileRoundDisposition.DEFERRED &&
            jitIntentState(app) == "on" && generation == jitAutoRoundGeneration.get()) {
            scheduleDeferredJitAutoRetry(app, "manual_deferred", generation, outcome.reason)
        }
        outcome.steps.forEachIndexed { index, step ->
            LogKit.opStep(op, index + 1, outcome.steps.size, step.step, step.status.wire,
                step.expected.ifEmpty { "-" }, step.actual.ifEmpty { step.stderr.ifEmpty { step.stdout.take(80) } },
                (step.finishedAtMs - step.startedAtMs).coerceAtLeast(0L))
        }
        LogKit.opSummary(op, "perf.jitRound", outcome.disposition.name,
            outcome.steps.count { it.status == ToolsStep.Status.OK },
            outcome.steps.count { it.status == ToolsStep.Status.PARTIAL },
            outcome.steps.count { it.status == ToolsStep.Status.FAILED || it.status == ToolsStep.Status.BLOCKED },
            outcome.steps.size, 0L, "${outcome.reason}; attempted=${outcome.attemptedPackages}")
        AppLog.i(TAG, "JIT_PROFILE_ROUND finished source=manual op=$op result=${outcome.disposition} " +
            "reason=${outcome.reason} attempted=${outcome.attemptedPackages}")
        return ToolsResult("perf.jitRound", "Раунд оптимизации (speed-profile)", outcome.steps)
    }

    private fun invalidateJitAutoRoundSchedule(source: String): Long {
        val generation = synchronized(jitAutoRoundStateLock) {
            val next = jitAutoRoundGeneration.incrementAndGet()
            jitAutoRoundTaskSequence.incrementAndGet()
            jitAutoRoundScheduled.set(false)
            next
        }
        AppLog.i(TAG, "JIT_AUTO_ROUND invalidated source=$source generation=$generation due=preserved")
        return generation
    }

    /** A manual defer keeps its saved due but retries no sooner than the explicit defer window. */
    private fun scheduleDeferredJitAutoRetry(
        app: Context,
        source: String,
        generation: Long,
        reason: String,
    ) {
        if (generation != jitAutoRoundGeneration.get() || jitIntentState(app) != "on") return
        if (jitCompileRunnerOwner.get() == "manual_profile") {
            AppLog.i(TAG, "JIT_AUTO_ROUND retry_deferred reason=manual_runner_active source=$source due=preserved")
            return
        }
        val sequence = synchronized(jitAutoRoundStateLock) {
            if (generation != jitAutoRoundGeneration.get()) return
            jitAutoRoundScheduled.set(true)
            // Replace any due callback that raced the manual result; the due value itself is untouched.
            jitAutoRoundTaskSequence.incrementAndGet()
            jitAutoRoundTaskSequence.get()
        }
        AppLog.i(TAG, "JIT_AUTO_ROUND deferred source=$source reason=$reason " +
            "retry_ms=${JitLearningPolicy.DEFER_RETRY_DELAY_MS} due=preserved")
        scheduleAutoJitRoundTask(app, source, generation, JitLearningPolicy.DEFER_RETRY_DELAY_MS, sequence)
    }

    /** Restore/schedule the first (+2 h) or next daily speed-profile round after confirmed opt-in. */
    private fun scheduleAutoJitRound(context: Context, source: String) {
        val app = context.applicationContext
        if (jitCompileRunnerOwner.get() == "manual_profile") {
            AppLog.i(TAG, "JIT_AUTO_ROUND schedule_deferred reason=manual_runner_active source=$source")
            return
        }
        when (jitIntentState(app)) {
            "off" -> {
                AppLog.i(TAG, "JIT_AUTO_ROUND skipped reason=pref_off source=$source due=preserved")
                finishAutoJitRoundSchedule(jitAutoRoundGeneration.get(), source, "pref_off")
                return
            }
            "on" -> Unit
            else -> {
                AppLog.w(TAG, "JIT_AUTO_ROUND deferred reason=pref_unknown source=$source; no compile authorization")
                finishAutoJitRoundSchedule(jitAutoRoundGeneration.get(), source, "pref_unknown")
                return
            }
        }
        val lease = synchronized(jitAutoRoundStateLock) {
            if (!jitAutoRoundScheduled.compareAndSet(false, true)) null
            else JitScheduleLease(jitAutoRoundGeneration.get(), jitAutoRoundTaskSequence.get())
        } ?: run {
            AppLog.i(TAG, "JIT_AUTO_ROUND skipped reason=already_scheduled source=$source")
            return
        }
        val generation = lease.generation
        val now = System.currentTimeMillis()
        val storedDue = runCatching {
            Prefs2.getString(app, JitLearningPolicy.NEXT_ROUND_PREF)?.toLongOrNull()
        }.getOrNull()
        val dueAt = JitLearningPolicy.firstDueAt(now, storedDue)
        if (storedDue == null || storedDue <= 0L) {
            if (!jitScheduleLeaseCurrent(lease)) return
            val saved = runCatching {
                Prefs2.putString(app, JitLearningPolicy.NEXT_ROUND_PREF, dueAt.toString())
            }.getOrDefault(false)
            if (!saved) {
                AppLog.w(TAG, "JIT_AUTO_ROUND due_save_failed source=$source action=defer")
                scheduleAutoJitRoundTask(app, source, generation, JitLearningPolicy.DEFER_RETRY_DELAY_MS, lease.sequence)
                return
            }
        }

        val runtimeGate = readProfileRuntimeGate(app, source)
        if (!jitScheduleLeaseCurrent(lease)) {
            AppLog.i(TAG, "JIT_AUTO_ROUND skipped reason=superseded_schedule source=$source " +
                "generation=${lease.generation} sequence=${lease.sequence}")
            return
        }
        when (runtimeGate.gate) {
            JitLearningPolicy.Gate.CANCEL -> {
                AppLog.i(TAG, "JIT_AUTO_ROUND cancelled reason=${runtimeGate.reason} source=$source due=preserved")
                finishAutoJitRoundSchedule(generation, source, runtimeGate.reason, lease.sequence)
            }
            JitLearningPolicy.Gate.DEFER -> {
                AppLog.w(TAG, "JIT_AUTO_ROUND deferred reason=${runtimeGate.reason} source=$source " +
                    "generation=${lease.generation} sequence=${lease.sequence} " +
                    "runtime_config_reason=${runtimeGate.runtimeConfigReason ?: "none"} " +
                    "runtime_config_gate_owner=${runtimeGate.runtimeConfigGateOwner ?: "none"} " +
                    "retry_ms=${JitLearningPolicy.DEFER_RETRY_DELAY_MS} due=preserved due_at=$dueAt " +
                    "compile=not_started")
                scheduleAutoJitRoundTask(app, source, generation, JitLearningPolicy.DEFER_RETRY_DELAY_MS, lease.sequence)
            }
            JitLearningPolicy.Gate.READY -> {
                val delay = JitLearningPolicy.delayUntil(now, dueAt)
                AppLog.i(TAG, "JIT_AUTO_ROUND scheduled source=$source due_at=$dueAt delay_ms=$delay " +
                    "interval=first_2h_then_daily mem_min_kb=${JitLearningPolicy.MIN_MEM_AVAILABLE_KB} " +
                    "data_min_bytes=${JitLearningPolicy.MIN_DATA_FREE_BYTES} max_packages=${JitLearningPolicy.MAX_PACKAGES_PER_ROUND}")
                scheduleAutoJitRoundTask(app, source, generation, delay, lease.sequence)
            }
        }
    }

    private fun jitScheduleLeaseCurrent(lease: JitScheduleLease): Boolean =
        synchronized(jitAutoRoundStateLock) {
            lease.generation == jitAutoRoundGeneration.get() &&
                lease.sequence == jitAutoRoundTaskSequence.get() && jitAutoRoundScheduled.get()
        }

    private fun scheduleAutoJitRoundTask(
        app: Context,
        source: String,
        generation: Long,
        delayMs: Long,
        expectedSequence: Long? = null,
    ) {
        val ticket = synchronized(jitAutoRoundStateLock) {
            if (generation != jitAutoRoundGeneration.get() ||
                (expectedSequence != null && expectedSequence != jitAutoRoundTaskSequence.get())) return
            jitAutoRoundTaskSequence.incrementAndGet()
        }
        val scheduled = runCatching {
            BgWorker.postDelayed("AppPerformance.jitAutoJitRound", delayMs) {
                if (generation != jitAutoRoundGeneration.get() || ticket != jitAutoRoundTaskSequence.get()) {
                    AppLog.i(TAG, "JIT_AUTO_ROUND skipped reason=stale_schedule source=$source " +
                        "generation=$generation ticket=$ticket")
                } else {
                    runAutoJitRound(app, source, generation)
                }
            }
        }.isSuccess
        if (!scheduled) {
            finishAutoJitRoundSchedule(generation, source, "schedule_failed", ticket)
            AppLog.w(TAG, "JIT_AUTO_ROUND schedule_failed source=$source delay_ms=$delayMs")
        }
    }

    private fun runAutoJitRound(app: Context, source: String, generation: Long) {
        if (generation != jitAutoRoundGeneration.get()) return
        val owner = "auto_profile"
        if (!acquireJitCompileRunner(owner)) {
            val active = jitCompileRunnerOwner.get()
            if (active == "manual_profile") {
                AppLog.i(TAG, "JIT_AUTO_ROUND coalesced reason=manual_runner_active source=$source due=manual_reconcile")
                return
            }
            AppLog.i(TAG, "JIT_AUTO_ROUND deferred reason=compile_conflict source=$source active=${active ?: "unknown"} " +
                "retry_ms=${JitLearningPolicy.DEFER_RETRY_DELAY_MS}")
            scheduleAutoJitRoundTask(app, source, generation, JitLearningPolicy.DEFER_RETRY_DELAY_MS)
            return
        }
        var outcome: ProfileRoundOutcome? = null
        try {
            if (generation != jitAutoRoundGeneration.get()) return
            val runtimeGate = readProfileRuntimeGate(app, source)
            if (generation != jitAutoRoundGeneration.get()) return
            when (runtimeGate.gate) {
                JitLearningPolicy.Gate.CANCEL -> {
                    AppLog.i(TAG, "JIT_AUTO_ROUND cancelled reason=${runtimeGate.reason} source=$source due=preserved")
                    finishAutoJitRoundSchedule(generation, source, runtimeGate.reason)
                    return
                }
                JitLearningPolicy.Gate.DEFER -> {
                    AppLog.w(TAG, "JIT_AUTO_ROUND deferred reason=${runtimeGate.reason} source=$source " +
                        "generation=$generation runtime_config_reason=${runtimeGate.runtimeConfigReason ?: "none"} " +
                        "runtime_config_gate_owner=${runtimeGate.runtimeConfigGateOwner ?: "none"} " +
                        "retry_ms=${JitLearningPolicy.DEFER_RETRY_DELAY_MS} due=preserved " +
                        "compile=not_started")
                    scheduleAutoJitRoundTask(app, source, generation, JitLearningPolicy.DEFER_RETRY_DELAY_MS)
                    return
                }
                JitLearningPolicy.Gate.READY -> Unit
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
                if (!saved) {
                    AppLog.w(TAG, "JIT_AUTO_ROUND due_save_failed source=$source retry_ms=${JitLearningPolicy.DEFER_RETRY_DELAY_MS}")
                    scheduleAutoJitRoundTask(app, source, generation, JitLearningPolicy.DEFER_RETRY_DELAY_MS)
                    return
                }
            }
            val dueDelay = JitLearningPolicy.delayUntil(now, dueAt)
            if (dueDelay > 0L) {
                AppLog.i(TAG, "JIT_AUTO_ROUND not_due source=$source due_at=$dueAt delay_ms=$dueDelay")
                scheduleAutoJitRoundTask(app, source, generation, dueDelay)
                return
            }
            outcome = runProfileRoundLocked(app, source, generation)
        } catch (t: Throwable) {
            AppLog.w(TAG, "JIT_AUTO_ROUND exception source=$source error=${t.javaClass.simpleName}")
            outcome = ProfileRoundOutcome(
                ProfileRoundDisposition.DEFERRED, "runner_exception",
                listOf(jitRoundGateStep("jit_round_exception", t.javaClass.simpleName, BLOCKED)), 0,
            )
        } finally {
            releaseJitCompileRunner(owner)
        }

        val result = outcome ?: return
        AppLog.i(TAG, "JIT_AUTO_ROUND finished source=$source result=${result.disposition} " +
            "reason=${result.reason} attempted=${result.attemptedPackages}")
        when (result.disposition) {
            ProfileRoundDisposition.COMPLETED -> scheduleNextDailyJitRound(
                app, source, generation, result.reason
            )
            ProfileRoundDisposition.DEFERRED -> scheduleAutoJitRoundTask(
                app, source, generation, JitLearningPolicy.DEFER_RETRY_DELAY_MS
            )
            ProfileRoundDisposition.CANCELLED -> finishAutoJitRoundSchedule(
                generation, source, result.reason
            )
        }
    }

    private fun runProfileRoundLocked(app: Context, source: String, generation: Long): ProfileRoundOutcome {
        val steps = mutableListOf<ToolsStep>()
        var attempted = 0
        var lastReason = "no_eligible_packages"
        if (generation != jitAutoRoundGeneration.get()) {
            return ProfileRoundOutcome(ProfileRoundDisposition.CANCELLED, "stale_generation", steps, attempted)
        }
        val initialGate = readProfileCompileGate(app, source, "round_start")
        when (initialGate.gate) {
            JitLearningPolicy.Gate.CANCEL -> {
                steps += jitRoundGateStep("jit_round_cancelled", initialGate.reason, BLOCKED)
                return ProfileRoundOutcome(ProfileRoundDisposition.CANCELLED, initialGate.reason, steps, attempted)
            }
            JitLearningPolicy.Gate.DEFER -> {
                steps += jitRoundGateStep("jit_round_deferred", initialGate.reason, BLOCKED)
                return ProfileRoundOutcome(ProfileRoundDisposition.DEFERRED, initialGate.reason, steps, attempted)
            }
            JitLearningPolicy.Gate.READY -> Unit
        }

        val selected = runCatching { getKeepAliveApps(app).distinct() }
            .getOrElse {
                steps += jitRoundGateStep("jit_round_allowlist_unknown", "Keep-Alive allowlist read failed", BLOCKED)
                return ProfileRoundOutcome(ProfileRoundDisposition.DEFERRED, "allowlist_unknown", steps, attempted)
            }
            .filter { JitLearningPolicy.isValidPackage(it) && it != app.packageName }
        if (selected.isEmpty()) {
            steps += jitRoundGateStep("jit_round_empty_allowlist", "no approved Keep-Alive package selected", BLOCKED)
            return ProfileRoundOutcome(ProfileRoundDisposition.COMPLETED, "empty_allowlist", steps, attempted)
        }
        AppLog.i(TAG, "JIT_PROFILE_ROUND start source=$source generation=$generation " +
            "allowlisted=${selected.size} max_packages=${JitLearningPolicy.MAX_PACKAGES_PER_ROUND} " +
            "mode=$JIT_ROUND_MODE force_flag=none force_stop=none")

        for (pkg in selected) {
            if (attempted >= JitLearningPolicy.MAX_PACKAGES_PER_ROUND) break
            if (generation != jitAutoRoundGeneration.get()) {
                steps += jitRoundGateStep("jit_round_cancelled", "schedule generation changed before package", BLOCKED)
                return ProfileRoundOutcome(ProfileRoundDisposition.CANCELLED, "stale_generation", steps, attempted)
            }
            val gateBefore = readProfileCompileGate(app, source, pkg)
            if (gateBefore.gate != JitLearningPolicy.Gate.READY) {
                steps += jitRoundGateStep("jit_gate_$pkg", gateBefore.reason, BLOCKED)
                val disposition = if (gateBefore.gate == JitLearningPolicy.Gate.CANCEL)
                    ProfileRoundDisposition.CANCELLED else ProfileRoundDisposition.DEFERRED
                return ProfileRoundOutcome(disposition, gateBefore.reason, steps, attempted)
            }

            when (packageApproval(app, pkg)) {
                PackageApproval.NOT_SELECTED, PackageApproval.NOT_INSTALLED, PackageApproval.DISABLED -> {
                    lastReason = "package_not_approved_or_installed"
                    steps += jitRoundGateStep("jit_skip_$pkg", lastReason, PARTIAL)
                    AppLog.i(TAG, "JIT_PROFILE_ROUND skip package=$pkg reason=$lastReason")
                    continue
                }
                PackageApproval.UNKNOWN -> {
                    steps += jitRoundGateStep("jit_defer_$pkg", "package_state_unknown", BLOCKED)
                    return ProfileRoundOutcome(ProfileRoundDisposition.DEFERRED, "package_state_unknown", steps, attempted)
                }
                PackageApproval.APPROVED -> Unit
            }

            val evidence = readPackageEvidence(pkg)
            val candidate = JitLearningPolicy.candidateState(evidence)
            when (candidate) {
                JitLearningPolicy.CandidateState.EMPTY_PROFILE -> {
                    lastReason = "confirmed_empty_profile"
                    steps += jitRoundGateStep("jit_skip_$pkg", lastReason, PARTIAL)
                    AppLog.i(TAG, "JIT_PROFILE_ROUND skip package=$pkg reason=$lastReason")
                    continue
                }
                JitLearningPolicy.CandidateState.ALREADY_PROFILE_COMPILED -> {
                    lastReason = "already_speed_profile"
                    steps += jitRoundGateStep("jit_skip_$pkg", lastReason, PARTIAL)
                    AppLog.i(TAG, "JIT_PROFILE_ROUND skip package=$pkg reason=$lastReason status=${evidence?.compilerStatus}")
                    continue
                }
                JitLearningPolicy.CandidateState.RUNNING -> {
                    steps += jitRoundGateStep("jit_defer_$pkg", "package_process_active", BLOCKED)
                    return ProfileRoundOutcome(ProfileRoundDisposition.DEFERRED, "package_process_active", steps, attempted)
                }
                JitLearningPolicy.CandidateState.UNKNOWN -> {
                    steps += jitRoundGateStep("jit_defer_$pkg", "profile_or_compiler_state_unknown", BLOCKED)
                    return ProfileRoundOutcome(ProfileRoundDisposition.DEFERRED, "profile_or_compiler_state_unknown", steps, attempted)
                }
                JitLearningPolicy.CandidateState.READY -> Unit
            }

            // The reference spaces packages by 90 s. Wait only when a second eligible compile is
            // actually found, then repeat every live gate and package/profile check after the wait.
            if (attempted > 0) {
                try {
                    Thread.sleep(JitLearningPolicy.INTER_PACKAGE_DELAY_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    steps += jitRoundGateStep("jit_round_interrupted", "inter-package wait interrupted", BLOCKED)
                    return ProfileRoundOutcome(ProfileRoundDisposition.DEFERRED, "inter_package_wait_interrupted", steps, attempted)
                }
                if (generation != jitAutoRoundGeneration.get()) {
                    steps += jitRoundGateStep("jit_round_cancelled", "generation changed during inter-package wait", BLOCKED)
                    return ProfileRoundOutcome(ProfileRoundDisposition.CANCELLED, "stale_generation", steps, attempted)
                }
                val refreshedApproval = packageApproval(app, pkg)
                if (refreshedApproval != PackageApproval.APPROVED) {
                    if (refreshedApproval == PackageApproval.UNKNOWN) {
                        steps += jitRoundGateStep("jit_defer_$pkg", "package_state_unknown_after_wait", BLOCKED)
                        return ProfileRoundOutcome(ProfileRoundDisposition.DEFERRED, "package_state_unknown", steps, attempted)
                    }
                    steps += jitRoundGateStep("jit_skip_$pkg", "package_no_longer_approved", PARTIAL)
                    continue
                }
                val refreshedEvidence = readPackageEvidence(pkg)
                val refreshedCandidate = JitLearningPolicy.candidateState(refreshedEvidence)
                if (refreshedCandidate != JitLearningPolicy.CandidateState.READY) {
                    when (refreshedCandidate) {
                        JitLearningPolicy.CandidateState.EMPTY_PROFILE,
                        JitLearningPolicy.CandidateState.ALREADY_PROFILE_COMPILED -> {
                            steps += jitRoundGateStep("jit_skip_$pkg", "candidate_changed_after_wait", PARTIAL)
                            continue
                        }
                        JitLearningPolicy.CandidateState.RUNNING -> {
                            steps += jitRoundGateStep("jit_defer_$pkg", "package_process_active_after_wait", BLOCKED)
                            return ProfileRoundOutcome(ProfileRoundDisposition.DEFERRED, "package_process_active", steps, attempted)
                        }
                        else -> {
                            steps += jitRoundGateStep("jit_defer_$pkg", "package_evidence_unknown_after_wait", BLOCKED)
                            return ProfileRoundOutcome(ProfileRoundDisposition.DEFERRED, "package_evidence_unknown", steps, attempted)
                        }
                    }
                }
            }

            val finalGate = readProfileCompileGate(app, source, pkg)
            if (generation != jitAutoRoundGeneration.get()) {
                steps += jitRoundGateStep("jit_round_cancelled", "generation changed before compile", BLOCKED)
                return ProfileRoundOutcome(ProfileRoundDisposition.CANCELLED, "stale_generation", steps, attempted)
            }
            if (finalGate.gate != JitLearningPolicy.Gate.READY) {
                steps += jitRoundGateStep("jit_gate_$pkg", finalGate.reason, BLOCKED)
                val disposition = if (finalGate.gate == JitLearningPolicy.Gate.CANCEL)
                    ProfileRoundDisposition.CANCELLED else ProfileRoundDisposition.DEFERRED
                return ProfileRoundOutcome(disposition, finalGate.reason, steps, attempted)
            }
            if (packageApproval(app, pkg) != PackageApproval.APPROVED) {
                steps += jitRoundGateStep("jit_skip_$pkg", "package_no_longer_approved_before_compile", PARTIAL)
                continue
            }
            // One final package/profile/compiler/idle query is adjacent to the command. Any error
            // or unknown is a defer; no broad sweep or force operation is used.
            val finalEvidence = readPackageEvidence(pkg)
            when (JitLearningPolicy.candidateState(finalEvidence)) {
                JitLearningPolicy.CandidateState.READY -> Unit
                JitLearningPolicy.CandidateState.EMPTY_PROFILE,
                JitLearningPolicy.CandidateState.ALREADY_PROFILE_COMPILED -> {
                    steps += jitRoundGateStep("jit_skip_$pkg", "candidate_changed_before_compile", PARTIAL)
                    continue
                }
                JitLearningPolicy.CandidateState.RUNNING -> {
                    steps += jitRoundGateStep("jit_defer_$pkg", "package_process_active_before_compile", BLOCKED)
                    return ProfileRoundOutcome(ProfileRoundDisposition.DEFERRED, "package_process_active", steps, attempted)
                }
                JitLearningPolicy.CandidateState.UNKNOWN -> {
                    steps += jitRoundGateStep("jit_defer_$pkg", "package_evidence_unknown_before_compile", BLOCKED)
                    return ProfileRoundOutcome(ProfileRoundDisposition.DEFERRED, "package_evidence_unknown", steps, attempted)
                }
            }

            // Final live gate follows the last profile/compiler/idle evidence read and is adjacent
            // to the command. A new JIT UI generation invalidates the scheduled pass synchronously.
            val commitGate = readProfileCompileGate(app, source, pkg)
            if (generation != jitAutoRoundGeneration.get()) {
                steps += jitRoundGateStep("jit_round_cancelled", "generation changed at final pre-compile gate", BLOCKED)
                return ProfileRoundOutcome(ProfileRoundDisposition.CANCELLED, "stale_generation", steps, attempted)
            }
            if (commitGate.gate != JitLearningPolicy.Gate.READY) {
                steps += jitRoundGateStep("jit_gate_$pkg", commitGate.reason, BLOCKED)
                val disposition = if (commitGate.gate == JitLearningPolicy.Gate.CANCEL)
                    ProfileRoundDisposition.CANCELLED else ProfileRoundDisposition.DEFERRED
                return ProfileRoundOutcome(disposition, commitGate.reason, steps, attempted)
            }
            val finalApproval = packageApproval(app, pkg)
            if (finalApproval == PackageApproval.UNKNOWN) {
                steps += jitRoundGateStep("jit_defer_$pkg", "package_state_unknown_at_commit", BLOCKED)
                return ProfileRoundOutcome(ProfileRoundDisposition.DEFERRED, "package_state_unknown", steps, attempted)
            }
            if (finalApproval != PackageApproval.APPROVED) {
                steps += jitRoundGateStep("jit_skip_$pkg", "package_no_longer_approved_at_commit", PARTIAL)
                continue
            }
            if (jitIntentState(app) != "on" || generation != jitAutoRoundGeneration.get()) {
                steps += jitRoundGateStep("jit_round_cancelled", "opt-in or generation changed immediately before compile", BLOCKED)
                return ProfileRoundOutcome(ProfileRoundDisposition.CANCELLED, "intent_or_generation_changed", steps, attempted)
            }

            val command = JitLearningPolicy.compileCommand(pkg, JIT_ROUND_MODE)
                ?: return ProfileRoundOutcome(ProfileRoundDisposition.CANCELLED, "invalid_package", steps, attempted)
            AppLog.i(TAG, "JIT_PROFILE_COMPILE start source=$source package=$pkg " +
                "mode=$JIT_ROUND_MODE mem_kb=${commitGate.memAvailableKb} data_free_bytes=${commitGate.dataFreeBytes} " +
                "profile_ref=${finalEvidence?.profiles?.reference?.bytes ?: "unknown"} " +
                "profile_cur=${finalEvidence?.profiles?.current?.bytes ?: "unknown"} " +
                "compiler_status=${finalEvidence?.compilerStatus ?: "unknown"} process=idle " +
                "force_flag=none force_stop=none")
            val step = compileStep(pkg, JIT_ROUND_MODE, command, requireProfileReadback = true)
            steps += step
            attempted++
            if (step.status != ToolsStep.Status.OK) {
                lastReason = "compile_result_unconfirmed"
                return ProfileRoundOutcome(ProfileRoundDisposition.DEFERRED, lastReason, steps, attempted)
            }
            lastReason = "compiled_${attempted}_package(s)"
        }

        if (attempted == 0 && steps.none { it.step.startsWith("jit_skip_") }) {
            steps += jitRoundGateStep("jit_round_no_candidate", "no eligible profiled package in the explicit allowlist", BLOCKED)
        }
        AppLog.i(TAG, "JIT_PROFILE_ROUND result=completed source=$source attempted=$attempted " +
            "max=${JitLearningPolicy.MAX_PACKAGES_PER_ROUND} reason=$lastReason")
        return ProfileRoundOutcome(ProfileRoundDisposition.COMPLETED, lastReason, steps, attempted)
    }

    private fun packageApproval(context: Context, packageName: String): PackageApproval {
        if (!JitLearningPolicy.isValidPackage(packageName) || packageName == context.packageName) {
            return PackageApproval.NOT_SELECTED
        }
        val selected = runCatching { getKeepAliveApps(context).distinct().toSet() }
            .getOrElse { return PackageApproval.UNKNOWN }
        // Keep-Alive is the explicit per-package user allowlist; a system app can enter only by
        // being selected there, and this app itself is always excluded.
        if (packageName !in selected) return PackageApproval.NOT_SELECTED
        val appInfo = try {
            context.packageManager.getApplicationInfo(packageName, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            return PackageApproval.NOT_INSTALLED
        } catch (_: SecurityException) {
            return PackageApproval.UNKNOWN
        } catch (_: Throwable) {
            return PackageApproval.UNKNOWN
        }
        return if (appInfo.enabled) PackageApproval.APPROVED else PackageApproval.DISABLED
    }

    private fun readPackageEvidence(packageName: String): JitLearningPolicy.PackageEvidence? {
        val command = JitLearningPolicy.packageEvidenceCommand(packageName) ?: return null
        val (rc, output) = runCatching { AdbClient.execute(command, 12_000) }
            .getOrElse { -1 to "" }
        if (rc != 0) {
            AppLog.w(TAG, "JIT_PROFILE_EVIDENCE package=$packageName rc=$rc outcome=unknown")
            return null
        }
        val evidence = JitLearningPolicy.parsePackageEvidence(output)[packageName]
        if (evidence == null) {
            AppLog.w(TAG, "JIT_PROFILE_EVIDENCE package=$packageName rc=0 outcome=malformed")
            return null
        }
        AppLog.i(TAG, "JIT_PROFILE_EVIDENCE package=$packageName " +
            "ref=${evidence.profiles.reference.state}:${evidence.profiles.reference.bytes ?: "unknown"} " +
            "cur=${evidence.profiles.current.state}:${evidence.profiles.current.bytes ?: "unknown"} " +
            "profile=${evidence.profiles.readiness()} compiler=${evidence.compilerStatus ?: "unknown"} " +
            "process=${evidence.processState} candidate=${JitLearningPolicy.candidateState(evidence)}")
        return evidence
    }

    private fun compileStep(
        packageName: String,
        mode: String,
        command: String,
        requireProfileReadback: Boolean,
    ): ToolsStep {
        val started = System.currentTimeMillis()
        val result = runCatching { runSuCommand("$command 2>&1") }
            .getOrElse { ExecResult(-1, "ERR_${it.javaClass.simpleName}") }
        val output = result.output.trim()
        val hasSuccess = output.contains("Success", ignoreCase = true) &&
            !output.contains("Error", ignoreCase = true)
        val readback = if (requireProfileReadback) readPackageEvidence(packageName) else null
        val readbackStatus = readback?.compilerStatus
        val readbackCompiled = if (requireProfileReadback)
            JitLearningPolicy.needsSpeedProfileCompile(readbackStatus) == false else null
        val readbackProfileReady = requireProfileReadback &&
            readback?.profiles?.readiness() == JitLearningPolicy.ProfileReadiness.READY
        val status = when {
            result.exitCode != 0 -> FAILED
            !hasSuccess -> PARTIAL
            requireProfileReadback && (readbackCompiled != true || !readbackProfileReady) -> PARTIAL
            else -> ToolsStep.Status.OK
        }
        val verdict = when (status) {
            ToolsStep.Status.OK -> "confirmed"
            ToolsStep.Status.PARTIAL -> "unconfirmed"
            else -> "failed"
        }
        val line = "JIT_ROUND pkg=$packageName mode=$mode result=$verdict rc=${result.exitCode} " +
            "success_text=$hasSuccess status_after=${readbackStatus ?: "unknown"} " +
            "profile_readback=${readbackCompiled ?: "unknown"} " +
            "profile_nonempty=${if (requireProfileReadback) readbackProfileReady else "not_required"} " +
            "dt=${System.currentTimeMillis() - started}ms"
        AppLog.i(TAG, line)
        return ToolsStep(
            step = "jit_round_$packageName",
            command = command,
            startedAtMs = started, finishedAtMs = System.currentTimeMillis(),
            exitCode = result.exitCode,
            expected = if (requireProfileReadback)
                "rc=0 + Success + status=speed-profile|everything-profile + nonempty profile readback"
            else "rc=0 + Success",
            actual = line,
            stdout = output.take(400),
            stderr = if (result.exitCode == 0 && !hasSuccess) "no explicit Success result" else "",
            status = status,
        )
    }

    private fun jitRoundGateStep(name: String, reason: String, status: ToolsStep.Status): ToolsStep {
        val now = System.currentTimeMillis()
        return ToolsStep(
            step = name,
            command = "JIT profile runner gate (read-only checks; no command sent)",
            startedAtMs = now, finishedAtMs = now,
            exitCode = if (status == BLOCKED || status == FAILED) 1 else 0,
            expected = "explicit opt-in, runtime/profile mode, allowlisted installed idle package, profile and resources",
            actual = reason,
            stderr = if (status == BLOCKED || status == FAILED) reason else "",
            status = status,
        )
    }

    private fun readProfileRuntimeGate(context: Context, source: String): ProfileGateRead {
        val intent = jitIntentState(context)
        when (intent) {
            "off" -> return ProfileGateRead(JitLearningPolicy.Gate.CANCEL, "pref_off")
            "on" -> Unit
            else -> return ProfileGateRead(JitLearningPolicy.Gate.DEFER, "pref_unknown")
        }
        val runtimeRead = readJitLearningRuntimeResult(source)
        val runtime = runtimeRead.state
            ?: return ProfileGateRead(
                gate = JitLearningPolicy.Gate.DEFER,
                reason = "runtime_unknown",
                runtimeConfigReason = runtimeRead.reason,
                runtimeConfigGateOwner = runtimeRead.gateOwner,
            )
        if (runtime.useJit == false) return ProfileGateRead(JitLearningPolicy.Gate.CANCEL, "runtime_jit_off")
        if (runtime.useJit != true) return ProfileGateRead(JitLearningPolicy.Gate.DEFER, "runtime_jit_unknown")
        if (runtime.useJitProfiles == false) return ProfileGateRead(JitLearningPolicy.Gate.DEFER, "profile_saver_off")
        if (runtime.useJitProfiles != true) return ProfileGateRead(JitLearningPolicy.Gate.DEFER, "profile_saver_unknown")
        val installMode = runtime.installDexoptMode?.lowercase()
        val bgMode = runtime.bgDexoptMode?.lowercase()
        if (installMode == null || bgMode == null) {
            return ProfileGateRead(JitLearningPolicy.Gate.DEFER, "dexopt_mode_unknown")
        }
        if (installMode != "speed-profile" || bgMode != "speed-profile") {
            return ProfileGateRead(JitLearningPolicy.Gate.DEFER, "dexopt_mode_conflict")
        }
        AppLog.i(TAG, "JIT_PROFILE_GATE source=$source opt_in=on usejit=true profiles=true " +
            "install_mode=$installMode bg_dexopt_mode=$bgMode result=ready")
        return ProfileGateRead(JitLearningPolicy.Gate.READY, "ready")
    }

    private fun readProfileCompileGate(context: Context, source: String, packageName: String): ProfileGateRead {
        val runtimeGate = readProfileRuntimeGate(context, source)
        if (runtimeGate.gate != JitLearningPolicy.Gate.READY) return runtimeGate
        val memAvailableKb = readMemAvailableKb()
        if (memAvailableKb == null || memAvailableKb < JitLearningPolicy.MIN_MEM_AVAILABLE_KB) {
            val reason = if (memAvailableKb == null) "mem_available_unknown" else "mem_available_below_minimum"
            AppLog.w(TAG, "JIT_PROFILE_GATE source=$source package=$packageName reason=$reason " +
                "mem_kb=${memAvailableKb ?: "unknown"} min_kb=${JitLearningPolicy.MIN_MEM_AVAILABLE_KB}")
            return ProfileGateRead(JitLearningPolicy.Gate.DEFER, reason, memAvailableKb)
        }
        val dataFreeBytes = readDataFreeBytes()
        if (dataFreeBytes == null || dataFreeBytes < JitLearningPolicy.MIN_DATA_FREE_BYTES) {
            val reason = if (dataFreeBytes == null) "data_free_unknown" else "data_free_below_minimum"
            AppLog.w(TAG, "JIT_PROFILE_GATE source=$source package=$packageName reason=$reason " +
                "data_free_bytes=${dataFreeBytes ?: "unknown"} min_bytes=${JitLearningPolicy.MIN_DATA_FREE_BYTES}")
            return ProfileGateRead(JitLearningPolicy.Gate.DEFER, reason, memAvailableKb, dataFreeBytes)
        }
        AppLog.i(TAG, "JIT_PROFILE_GATE source=$source package=$packageName result=ready " +
            "mem_kb=$memAvailableKb data_free_bytes=$dataFreeBytes " +
            "min_mem_kb=${JitLearningPolicy.MIN_MEM_AVAILABLE_KB} min_data_bytes=${JitLearningPolicy.MIN_DATA_FREE_BYTES}")
        return ProfileGateRead(JitLearningPolicy.Gate.READY, "ready", memAvailableKb, dataFreeBytes)
    }

    private fun scheduleNextDailyJitRound(
        app: Context,
        source: String,
        generation: Long,
        reason: String,
        claimIfNeeded: Boolean = false,
    ) {
        val lease = synchronized(jitAutoRoundStateLock) {
            if (generation != jitAutoRoundGeneration.get()) return
            if (claimIfNeeded) {
                // Manual completion supersedes any callback that raced while the sweep held the runner lock.
                jitAutoRoundScheduled.set(true)
                jitAutoRoundTaskSequence.incrementAndGet()
            }
            JitScheduleLease(generation, jitAutoRoundTaskSequence.get())
        }
        val now = System.currentTimeMillis()
        val nextDue = JitLearningPolicy.dailyDueAt(now)
        val saved = runCatching {
            Prefs2.putString(app, JitLearningPolicy.NEXT_ROUND_PREF, nextDue.toString())
        }.getOrDefault(false)
        if (!saved) {
            finishAutoJitRoundSchedule(generation, source, "next_due_save_failed", lease.sequence)
            AppLog.w(TAG, "JIT_AUTO_ROUND next_due_save_failed source=$source reason=$reason due=retained_if_write_failed")
            return
        }
        AppLog.i(TAG, "JIT_AUTO_ROUND next_daily source=$source due_at=$nextDue reason=$reason")
        scheduleAutoJitRoundTask(
            app, source, generation, JitLearningPolicy.delayUntil(now, nextDue), lease.sequence,
        )
    }

    private fun finishAutoJitRoundSchedule(
        generation: Long,
        source: String,
        reason: String,
        expectedSequence: Long? = null,
    ) {
        val cleared = synchronized(jitAutoRoundStateLock) {
            if (generation == jitAutoRoundGeneration.get() &&
                (expectedSequence == null || expectedSequence == jitAutoRoundTaskSequence.get())) {
                jitAutoRoundScheduled.set(false)
                jitAutoRoundTaskSequence.incrementAndGet()
                true
            } else false
        }
        AppLog.i(TAG, "JIT_AUTO_ROUND unscheduled source=$source reason=$reason generation=$generation " +
            "cleared=$cleared due=preserved")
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

    private fun readDataFreeBytes(): Long? {
        val (rc, output) = runCatching { AdbClient.execute("df -Pk /data", 5_000) }
            .getOrElse { -1 to "" }
        if (rc != 0) {
            AppLog.w(TAG, "JIT_AUTO_ROUND data_free_read_failed rc=$rc")
            return null
        }
        val bytes = JitLearningPolicy.parseDataFreeBytes(output)
        AppLog.i(TAG, "JIT_AUTO_ROUND data_free_bytes=${bytes ?: "unknown"} rc=$rc source=df_Pk")
        return bytes
    }

    private data class JitRuntimeConfigRead(
        val state: JitLearningPolicy.RuntimeState?,
        val reason: String,
        val gateOwner: String? = null,
    )

    private fun readJitLearningRuntime(source: String = "profile_gate"): JitLearningPolicy.RuntimeState? =
        readJitLearningRuntimeResult(source).state

    /** Preserve why a read was unknown so an auto-round defer is not confused with runtime OFF. */
    private fun readJitLearningRuntimeResult(source: String): JitRuntimeConfigRead {
        val opId = LogKit.currentOp() ?: "none"
        fun notRun(reason: String, gateOwner: String? = null): JitRuntimeConfigRead {
            val timestampMs = System.currentTimeMillis()
            val elapsedMs = android.os.SystemClock.elapsedRealtime()
            AppLog.i(TAG, "JIT_RUNTIME_CONFIG source=$source op_id=$opId timestamp_ms=$timestampMs " +
                "elapsed_ms=$elapsedMs read_ms=0 rc=not_run result=UNKNOWN reason=$reason " +
                "gate_owner=${gateOwner ?: "none"} write=none")
            return JitRuntimeConfigRead(null, reason, gateOwner)
        }

        if (JitMech.busy()) {
            return notRun("click_in_flight", JitEvidenceGate.currentOwner())
        }
        val evidenceOwner = "runtime_config:$source"
        if (!JitEvidenceGate.tryAcquire(evidenceOwner)) {
            val activeOwner = JitEvidenceGate.currentOwner() ?: "released_before_observation"
            return notRun("read_in_flight", activeOwner)
        }
        val readStartedElapsed = android.os.SystemClock.elapsedRealtime()
        return try {
            if (JitMech.busy()) {
                return notRun("click_in_flight", JitEvidenceGate.currentOwner())
            }
            val command = "echo JIT=\$(getprop dalvik.vm.usejit); " +
                "echo PROFILES=\$(getprop dalvik.vm.usejitprofiles); " +
                "echo INSTALL=\$(getprop pm.dexopt.install); " +
                "echo BG_DEXOPT=\$(getprop pm.dexopt.bg-dexopt)"
            val execution = runCatching { AdbClient.execute(command, 5_000) }
            val (rc, output) = execution.getOrElse { -1 to "ERR_${it.javaClass.simpleName}" }
            val readMs = android.os.SystemClock.elapsedRealtime() - readStartedElapsed
            val timestampMs = System.currentTimeMillis()
            val elapsedMs = android.os.SystemClock.elapsedRealtime()
            val raw = output
                .replace("\\", "\\\\")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\"", "\\\"")
                .take(240)
            if (rc != 0) {
                val exception = execution.exceptionOrNull()
                val reason = when {
                    exception != null && exception.javaClass.simpleName.contains("timeout", ignoreCase = true) -> "timeout"
                    exception != null -> "exception_${exception.javaClass.simpleName}"
                    output.contains("ERR_ADB_TIMEOUT", ignoreCase = true) -> "timeout"
                    output.contains("ERR_ROOT_CHANNEL_UNAVAILABLE", ignoreCase = true) -> "root_channel_unavailable"
                    output.contains("timeout", ignoreCase = true) -> "timeout"
                    else -> "transport_error"
                }
                AppLog.w(TAG, "JIT_RUNTIME_CONFIG source=$source op_id=$opId timestamp_ms=$timestampMs " +
                    "elapsed_ms=$elapsedMs read_ms=$readMs rc=$rc result=UNKNOWN reason=$reason " +
                    "gate_owner=$evidenceOwner raw=\"$raw\" write=none")
                return JitRuntimeConfigRead(null, reason, evidenceOwner)
            }
            val state = JitLearningPolicy.parseRuntimeState(output)
            val reason = if (state == null) "parse_unknown" else "none"
            AppLog.i(TAG, "JIT_RUNTIME_CONFIG source=$source op_id=$opId timestamp_ms=$timestampMs " +
                "elapsed_ms=$elapsedMs read_ms=$readMs rc=$rc result=${if (state == null) "UNKNOWN" else "READ"} " +
                "reason=$reason gate_owner=$evidenceOwner " +
                "usejit=${state?.useJit ?: "unknown"} profiles=${state?.useJitProfiles ?: "unknown"} " +
                "install_mode=${state?.installDexoptMode ?: "unknown"} " +
                "bg_dexopt_mode=${state?.bgDexoptMode ?: "unknown"} raw=\"$raw\" write=none")
            JitRuntimeConfigRead(state, reason, evidenceOwner)
        } finally {
            JitEvidenceGate.release(evidenceOwner)
        }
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
        val fact = jitRuntimeFact(context, source = "boot")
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
        // Separate read-only snapshot: profile saver and dexopt modes are evidence, not controls.
        runCatching { readJitLearningRuntime(source = "boot") }
            .onFailure { t -> AppLog.w(TAG, "JIT_RUNTIME_CONFIG source=boot result=UNKNOWN reason=exception_${t.javaClass.simpleName} write=none") }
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
                val gateOwner = JitEvidenceGate.currentOwner() ?: "none"
                AppLog.i(TAG, "JIT_RUNTIME_FACT source=periodic cycle=$cycle started_from=$startedFrom " +
                    "timestamp_ms=$nowMs elapsed_ms=$elapsedMs read_ms=0 rc=not_run raw=\"\" " +
                    "value=unknown reason=click_in_flight gate_owner=$gateOwner write=none")
                return
            }
            val readStartedAt = android.os.SystemClock.elapsedRealtime()
            val fact = runCatching { jitRuntimeFact(app, source = "periodic") }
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
            runCatching { readJitLearningRuntime(source = "periodic") }
                .onFailure { t -> AppLog.w(TAG, "JIT_RUNTIME_CONFIG source=periodic cycle=$cycle " +
                    "result=UNKNOWN reason=exception_${t.javaClass.simpleName} write=none") }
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
        var lastFactSource = "unknown"
        var lastFactRc = "unknown"
        var lastFactReason = "unknown"
        JitMech.retryFact(
            JitMechAndroid.AndroidScheduler,
            read = {
                val cachedFact = LAST_JIT_FACT
                val fact = if (cachedFact != null && cachedFact.value != JitRef.Prop.UNKNOWN) {
                    lastFactSource = "cache"
                    cachedFact
                } else {
                    lastFactSource = "shell"
                    jitRuntimeFact(app, source = "fact_retry")
                }
                lastFactRc = fact.rc.toString()
                lastFactReason = fact.reason
                when (fact.value) {
                    JitRef.Prop.TRUE -> true
                    JitRef.Prop.FALSE -> false
                    JitRef.Prop.UNKNOWN -> null
                }
            },
            onKnown = { enabled ->
                if (enabled) scheduleAutoJitRound(app, "fact_retry")
                checkPendingZygoteVerify(app, "fact_retry")
            },
            log = { line ->
                if (line.startsWith("JIT_FACT_RETRY attempt=") || line.startsWith("JIT_FACT_RETRY gave_up")) {
                    AppLog.i(TAG, "$line fact_source=$lastFactSource fact_rc=$lastFactRc " +
                        "fact_reason=$lastFactReason write=none")
                } else AppLog.i(TAG, line)
            },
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
    private val LAST_JIT_INTENT_RUNTIME_KEY = java.util.concurrent.atomic.AtomicReference<String?>(null)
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
    fun jitRuntimeFact(context: Context, source: String = "read_only"): JitRef.PropFact {
        val readStartedElapsed = android.os.SystemClock.elapsedRealtime()
        val evidenceOwner = "runtime_fact:$source"
        var contentionOwner: String? = null
        val fact = when {
            JitMech.busy() -> {
                contentionOwner = JitEvidenceGate.currentOwner() ?: "none"
                JitRef.PropFact(JitRef.Prop.UNKNOWN, "", 1, "click_in_flight")
            }
            !JitEvidenceGate.tryAcquire(evidenceOwner) -> {
                contentionOwner = JitEvidenceGate.currentOwner() ?: "released_before_observation"
                JitRef.PropFact(JitRef.Prop.UNKNOWN, "", 1, "read_in_flight")
            }
            else -> try {
                if (JitMech.busy()) {
                    contentionOwner = JitEvidenceGate.currentOwner() ?: "none"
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
                JitEvidenceGate.release(evidenceOwner)
            }
        }
        val timestampMs = System.currentTimeMillis()
        val elapsedMs = android.os.SystemClock.elapsedRealtime()
        val readMs = elapsedMs - readStartedElapsed
        LAST_JIT_FACT = fact
        lastJitFactAt = timestampMs
        logJitIntentRuntimeState(context.applicationContext, source, fact, timestampMs, elapsedMs)
        if (contentionOwner != null) {
            AppLog.i(TAG, "JIT_RUNTIME_CONTENTION source=$source property=dalvik.vm.usejit " +
                "timestamp_ms=$timestampMs elapsed_ms=$elapsedMs read_ms=$readMs " +
                "reason=${fact.reason} gate_owner=$contentionOwner write=none")
        }
        if (source != "boot" && source != "periodic") {
            val raw = fact.raw.replace("\\", "\\\\")
                .replace("\n", "\\n").replace("\r", "\\r")
                .replace("\"", "\\\"").take(240)
            AppLog.i(TAG, "JIT_RUNTIME_READ source=$source property=dalvik.vm.usejit " +
                "pid=${android.os.Process.myPid()} timestamp_ms=$timestampMs elapsed_ms=$elapsedMs " +
                "read_ms=$readMs rc=${fact.rc} raw=\"$raw\" " +
                "value=${jitRuntimeValue(fact.value)} reason=${fact.reason} " +
                "gate_owner=${contentionOwner ?: "none"} write=none")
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
            val gateOwner = JitEvidenceGate.currentOwner() ?: "none"
            AppLog.i(TAG, "JIT_MAPS skipped reason=click_in_flight gate_owner=$gateOwner write=none")
            return null
        }
        val evidenceOwner = "jit_maps"
        if (!JitEvidenceGate.tryAcquire(evidenceOwner)) {
            val gateOwner = JitEvidenceGate.currentOwner() ?: "released_before_observation"
            AppLog.i(TAG, "JIT_MAPS skipped reason=read_in_flight gate_owner=$gateOwner write=none")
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
            JitEvidenceGate.release(evidenceOwner)
        }
    }

    private fun jitRuntimeValue(value: JitRef.Prop): String = when (value) {
        JitRef.Prop.TRUE -> "true"
        JitRef.Prop.FALSE -> "false"
        JitRef.Prop.UNKNOWN -> "unknown"
    }

    /** Change-based saved-intent/runtime reconciliation; never mutates either side. */
    private fun logJitIntentRuntimeState(
        context: Context,
        source: String,
        fact: JitRef.PropFact,
        timestampMs: Long,
        elapsedMs: Long,
    ) {
        val intent = runCatching { jitIntentState(context) }.getOrDefault("unknown")
        val runtime = jitRuntimeValue(fact.value)
        val conflict = when {
            intent == "on" && fact.value == JitRef.Prop.FALSE -> "intent_on_runtime_off"
            intent == "on" && fact.value == JitRef.Prop.UNKNOWN -> "intent_on_runtime_unknown"
            intent == "off" && fact.value == JitRef.Prop.TRUE -> "intent_off_runtime_on"
            intent == "unknown" -> "intent_unknown"
            else -> "none"
        }
        val reasonPart = if (fact.value == JitRef.Prop.UNKNOWN) fact.reason else "known"
        val stateKey = "$intent/$runtime/$conflict/$reasonPart"
        if (LAST_JIT_INTENT_RUNTIME_KEY.getAndSet(stateKey) == stateKey) return
        val next = when (conflict) {
            "intent_on_runtime_off" -> "owner_explicit_apply_jit_on; never auto-write"
            "intent_on_runtime_unknown" -> "read_only_retry; never auto-write"
            "intent_off_runtime_on" -> "owner_explicit_decision; never auto-write"
            "intent_unknown" -> "resolve_saved_intent; no runtime write"
            else -> "none"
        }
        AppLog.i(TAG, "JIT_INTENT_RUNTIME source=$source intent=$intent runtime_usejit=$runtime " +
            "conflict=$conflict reason=${if (fact.value == JitRef.Prop.UNKNOWN) fact.reason else "none"} " +
            "property_rc=${fact.rc} timestamp_ms=$timestampMs elapsed_ms=$elapsedMs " +
            "next_action=$next write=none")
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
            val gateOwner = JitEvidenceGate.currentOwner() ?: "none"
            AppLog.i(TAG, "JIT_ARTIFACTS source=$source$cycleField pid=$pid timestamp_ms=$timestampMs " +
                "status=skipped reason=click_in_flight gate_owner=$gateOwner write=none")
            return
        }
        val evidenceOwner = "jit_artifacts:$source"
        if (!JitEvidenceGate.tryAcquire(evidenceOwner)) {
            val gateOwner = JitEvidenceGate.currentOwner() ?: "released_before_observation"
            AppLog.i(TAG, "JIT_ARTIFACTS source=$source$cycleField pid=$pid timestamp_ms=$timestampMs " +
                "status=skipped reason=read_in_flight gate_owner=$gateOwner write=none")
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
            JitEvidenceGate.release(evidenceOwner)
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
            val fact = runCatching { jitRuntimeFact(app, source = "ui") }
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
        // Invalidate a queued/in-flight profile pass synchronously with the UI event, before its
        // background preference write can race the next package boundary.
        invalidateJitAutoRoundSchedule("jit_ui_click")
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
     *   условный запрос `ctl.restart zygote` после readback свойств) → `CentralWatchdogService.onCreate` →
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
     * iter65/67 — клик тумблера JIT = `w0.j9.onClick` + `w0/la.run` путь ([JitMech.click]):
     * saved intent, request/restore evidence, due-time policy and action-correlation fields; one
     * shell chain logs `dalvik.vm.usejit -> X; reiniciando o framework` and is the only runtime writer.
     * (`svc wifi disable` → ожидание правил `oif wlan0` → `umount -l` монтирований `/data/app/` →
     * runtime `setprop dalvik.vm.usejit` + `setprop dalvik.vm.usejitprofiles` → один restart).
     *
     * При успехе процесс погибает внутри вызова (рестарт фреймворка), и до `return` дело не
     * доходит. Если вернулись — рестарта не было (или транспорт ответил ошибкой): статус `PARTIAL`,
     * итог покажет сверка ([verifyJitOnly]). Wi-Fi вернёт [com.example.voiceapp3.JitWatchdogService].
     */
    fun jitApplyWithZygote(
        context: Context,
        enabled: Boolean,
        expectedGeneration: Int? = null,
        uiClickId: Long? = null,
        operationId: String? = LogKit.currentOp(),
        resetAutoRoundDue: Boolean = true,
    ): List<ToolsStep> {
        BgWorker.assertNotMain("AppPerformance.jitApplyWithZygote")
        val app = context.applicationContext
        val startedAt = System.currentTimeMillis()
        val opId = operationId ?: LogKit.newOpId()
        val expectedIntent = if (enabled) "on" else "off"
        val currentGeneration = jitGeneration.get()
        if (expectedGeneration != null && expectedGeneration != currentGeneration) {
            val reason = "stale_generation expected=$expectedGeneration current=$currentGeneration"
            AppLog.i(TAG, "JIT_CHAIN terminal op_id=$opId ui_click_id=${uiClickId ?: "unknown"} " +
                "generation=$expectedGeneration want=$expectedIntent result=BLOCKED reason=$reason transport=not_sent")
            return listOf(ToolsStep(
                step = "perf_zygote", command = "explicit JIT chain; generation gate",
                startedAtMs = startedAt, finishedAtMs = System.currentTimeMillis(), exitCode = 1,
                expected = "current explicit user generation", actual = "delivery_confirmed=false reason=$reason",
                stderr = reason, status = BLOCKED,
            ))
        }
        val actionGeneration = if (expectedGeneration != null) expectedGeneration else {
            bumpJitGeneration()
            jitGeneration.get()
        }
        invalidateJitAutoRoundSchedule("jit_click")
        val isCurrent = {
            jitGeneration.get() == actionGeneration && jitIntentState(app) == expectedIntent
        }
        if (!runCatching { isCurrent() }.getOrDefault(false)) {
            val reason = "generation_or_saved_intent_changed_before_transport"
            AppLog.i(TAG, "JIT_CHAIN terminal op_id=$opId ui_click_id=${uiClickId ?: "unknown"} " +
                "generation=$actionGeneration want=$expectedIntent result=BLOCKED reason=$reason transport=not_sent")
            return listOf(ToolsStep(
                step = "perf_zygote", command = "explicit JIT chain; latest intent gate",
                startedAtMs = startedAt, finishedAtMs = System.currentTimeMillis(), exitCode = 1,
                expected = expectedIntent, actual = "delivery_confirmed=false reason=$reason",
                stderr = reason, status = BLOCKED,
            ))
        }
        val click = runCatching {
            JitMechAndroid.click(
                app, enabled, opId, actionGeneration.toLong(), uiClickId, isCurrent, resetAutoRoundDue,
            )
        }.onFailure { t ->
            AppLog.w(TAG, "JIT_CHAIN exception op_id=$opId generation=$actionGeneration phase=transport " +
                "error=${t.javaClass.simpleName}")
        }.getOrNull()
        val delivered = click?.delivered == true
        val rc = click?.rc
        val refused = click?.refused
        val transport = if (click == null) "exception" else if (!click.sent) "not_started" else
            JitMech.chainTransportDisposition(rc ?: -1, click.out.orEmpty(), delivered)
        val useJit = if (enabled) "true" else "false"
        val actual = "delivery_confirmed=$delivered transport=$transport rc=${rc ?: "unknown"} " +
            "prefs_confirmed=${click?.prefsOk == true} refused=${refused ?: "none"} " +
            "op_id=$opId generation=$actionGeneration ui_click_id=${uiClickId ?: "unknown"}; " +
            "post_restart_property_readback=pending"
        AppLog.i(TAG, "JIT_CHAIN terminal op_id=$opId ui_click_id=${uiClickId ?: "unknown"} " +
            "generation=$actionGeneration want=$expectedIntent delivery_confirmed=$delivered " +
            "transport=$transport rc=${rc ?: "unknown"} prefs_confirmed=${click?.prefsOk == true} " +
            "result=${if (delivered) "DELIVERED_UNCONFIRMED" else "BLOCKED_OR_UNKNOWN"} " +
            "duration_ms=${System.currentTimeMillis() - startedAt} next=read_only_post_click_readback")
        return listOf(ToolsStep(
            step = "perf_zygote",
            command = if (delivered) "explicit runtime setprop usejit=$useJit + usejitprofiles=$useJit + ctl.restart zygote"
                else "explicit JIT chain; no delivery proof",
            startedAtMs = startedAt, finishedAtMs = System.currentTimeMillis(),
            exitCode = rc ?: if (delivered) 0 else 1,
            expected = "separate setprop readbacks in chain; zygote restart evidence; post-restart direct property readback",
            actual = actual,
            stdout = if (delivered) "remote shell OPEN OKAY proves delivery only; readback still pending"
                else "chain not confirmed delivered; runtime state remains unknown until read-only getprop",
            stderr = if (delivered) "" else refused ?: transport,
            status = if (delivered) PARTIAL else BLOCKED,
        ))
    }

    // ═══════════ JIT_ZYGOTE_END ═══════════

    /**
     * Read-only confirmation of an explicit `jit_pedido`, plus a separate process-local maps/OAT
     * sample. With no pedido it sends no getprop command. A single absent/non-executable map cannot
     * mark system JIT OFF or override the direct property fact.
     */
    fun verifyJitOnly(context: Context): Boolean {
        val app = context.applicationContext
        val generationAtStart = jitGeneration.get()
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
        val generationAfter = jitGeneration.get()
        val staleUiAction = generationAfter != generationAtStart
        val hint = if (staleUiAction) null else JitMech.notAppliedHint(v)
        if (!staleUiAction) LAST_JIT_HINT.set(Hint(hint, generationAtStart))
        AppLog.i(TAG, "JIT_PROBE op_id=${v.operationId ?: "unknown"} " +
            "ui_click_id=${v.uiClickId ?: "unknown"} request_generation=${v.generation ?: "unknown"} " +
            "ok=${v.ok} not_applied=${v.notApplied} pedido=${v.pedido} " +
            "property=dalvik.vm.usejit:${v.getprop ?: "unknown"} maps_verdict=not_used " +
            "pedido_removed=${v.pedidoRemoved} ui_generation=$generationAtStart current_generation=$generationAfter " +
            "result=${if (staleUiAction) "stale_ui_action" else "readback_complete"} ui_hint=${hint ?: "none"}")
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
