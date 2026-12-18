# Отчёт Task 1 — диагностика конкуренции JIT evidence gate

**Статус:** кодовый этап патча реализован; выполнение JUnit/build и проверка на целевом ГУ не подтверждены.

## Контекст

- Репозиторий: `Backup`, ветка `fix/v2`.
- Базовый `HEAD`: `266b87422fa5427f8714f64e7e88f69596ae4375`.
- На базовом checkout маркеры сборки оставались `versionCode=73`, `versionName=1.0.73`, `SOURCE_SHA=00328dd632f969b67b48a66bf3307dbce894c019`.
- В ранее исследованных логах наблюдался отказ чтения runtime-конфигурации из-за занятого gate. Старый gate хранил только busy-флаг, поэтому установить исторического владельца по исходному событию нельзя.

## Что изменено

1. `JitEvidenceGate` теперь хранит owner-фазу/источник (`AtomicReference<String?>`) и освобождается только совпадающим owner-токеном. Отказы захвата пишут наблюдавшегося владельца; устаревший release не снимает чужую блокировку.
2. В `AppPerformance.readJitLearningRuntimeResult()` сохранены причина и owner runtime-чтения. Gate contention, активный JIT click, тайм-аут, недоступность root-канала, прочая transport-ошибка и неразбираемый ответ различаются. При успешном захвате по-прежнему выполняется свежее четырёхсвойственное shell-чтение; `LAST_JIT_FACT` не используется как разрешение profile learner.
3. Причина/owner передаются в `readProfileRuntimeGate()` и отражаются в логах auto-round defer. При неизвестных данных компиляция не начинается; повтор планируется через фиксированные `900000 ms`, сохранённый due не переписывается. Это фиксированный интервал, а не ограничение максимального числа повторов.
4. Логи fact-retry различают `cache` и `shell`, добавляют rc/reason и сохраняют эти поля для terminal `gave_up`.
5. Проверки gate-related источников обновлены под owner API. UI-путь явного «Apply JIT ON», запрет автоматической записи runtime JIT на старте и существующая политика автоматического profile learning после opt-in этим патчем не изменялись.

## Изменённые файлы

- `app/src/main/java/com/example/voiceapp3/tools/AppPerformance.kt`
- `app/src/main/java/com/example/voiceapp3/tools/JitArtifactDiagnostics.kt`
- `app/src/main/java/com/example/voiceapp3/tools/JitMechAndroid.kt`
- `app/src/test/java/com/example/voiceapp3/tools/Iter67JitLearningPolicyTest.kt`
- `app/src/test/java/com/example/voiceapp3/tools/JitEvidenceGateTest.kt`
- `app/src/test/java/com/example/voiceapp3/tools/JitArtifactDiagnosticsWiringTest.kt`
- `app/src/test/java/com/example/voiceapp3/tools/JitTask4RegressionTest.kt` — только обновление проверок совместного gate API.

## Проверки и ограничения

- `git diff --check`: прошёл.
- Выполнены 17 целевых source-structure assertions; подтверждено отсутствие старых вызовов gate без owner.
- Добавлены регрессии на конкурентное владение gate, stale release, fail-closed defer, сохранение due, фиксированный retry и отсутствие compile до свежего успешного runtime-read. **JUnit не запускался.**
- Gradle/JUnit и сборка не запускались: доступна Java 11, Gradle Wrapper — 9.1.0 (нужен JDK 17), настроенная в checkout Android SDK-директория в этой среде отсутствует.
- Проверка на целевом головном устройстве, установка APK и аппаратные readback — **NOT VERIFIED**.
- Этот отчёт и патч относятся только к Task 1; версия не повышалась до v74, задачи 2–6 не включены.
- Отчёт подготовлен поверх указанного базового commit; SHA итогового commit фиксируется историей ветки `fix/v2`.
