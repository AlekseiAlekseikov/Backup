# Task 2 — режимы движения и рекуперации: долговременное сохранение и VHAL sync

## Отчёт

**Дата:** 2026-10-22
**Статус:** кодовый этап Task 2 закоммичен и отправлен в `fix/v2`; полный Android Gradle build и проверка на ГУ остаются **NOT VERIFIED**.

## Репозиторий и source identity

- Репозиторий: `Backup`; ветка `fix/v2`; remote `origin`.
- Базовый HEAD до изменений: `d291d3f4eec5ef02dddd0626305130c1def12349`.
- Коммит кода Task 2: `a82fb62df5687dc4292c2ab2a35a5dd6c9d08321` (`fix: persist vehicle modes only after VHAL confirmation`). На момент подготовки отчёта этот коммит был подтверждён как tip `origin/fix/v2`.
- Исходник всё ещё маркирован `versionCode=73`, `versionName=1.0.73`, `SOURCE_SHA=00328dd632f969b67b48a66bf3307dbce894c019`. Версия не повышалась до v74; BuildConfig marker не обновлялся.
- Рабочая копия после code commit была чистой. Полный code diff содержал 10 файлов: 8 изменённых и 2 новых; 711 insertions / 241 deletions.

## Свидетельства и границы вывода

- Ранее приложенные логи относятся к сборкам v73 (`97b8088`) и v74 (`1b8de60`), а не к текущему dirty diff/коммиту. Они не подтверждают поведение этого патча или переключение OEM UI на целевом ГУ.
- Перепроверены текущие EX2 IDs: DRIVE `0x214020D5` (`557850837`), RECUP `0x2140A6F3` (`557885171`), global area `0`. Центральный reference CentralEXAuto v3.3.9 подтверждал совпадающие значения режимов, но использовал другие property IDs; его IDs и startup replay не переносились.
- В текущем service lifecycle синхронизация остаётся read-only при старте/wake и продолжает callback + 2-секундный poll fallback. Слепой replay сохранённых preference обратно в VHAL не добавлялся.

## Что изменено

1. Выбор из приложения регистрируется как процессный intent до SET. Принятый VHAL SET не считается подтверждением состояния и сам по себе не меняет canonical preferences.
2. Преференция обновляется только после валидного typed VHAL readback: matching app readback подтверждает intent; более новый внешний VHAL факт побеждает intent; неизвестное/ошибочное/устаревшее наблюдение не затирает сохранённое значение. При неудачной записи preferences тот же sample остаётся повторно обрабатываемым.
3. `VehicleModeSyncTracker` принимает ordering watermark только после успешного сохранения или подтверждённого no-op. Время чтения приложения не подменяет timestamp VHAL sample.
4. QuickPanel оставляет highlight на последнем подтверждённом значении и показывает отправку запроса, не оптимистичное переключение.
5. Режимные события идут через `AppLog.i/w` в основной logging pipeline. `VehicleModeLogGate` пишет первые/изменившиеся факты сразу и агрегирует одинаковые polling факты; tracking ограничен двумя свойствами с периодом repeat-summary 60 секунд. Полноценная файловая ротация на устройстве этим отчётом не подтверждается.
6. Backup остаётся на canonical keys `vehicle_mode` и `recuperation_mode`; app intent в backup не добавлялся. Тестовые проверки покрывают разрешённые значения и исключение произвольного app-intent key.

## Изменённые файлы

- `app/src/main/java/com/example/voiceapp3/handlers/DriveModeHandler.kt`
- `app/src/main/java/com/example/voiceapp3/handlers/RecupModeHandler.kt`
- `app/src/main/java/com/example/voiceapp3/handlers/VehicleModePreferences.kt`
- `app/src/main/java/com/example/voiceapp3/handlers/VehicleModeSyncTracker.kt`
- `app/src/main/java/com/example/voiceapp3/handlers/VehicleModeLogGate.kt` *(новый)*
- `app/src/main/java/com/example/voiceapp3/ui/QuickPanel.kt`
- `app/src/test/java/com/example/voiceapp3/handlers/VehicleModePersistenceContractTest.kt`
- `app/src/test/java/com/example/voiceapp3/handlers/VehicleModeSyncTrackerTest.kt`
- `app/src/test/java/com/example/voiceapp3/handlers/VehicleModeLogGateTest.kt` *(новый)*
- `app/src/test/java/com/example/voiceapp3/tools/Iter67RemainingFixTest.kt`

