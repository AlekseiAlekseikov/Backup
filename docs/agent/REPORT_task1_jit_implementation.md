# Task 1 — JIT: отчёт по реализации

- **Дата:** 2026-10-22
- **Репозиторий:** `AlekseiAlekseikov/Backup`, ветка `fix/v2`
- **База до реализации:** `8570569e4923c5fa6c5487d235b98cdca00464f1`
- **Коммит реализации:** `490e87ac50602e47cf5549a5712fd3fdcff9a7a3` — `Implement guarded JIT apply and profile rounds` (запушен в `fix/v2`)
- **Объём:** только Task 1 (JIT). Задачи 2–6 не затрагивались.

## Итог

Реализовано разделение сохранённого пользовательского намерения JIT, runtime-свойств и process-local свидетельств. Runtime `usejit`/`usejitprofiles` меняются только через явное пользовательское действие. Добавлены подтверждаемое повторное применение ON и подтверждение для ручного `speed-profile` sweep. Автоматический профильный runner сохранён и усилен проверками готовности, ресурсов, пакетов и конкуренции.

**Ограничение:** полный Gradle-тестовый набор, сборка APK и проверка на целевом устройстве не выполнены. Для доступного в sandbox покрытия выполнен отдельный изолированный Kotlin/JUnit-прогон выбранных JIT-тестов; он не заменяет Android/Gradle-компиляцию. Точные результаты и границы — в таблице проверок.

## Что изменено

### 1. Намерение, runtime-факт и повторное применение

- UI позиционирует JIT-переключатель по сохранённому намерению; `getprop dalvik.vm.usejit` и активность процесса показываются отдельно. Неизвестный runtime-факт не превращается в OFF, а отсутствие JIT-карты в одном снимке не трактуется как глобальный OFF.
- При сохранённом ON доступно отдельное действие **«Повторно применить JIT ON…»** с подтверждением. Оно не переключает intent на OFF и не передвигает переключатель вслед за readback.
- Click ID и поколение проходят через UI/bridge/backend. Устаревшее действие блокируется до записи/отправки, когда это обнаружено; post-click reconciliation проверяет поколение после чтения runtime property, runtime-конфигурации и сохранённого intent, прежде чем планировать профильную работу.

### 2. Явная цепочка применения

- `JitMech` записывает и проверяет request/restore/correlation prefs до отправки. Ошибка обязательной записи или readback блокирует runtime-цепочку.
- Цепочка отдельно выполняет `setprop` и `getprop` для `dalvik.vm.usejit` и `dalvik.vm.usejitprofiles`. Запрос одного `ctl.restart zygote` допускается только при успешных `setprop` и совпадающих readback обоих свойств.
- Логи различают доставку shell (`OPEN OKAY`) и подтверждённый результат, содержат корреляцию и коды отдельных шагов. Runtime-записи `persist.dalvik.vm.usejit` не добавлены. Boot/periodic/post-click probes остаются read-only.

### 3. Автоматические и ручные профильные раунды

- Сохранены первое окно накопления **2 часа**, ежедневный график и defer/retry. OFF и явный повторный ON сохраняют due-time evidence; новое ON-намерение начинает новое окно накопления.
- Перед `speed-profile` требуется сохранённый opt-in, `usejit=true`, `usejitprofiles=true`, оба наблюдаемых dexopt mode (`pm.dexopt.install` и `pm.dexopt.bg-dexopt`) равны `speed-profile`, не менее `819 200 kB` `MemAvailable` и `1 000 000 000` свободных байт на `/data`.
- Кандидаты берутся только из выбранного Keep-Alive allowlist; проверяются синтаксис, установка/включённость, профиль, compiler status и отсутствие активного процесса. Неизвестное свидетельство ведёт к defer, а подтверждённо пустой профиль отличён от unreadable/unknown. За один проход — не более двух пакетов; между двумя кандидатами выдерживается 90 секунд.
- Автоматическая команда — по одному пакету: `cmd package compile -m speed-profile <pkg>`; нет `-f`, `force-stop` и sweep всех пакетов. Terminal success требует успешного результата команды, ожидаемого compiler status и readback непустого профиля.
- Ручной sweep требует подтверждения и использует тот же gate/runner. Автоматический, ручной profile и отдельный full-speed путь сериализованы общим runner lock; добавлены поколения/sequence leases и повторные проверки перед компиляцией.

