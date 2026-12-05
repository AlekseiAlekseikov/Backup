# Отчёт v67 — сетевая диагностика и оставшиеся пункты

## Актуальное состояние на 2026-10-22

Рабочая ветка — `fix/v2`, базовый `HEAD=origin/fix/v2=0c146cee9f667e1919bb1b2de67c4f6aa0e99bd3`. В этом checkout `HEAD` ещё содержит `versionCode=66` / `1.0.66`; текущие незакоммиченные изменения поднимают версию до `67` / `1.0.67`. Изменения не закоммичены и не отправлены.

- `git diff --check` — **пройден**.
- Выполнены статические проверки исходников/маршрутов: **12/12 пройдены**.
- Штатный `/home/user/runtests67.sh` всё ещё указывает на отсутствующий `/home/user/toolchains2/kotlinc/lib/kotlin-compiler.jar`. Обходной изолированный JVM-harness использовал Kotlin compiler embeddable **2.2.0** из кэша Gradle 9.1, Java 11 и тестовые Android stubs; временный `org.json.JSONObject` compile-stub компенсировал отсутствие Android JSON-класса в старом `android.jar`. Выбранные JVM-совместимые исходники скомпилированы, `Iter67*Test` + `NoApplyButtonTest`: **70 тестов пройдены**. Это не полная компиляция Android app и не проверка реального `org.json`/runtime.
- `JAVA_HOME=/usr/lib/jvm/jdk-11 ./gradlew --version` показал Gradle 9.1.0, но `:app:assembleDebug` ранее завершился до сборки: Gradle 9.1 требует JVM 17+, в среде доступна JVM 11. APK **не собран**.
- `adb` отсутствует; установка/подпись на ГУ, `sh6_pre/post`, чтение логов ГУ и любые реальные проверки JIT/звука/HVAC **не выполнялись**.

Историческая запись о сетевой диагностике ниже сохранена отдельно. Добавленная после неё секция перечисляет текущие изменения и не объявляет проверку на устройстве.

## Предыдущий отчёт: коммиты сетевой диагностики

| Коммит | Изменение |
|---|---|
| `fc44ed1` | Перенос стартовой диагностики после запуска Wi-Fi watchdog; окно восстановления + 15 с на появление/ассоциацию `wlan0`. |
| `ad20b68` | Однократный admission gate для внешнего запроса диагностики и регрессия на дублирующие запросы. Внутренние ограниченные повторы одного runner сохранены. |

## Предыдущий отчёт: диагноз и правка

В предоставленном `/home/user/uploads/voiceapp3-04.12.2026.log` ранний снимок сообщает `Device "wlan0" does not exist` (строка 333). Позже интерфейс уже существует, но сначала в состоянии `DOWN` (строка 1608), затем `UP,LOWER_UP` (строка 1804); последующий итог содержит `ping_ip=ok/echo_received` и `ping_name=ok/echo_received` (строка 1906). Это исторические данные лога, а не проверка новой версии на устройстве.

- `app/src/main/java/com/example/voiceapp3/VoiceAssistantService.kt:269-280`: сначала запускается `JitWatchdogService`, затем запрашивается стартовая диагностика с combined delay.
- `app/src/main/java/com/example/voiceapp3/tools/JitNet.kt:20-22`: watchdog restore — 15 000 мс; дополнительное settling-окно — 15 000 мс; диагностика планируется через 30 000 мс от запроса после старта watchdog. Команды включения Wi-Fi в диагностику не добавлялись; сбор остаётся read-only.
- `app/src/main/java/com/example/voiceapp3/tools/JitNet.kt:117-140` и `app/src/main/java/com/example/voiceapp3/tools/JitNetCore.kt:565-584`: один внешний вызов на процесс допускается через `DiagRequestGate`; повторный до завершения сбора явно пропускается как `duplicate_request` и не создаёт второй runner. Лимитированные попытки принадлежат принятому runner и не отключены.

## Предыдущий отчёт: регрессии и проверки

Добавлен `Iter67NetworkDiagRecoveryTest`:

1. проверяет 15 с на restore + 15 с на ассоциацию = 30 с;
2. проверяет, что watchdog запускается до запроса read-only диагностики;
3. делает два запроса через production gate и утверждает, что callback планирования срабатывает ровно один раз; также закрепляет связь gate с `requestDiagOnce`.

Существующие проверки контракта обновлены в `JitMountDiagTest` и `InternetDiagTest`.

Успешная команда:

```text
W=/home/user/w bash /home/user/runtests67.sh Iter67NetworkDiagRecoveryTest InternetDiagTest Iter65JitMechTest JitMountDiagTest
OK (63 tests)
```

`git diff --check` прошёл без замечаний.