## Тесты и проверки

### Целевой Android-free subset — PASS

Изолированно скомпилированы актуальные `VehicleModeSyncTracker.kt`, `VehicleModeLogGate.kt` и тесты `VehicleModeSyncTrackerTest`, `VehicleModeLogGateTest`, `VehicleModePersistenceContractTest`; запуск выполнен через JUnit 4.13.2 с Kotlin compiler 2.2.0 из Gradle 9.1 distribution, Java 11 target.

Команда компиляции:

```bash
GRADLE_LIB=/home/user/.gradle/wrapper/dists/gradle-9.1.0-bin/9agqghryom9wkf8r80qlhnts3/gradle-9.1.0/lib
CP="$GRADLE_LIB/kotlin-stdlib-2.2.0.jar:/home/user/toolchains/jars/junit-4.13.2.jar:/home/user/toolchains/jars/hamcrest-core-1.3.jar"
OUT=/tmp/voiceapp3-task2-kotlin-tests
mkdir -p "$OUT"
java -cp "$GRADLE_LIB/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 11 -classpath "$CP" -d "$OUT" \
  app/src/main/java/com/example/voiceapp3/handlers/VehicleModeSyncTracker.kt \
  app/src/main/java/com/example/voiceapp3/handlers/VehicleModeLogGate.kt \
  app/src/test/java/com/example/voiceapp3/handlers/VehicleModeSyncTrackerTest.kt \
  app/src/test/java/com/example/voiceapp3/handlers/VehicleModeLogGateTest.kt \
  app/src/test/java/com/example/voiceapp3/handlers/VehicleModePersistenceContractTest.kt
```

Команда запуска тестов:

```bash
java -cp "$OUT:$CP" org.junit.runner.JUnitCore \
  com.example.voiceapp3.handlers.VehicleModeSyncTrackerTest \
  com.example.voiceapp3.handlers.VehicleModeLogGateTest \
  com.example.voiceapp3.handlers.VehicleModePersistenceContractTest
```

Результат: **OK (25 tests)**. Дополнительная Kotlin compile-проверка mode-core (`VehicleModePreferences`, оба handler, model/readback, tracker и log gate) с временными API-compatible stubs завершилась успешно; это не замена compile against реальным Android/AGP API.

`git diff --check`: **PASS**.

### Полный Android модуль и устройство — NOT VERIFIED

Команда:

```bash
./gradlew :app:testDebugUnitTest --no-daemon --console=plain --stacktrace
```

остановилась до конфигурации/компиляции проекта: Gradle 9.1 требует JVM 17+, а доступна только Java 11. Настроенная локальная Android SDK директория в этом окружении отсутствует; предоставленная SDK-заготовка не содержит platform/build-tools. Полный Android test/build и runtime запись внешнего backup не запускались.

На ГУ не проверялись app SET, OEM UI change, persistence после process restart, callback loss/poll fallback и реальные typed VHAL readback. Hardware acceptance — **NOT VERIFIED**.

## Acceptance summary

| Критерий | Статус | Основание/ограничение |
|---|---|---|
| Intent отделён от подтверждённого режима; VHAL sample ordering и retry после failed prefs write | **PASS** | Tracker tests и source contracts; Android integration build не выполнен |
| Unknown/error/out-of-order не затирает известное значение; свежий внешний факт выигрывает | **PASS** | Tracker tests/source contracts; устройство не проверено |
| QuickPanel не показывает pending intent как confirmed selection | **PASS** | Source contract test |
| Canonical backup keys и разрешённые значения | **PASS** для source contract; **NOT VERIFIED** для runtime backup/restore | Runtime Android test не запускался |
| AppLog wiring и bounded repeat aggregation | **PASS** для source wiring и log gate tests; **NOT VERIFIED** для устройства/rotation | AppLog pipeline не запускался на ГУ |
| Полный Gradle test/build | **NOT VERIFIED** | Нет JVM 17+ и доступного Android SDK |
| Поведение EX2/IHU629G | **NOT VERIFIED** | Аппаратная проверка не выполнялась |

Установка APK, изменение данных и дальнейшая публикация/release не выполнялись.
