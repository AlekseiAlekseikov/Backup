package com.example.voiceapp3

import android.app.Application
import com.example.voiceapp3.tools.AppLog
import com.example.voiceapp3.tools.BgWorker
import com.example.voiceapp3.tools.LockSound
import com.example.voiceapp3.tools.NetworkTtl
import com.example.voiceapp3.tools.Prefs2
import com.example.voiceapp3.tools.ScreenBrightness
import com.example.voiceapp3.tools.WindowDoors

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val tAppOnCreate = android.os.SystemClock.uptimeMillis()
        // Инициализируем логгер ПЕРВЫМ делом — до любых других модулей.
        AppLog.init(this)
        // Восстановление делается до фоновых компонентов и только при пустых CPS и DPS.
        Prefs2.initializeExternalBackup(this)
        // Явная строка версии — чтобы владелец мгновенно видел в логе, какая
        // сборка запущена (без гаданий по размеру APK).
        // iter33k §5.2: SHA — из маркера `app/buildinfo.properties` (его пишет агент в handoff-коммите),
        // иначе GITHUB_SHA, иначе честное `local`. `git rev-parse` больше не используется:
        // на машине владельца он печатал чужой SHA из старого .git.
        val commit = BuildConfig.GIT_COMMIT.trim().ifBlank { "local" }
        AppLog.i("App", "BUILD: versionCode=${BuildConfig.VERSION_CODE} versionName=${BuildConfig.VERSION_NAME} " +
            "commit=$commit ci_run=${BuildConfig.CI_RUN}")
        // iter25 P0-F: явная отметка «безопасной» сборки — в 1.0.46 старт писал в mt_gpio
        // (пин 151) и гасил USB на машине. Теперь в sysfs/USB-узлы приложение не пишет.
        AppLog.i("App", "USB_GUARD: iter25 — запись в mt_gpio отключена (1.0.46 гасила USB), sysfs/USB не трогаем")
        AppLog.i("App", "=== Application.onCreate === (uptime=${android.os.SystemClock.elapsedRealtime()}ms)")
        // iter17: явная диагностика хранилищ — чтобы сразу видеть, в каком
        // из них лежит какой флаг (CPS против DPS). Помогает отличить
        // "тогл выключен" от "тогл читается не из того файла".
        AppLog.i("App", "PREFSTORE: " +
            "${Prefs2.diag(this, WindowDoors.PREF_WINDOW_DRIVER_ON_DOOR)} " +
            "${Prefs2.diag(this, WindowDoors.PREF_WINDOW_OPPOSITE_ON_DOOR)} " +
            "${Prefs2.diag(this, LockSound.PREF_LOCK_SOUND_ENABLED)} " +
            "${Prefs2.diag(this, LockSound.PREF_UNLOCK_SOUND_ENABLED)} " +
            "${Prefs2.diag(this, NetworkTtl.PREF_TTL_65_ACTIVE)} " +
            "${Prefs2.diag(this, ScreenBrightness.PREF_KEEP_AWAKE)} " +
            "${Prefs2.diag(this, ScreenBrightness.PREF_REMEMBER)}")
        // iter33j §4.5: мусор прошлых версий в persist.sys.hvacdigital.* (числа вместо флагов,
        // фантомный `temp_ext`) вычищаем один раз за процесс, в фоне — не на главном потоке.
        BgWorker.post("PersistCleaner.cleanupOnce") { runCatching { com.example.voiceapp3.tools.PersistCleaner.cleanupOnce() } }
        // iter33m §3.3: стартовая READ-ONLY диагностика — что реально лежит в persist.sys.hvacdigital.*
        // (три имени наружней) и что в settings про плагин SystemUI. Ничего не пишем и не удаляем.
        BgWorker.post("HvacFlagsApply.startupDiagnostics") {
            runCatching { com.example.voiceapp3.tools.HvacFlagsApply.startupDiagnostics() }
        }
        // iter33n §3 / iter65: строка `JIT_BOOT runtime=…` (только dalvik.vm.usejit) — на каждом старте,
        // независимо от тумблера (после ребута иначе состояние JIT по логу неизвестно).
        BgWorker.post("AppPerformance.jitBootProbe") {
            runCatching { com.example.voiceapp3.tools.AppPerformance.jitBootProbe(this) }
        }
        // v71 task 3: independent process-level timer; the delayed samples are read-only and
        // continue without opening the Tools panel. Application.onCreate runs for UI and service starts.
        BgWorker.post("AppPerformance.startPeriodicJitRuntimeProbe") {
            runCatching {
                com.example.voiceapp3.tools.AppPerformance.startPeriodicJitRuntimeProbe(
                    this,
                    source = "application_onCreate",
                )
            }
        }
        // iter33p §1 (решение владельца 09.11): авто-восстановления JIT при загрузке НЕТ.
        // `setprop dalvik.vm.usejit` не персистентен — после ребута тумблер просто off,
        // владелец включает его сам (как у референса: рестарт фреймворка только по клику).
        // iter20: ОДИН BgWorker-пост — чтение screen_off_timeout ДО любых записей (с ретраем root-канала),
        // сразу же вердикт DURABLE_AFTER_REBOOT, и только потом ensureKeepAwake/runBootDiag.
        // Устранена гонка потоков из iter19 (два независимых поста на 4-поточном пуле).
        ScreenBrightness.bootDurableCheckAndThen(this) { ScreenBrightness.ensureKeepAwake(this) }
        // iter16: инициализируем наблюдателя дверей (для механизма "стекло при
        // открытии двери") ВНЕ зависимости от EXTRA_BOOT_RESTORE — раньше он
        // вызывался только из boot-ветки, поэтому при обычном запуске не работал.
        BgWorker.post("App.windowDoors") { WindowDoors.maybeInit(this) }
        // Фоновая диагностика при старте: uid/SELinux/su-бинарники/sysfs battery/temperature props
        Thread { rootDiagnostic() }.start()
        AppLog.i("App", "Application.onCreate done in ${android.os.SystemClock.uptimeMillis() - tAppOnCreate}ms")
    }

    private fun rootDiagnostic() {
        val script = """
            echo "=== uid/context ==="
            id
            echo "=== SELinux ==="
            getenforce 2>&1 || echo "no getenforce"
            echo "=== su binaries ==="
            for p in /sbin/su /system/bin/su /system/xbin/su /su /magisk/.core/bin/su /debug_ramdisk/su /product/bin/su /vendor/bin/su; do
                if [ -e "${'$'}p" ]; then ls -laZ "${'$'}p" 2>&1; else echo "${'$'}p: MISSING"; fi
            done
            echo "=== test su variants (uid=0?) ==="
            runTest() { echo "--- ${'$'}1 ---"; eval "${'$'}1 id" 2>&1 | head -2 || echo "(failed)"; }
            runTest "/sbin/su 0 sh -c"
            runTest "/system/xbin/su 0 sh -c"
            runTest "/system/bin/su 0 sh -c"
            runTest "/system/bin/su -c"
            runTest "/system/xbin/su -c"
            runTest "su -c"
            echo "=== sysfs battery ==="
            for f in /sys/class/power_supply/*/capacity; do
                [ -e "${'$'}f" ] && echo "${'$'}f = ${'$'}(cat ${'$'}f 2>&1)"
            done
            echo "=== outside temp props ==="
            getprop 2>&1 | grep -iE "outside|exttemp|ambient_temp|out_temp|hvac|android.car.hvac.demo" | head -20
            echo "=== ttl /proc ==="
            cat /proc/sys/net/ipv4/ip_default_ttl 2>&1
        """.trimIndent()
        try {
            val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", script))
            val out = p.inputStream.bufferedReader().readText()
            val err = p.errorStream.bufferedReader().readText()
            p.waitFor()
            AppLog.i("App", "startup diagnostic (plain sh):\n$out$err")
        } catch (t: Throwable) {
            AppLog.e("App", "startup diagnostic failed", t)
        }
    }
}