## Предыдущий отчёт: ограничения и публикация

- **Проверка на устройстве не выполнялась.** Не утверждается, что новая задержка подтвердила доступность `wlan0` на ГУ.
- Android Gradle build в этой работе не запускался; ранее он не стартовал в этой среде, поскольку Gradle 9.1 требует JVM 17+, а доступна JVM 11.
- Другие задачи из общего v67-промпта (меню, status-bar/HVAC, остальные JIT/звук/prefs пункты и т. п.) этим отчётом не заявляются как выполненные.
- Первые попытки обычного `git push origin fix/v2` были отклонены GitHub (`Authentication failed`); временные файлы авторизации удалены. После повторной авторизации обычный push прошёл: `9d62e43..bbb02e7 fix/v2 -> fix/v2`. `main` не затрагивалась, `--force` не применялся; секрет в репозиторий или отчёт не добавлялся.

## Доработка PROMPT_V67_FIX_REMAINING.md · 2026-10-22

### Изменённые файлы

| Файл | Изменения |
|---|---|
| `app/build.gradle.kts:78-79` | Повышение `versionCode` с 66 до 67 и `versionName` с `1.0.66` до `1.0.67`. |
| `app/src/main/java/com/example/voiceapp3/ui/ToolsPanel.kt:432-449,903-1035,1090-1110` | Обычная страница статуса оставлена только с тумблерами/справкой. Dev-страница сгруппирована по сети, JIT, звуку, дисплею, HVAC/SystemUI, shell и логам; удалены неработающие кнопки gong/door injection, результат shell-команды показывает `exitCode`. One-shot уведомляет только о передаче запуска, а не о завершении. |
| `app/src/main/java/com/example/voiceapp3/ui/ToolsCatalog.kt:32-37,83` | Подписи групп dev-диагностики и справка о немедленном применении status-bar тумблеров. |
| `app/src/main/java/com/example/voiceapp3/ui/UiBridge.kt:625-730` | Обработчики shell, logcat, журнала приложения, root-check, AVAS, синхронизации иконок, VHAL и JIT/ADB действий возвращают результат в UI; проверка root теперь устанавливает `rc` по verdict. Удалены оставшиеся маршруты check-serial и инъекции дверных событий. |
| `app/src/main/java/com/example/voiceapp3/tools/StatusIcons.kt:211-231,1090-1128,1171-1180` | On-demand VHAL-дамп возвращает `File?` для UI. Путь HVAC-тумблера документирован как немедленный `HvacFlagsApply.toggleOutcome`/`bar_recarga`, без установки APK/bind-mount; watchdog описан как read-only. Исполняющая логика тумблера отдельно не менялась. |
| `app/src/main/java/com/example/voiceapp3/tools/LockSound.kt:489-530` | Добавлен `isVisibleSoundFileName`; `scanAndCopy` пропускает все имена с ведущей точкой (включая `._*.wav`) и скрытые каталоги, список выбора также скрывает такие имена. |
| `app/src/main/java/com/example/voiceapp3/tools/Prefs2.kt:42-134,157-604,857-915,1103-1123,1191-1210` | Allowlist пользовательских значений, фиксированный путь `/sdcard/voiceapp3/prefs_backup.json`, проверка CPS/DPS, debounced-запись и чтение ограниченного JSON, typed/range validation, замена временного файла, восстановление только при пустых обоих хранилищах и readback обеих копий. Включены безопасные пользовательские настройки lock sound, TTL, HVAC/status, темы, яркости, wake-word и другие перечисленные в allowlist параметры; токены, журналы и диагностические состояния не включаются. Добавлена отдельная регрессия на отсутствие/расхождение CPS/DPS в legacy-снимке без ревизий. |
| `app/src/main/java/com/example/voiceapp3/App.kt:17-19` | Backup/recovery инициализируются после `AppLog.init` и до фоновых компонентов. |
| `app/src/main/java/com/example/voiceapp3/MainActivity.kt:300-348` | Для Android 9 запрашиваются уже объявленные READ/WRITE_EXTERNAL_STORAGE; recovery повторяется перед запуском и после ответа на permission dialog. Сервис перезапускается только если в этом запросе было выдано permission микрофона. |
| `app/src/test/java/com/example/voiceapp3/tools/Iter67RemainingFixTest.kt` | Добавлены JVM/статические регрессии страниц/маршрутов, скрытых файлов, backup allowlist/empty-store gate, CPS/DPS-конфликтов и pure decoder validation; вошли в ограниченный прогон из 70 passing tests. |
| `docs/agent/REPORT_v67_fix.md` | Сохранена историческая запись по сети, добавлены актуальные изменения, проверки и ограничения. |