### 4. Основные изменённые файлы

- Main: `AppPerformance.kt`, `JitLearningPolicy.kt`, `JitMech.kt`, `JitMechAndroid.kt`, `ToolsBackend.kt`, `ToolsPanel.kt`, `UiBridge.kt`.
- Регрессии/wiring: `Iter65JitAndroidTest.kt`, `Iter65JitClickWiringTest.kt`, `Iter65JitMechTest.kt`, `Iter65JitVerifyWiringTest.kt`, `Iter66ZygoteEvidenceTest.kt`, `Iter67JitLearningPolicyTest.kt`, `JitPeriodicRuntimeProbeTest.kt`, `JitTask4RegressionTest.kt`, `JitUiStateTest.kt`.

## Проверки и границы доказательств

| Проверка | Результат | Что именно подтверждает |
|---|---|---|
| `git diff --check` | **PASS** | Нет ошибок пробелов/конфликтных маркеров в patch реализации. |
| Shell-harness извлечённой click-цепочки с fake-командами | **PASS** | ON/OFF syntax; restart при совпадающих readback; отсутствие restart при mismatch/сбое `setprop`; лимит 20 итераций; размонтируются только `/data/app` mount paths. Это не запуск на Android. |
| Shell-harness profile-evidence script с fake-командами | **PASS** | Разбор readable, missing, unknown и running-пакетов в семипольные evidence rows. Это не запуск Kotlin-тестов. |
| Проверка порядка post-click generation fences | **PASS** | Устаревшее поколение останавливает дальнейшее чтение/планирование после каждого контрольного readback. Source-level harness, не JUnit. |
| Изолированный Kotlin/JUnit-прогон выбранных JIT-тестов | **PASS — 37 тестов** | Kotlin 2.0.21 (`-jvm-target 11`), JUnit 4.13.2; исходники `JitLearningPolicy.kt`, `JitMech.kt`, `CommandAudit.kt` и три класса: `Iter65JitMechTest`, `Iter65JitClickWiringTest`, `Iter67JitLearningPolicyTest`. Использованы временные JVM-stubs для зависимостей `JitRef`/`AdbClient`; `AppPerformance.kt` проверяется статически, не компилируется этим harness. |
| `./gradlew :app:testDebugUnitTest` | **BLOCKED / не запускалось** | Gradle 9.1.0 требует JVM 17+, в среде доступна Java 11. Android SDK из `local.properties` также недоступен. |
| APK build / install / device acceptance | **NOT DONE** | Команды JIT, Wi-Fi restoration, PID zygote, root/channel, profile compilation и поведение на целевом устройстве не проверялись. |
| CI | **NOT CHECKED** | Статус CI для обновления отчёта и тестовых исправлений не проверялся. |

Изолированный JUnit-результат относится только к указанным трём классам и к перечисленному набору исходников со временными JVM-stubs; он не подтверждает прохождение всего набора тестов приложения. Во время подготовки исправлена некорректная Kotlin-экранировка `\d` в regex `JitMech.kt` (строка должна содержать `\\d`). Первый запуск JUnit дал 36 pass и 1 failure: статическая проверка wiring ошибочно считала диагностическую строку `Prefs2.readBoolean` записью настроек. Проверка уточнена: она блокирует прямые `edit()`/`Prefs2.put` и требует readback через `jitIntentState(app)`. Повторный запуск: `OK (37 tests)`. Эти две локальные правки включены в это обновление ветки. Shell-harness и source checks также не заменяют полный Android/Gradle-прогон или device acceptance.

## Осталось вне этой реализации

- Не повышались `versionCode`/`versionName`, не обновлялись source marker и APK; релиз не выполнялся.
- Не проверялись root-доступ, фактическое выполнение property writes, рестарт zygote, восстановление Wi-Fi и profile compile на ГУ.
- До запуска Kotlin/Gradle-тестов требуется JDK 17+ и доступный Android SDK.