### Что исправлено и какие строки ожидаются

- Кнопки температурной разведки, пробы наружного слота, mount и восстановления удалены из «Строки состояния» и помещены в dev-группу. Применение обычного status-bar тумблера остаётся отдельным от ручной установки плагина.
- Неиспользуемые gong/door-injection controls убраны; связанные DEV-действия имеют обработчики или явный результат в UI. Root/logcat/shell показывают код завершения; AVAS выводит `AVAS_TEST ok=...`; VHAL показывает путь к созданному файлу.
- Backup пишет диагностические строки `PREFS_BACKUP write=ok entries=… path=/sdcard/voiceapp3/prefs_backup.json` (Prefs2.kt:254) и `PREFS_BACKUP restore=ok|partial restored=… failed=… entries=… path=…` (Prefs2.kt:490); причины отказа, например непустые CPS/DPS, permission или конфликт копий, логируются без значений настроек. Legacy-снимок без ревизий не принимается, если allowlist-ключ есть только в одном store либо значения CPS/DPS расходятся; ревизованный снимок использует правила победителя по большей ревизии, а равные ревизии должны совпадать. `vent_owners`/`vent_windows` исключены как runtime-состояние окон автомобиля; `ui_theme_effective_id` и `telemetry_mirrored_theme_mode` — производные/зеркальные cache-ключи (выбранная тема `ui_shell_theme_id` включена). Keep-alive packages хранятся в отдельном preferences-файле и в backup `Prefs2` не входят. Это **ожидаемые шаблоны**, не строки, считанные с ГУ.
- Изменённый source-фильтр исключает ведущую точку и при копировании, и при выборе. Ожидаемые на устройстве `LOCK_SOUND_STATE applied=ok` (LockSound.kt:74,82), `JIT_VERIFY_DELAY` / `JIT_PROBE ok=...` (AppPerformance.kt:1018,1034-1037,1301) и успешное воспроизведение звука **не наблюдались** в этом ходе.

### Уже присутствовало в базовом HEAD и не переписывалось

- В `JitLearningPolicy.kt` и `AppPerformance.kt` уже есть первый автоматический раунд примерно через 2 часа, затем суточный интервал, gate по включённой автоматике, `usejit=true`, `usejitprofiles=true`, `MemAvailable ≥350 MiB` и непустому профилю; повторная проверка после клика задержана на 20 с. Это статическое наличие логики, не доказательство срабатывания на ГУ.
- В `JitMech.kt` запись `dalvik.vm.usejit`/`dalvik.vm.usejitprofiles` и `ctl.restart zygote` находится в явном click-chain, не в boot-пути. `setprop persist.dalvik.vm.usejit` в production `app/src/main` не найден; `LockMountScripts.kt` и ONNX Runtime 1.22.0 уже находятся в baseline-коммитах. TTL collision ownership также в этом ходе не менялась.
- В diff этого хода нет правок `/system/etc/prop.default`, remount или стартового перезапуска Zygote. `local.properties` не изменялся; токенов/секретов в код, отчёт или логи не добавлялось. Поведение JIT/TTL/lock-sound на ГУ не подтверждено.

### Проверки и приёмочный статус

| Проверка | Статус |
|---|---|
| Код версии 67/1.0.67 в рабочем дереве | Сделано; APK/build пока не подтверждены. |
| Статические проверки исходников и маршрутов | 12/12 пройдены; проверены status/dev-группы, dispatch HVAC действий, фильтр hidden filenames, backup path/gates/permissions и обработчики dev-кнопок. |
| `git diff --check` | Пройден. |
| JVM/JUnit regressions: `Iter67*Test` + `NoApplyButtonTest` | **70 passed** using Kotlin 2.2.0 embeddable from Gradle's local distribution, Java 11 and the repository's JVM harness. It is a selected source set; a temporary compile-only `org.json.JSONObject` stub was used because the legacy Android stub jar lacks Android's JSON API. Not a full Android-app compile or JSON-runtime test. |
| `./gradlew :app:assembleDebug` | Не собрана: Gradle 9.1 требует JVM 17+, в среде есть только Java 11. |
| Установка `adb install -r` той же подписью, без очистки данных | Не выполнена: `adb` отсутствует; подпись/совместимость и установка не проверены. |
| `sh6_pre/post`, device logs, JIT/HVAC/LockSound runtime-checks | Не выполнены; нельзя заявлять `LOCK_SOUND_STATE applied=ok`, `JIT_PROBE ok=true` или подтверждённое звучание. |

`fix/v2` остаётся на базовом `HEAD=0c146cee9f667e1919bb1b2de67c4f6aa0e99bd3`; текущая работа только в рабочем дереве, commit/push не выполнялись.
