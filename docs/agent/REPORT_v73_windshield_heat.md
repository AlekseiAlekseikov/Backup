# Отчёт: v73 — Task 3, readback обогрева лобового стекла

- **Дата:** 2026-10-22
- **Ветка:** `fix/v2`
- **Исходная база:** `74b71abefaa7b5d9e5ca12eecf79f43ccab9b819`
- **Коммит реализации:** `93fc9823b6329fefe54d44f8f3708eb9e6da9c01` (`Validate windshield heat QuickPanel readback`)
- **Статус ГУ:** не проверено на целевом устройстве; процедура проверки приведена ниже.

## Цель и границы задачи

У QuickPanel должен быть достоверный read-only статус обогрева лобового. В качестве источника состояния используются только глобальные `GLASS_HEAT_ENABLE` и `GLASS_HEAT_SCENE`; неизвестный, недоступный или конфликтующий readback не должен превращаться в сохранённый `ON`. `WINDSHIELD_HEAT` допускается наблюдать как диагностический кандидат, но не использовать для отображаемого состояния без подтверждения поведения GET на целевом ГУ.

SET-поведение обогрева, цифровые HVAC props, prefs и несвязанные функции в Task 3 не менялись. Проверка не должна специально отправлять SET-команды из VoiceApp.

## Реализация

### Readback и декодирование

| Свойство | ID | Area | Декодирование |
|---|---:|---:|---|
| `GLASS_HEAT_ENABLE` | `557884934` (`0x2140A606`) | `0` | `1 = ON`, `0 = OFF` |
| `GLASS_HEAT_SCENE` | `557884933` (`0x2140A605`) | `0` | `1 = ON`, `4 = OFF` |
| `WINDSHIELD_HEAT` | `270535680` (`0x10200C00`) | `117` | только `alias_probe`, не источник QuickPanel state |

- `VehiclePropertyHelper` добавляет typed INT32 readback с сырым значением, VHAL status, возвращённой area, runtime type, VHAL sample timestamp, временем чтения приложения и кодом ошибки. Существующие nullable getters для других потребителей сохранены.
- Перед использованием основного readback проверяются VHAL status через `vhalStatusIsAvailable` (в текущей интеграции доступны статусы `0` и `3`), совпадение запрошенной и возвращённой area, допустимый runtime type, положительный sample timestamp и корректный порядок времён (`readTimestampNanos >= sampleTimestampNanos`). Возраст вычисляется и диагностируется; максимальный age-cutoff не вводился без подтверждения freshness-семантики на ГУ.
- Для `enable` используются только raw `1/0`, для `scene` — `1/4`. Если оба пригодных источника противоречат друг другу, результат `unknown`; при одном пригодном источнике допускается его использование; при отсутствии пригодных источников также возвращается `unknown`. Невалидное новое чтение не сохраняет прежний `ON` как подтверждённый статус.
- GET `WINDSHIELD_HEAT` выполняется только для диагностического evidence: `alias_probe=read_only_non_authoritative`. Он не участвует в вычислении `decoded`.

### Контекст QuickPanel и диагностика

- QuickPanel передаёт контекст чтения `panel_open`, `poll` и `post_action`, включая видимость панели, session ID, номер poll, wall-clock и elapsed-realtime timestamps.
- Период poll — `1_500 ms`; post-action readback задерживается на `450 ms`. Диагностика выдаётся при изменении evidence/session, открытии панели, post-action событии и heartbeat примерно раз в `30 s`, а не на каждом одинаковом poll.
- Структурированная строка имеет префикс `HVAC_WINDSHIELD_READBACK` и содержит ID/area, runtime types, status, raw/decoded values, timestamps/age, причины отказа и evidence alias GET. В `MainActivity` она отправляется через `AppLog.i("QuickPanelHvac", ...)`.
- Префикс не включён в отдельный allowlist `LogKit.isDiagLine`; фактическое попадание/удобство извлечения строк из журналов на целевом ГУ не подтверждено. Для аппаратного прогона ниже указана адресная ADB-фильтрация по тегу `QuickPanelHvac`.

## Изменённые файлы реализации и тестов

1. `app/src/main/java/com/example/voiceapp3/MainActivity.kt`
2. `app/src/main/java/com/example/voiceapp3/car/HvacPanelStateReader.kt`
3. `app/src/main/java/com/example/voiceapp3/car/VehicleIntReadback.kt`
4. `app/src/main/java/com/example/voiceapp3/car/VehiclePropertyHelper.kt`
5. `app/src/main/java/com/example/voiceapp3/ui/QuickPanel.kt`
6. `app/src/test/java/com/example/voiceapp3/car/HvacPanelStateReaderTest.kt`
7. `app/src/test/java/com/example/voiceapp3/ui/QuickPanelHvacContractTest.kt`

## Проверки и ограничения

- **Изолированный JVM/JUnit harness: 21/21 PASS** — 16 тестов `HvacPanelStateReaderTest` и 5 `QuickPanelHvacContractTest`. Harness проверяет целевые reader/contract исходники со stubs для Android/Car API; это не полная Android-сборка и не аппаратный VHAL-тест.
- `git diff --check`: **PASS** перед коммитом реализации.
- **Android Gradle build/test/lint: NOT VERIFIED.** В текущем окружении Android SDK неполный; нет подтверждённой сборки APK из коммита Task 3.
- **Установка и тест на целевом ГУ: NOT VERIFIED.** Не получен фактический VHAL capture для `OFF/ON`, не проверены Park/движение и не подтверждено отображение/экспорт строк в пользовательских журналах.
- Наблюдение в reference APK или локальный JVM-тест сами по себе не доказывают, что GET семантически корректен на конкретном ГУ.

## Процедура проверки на ГУ и сбора логов

### Безопасность и сценарий

1. Использовать APK, собранный из коммита реализации выше; записать версию APK/сборки и версию ПО ГУ.
2. Работать только на стоящем автомобиле в безопасном месте, с `P`/стояночным тормозом. Не смотреть на экран и не взаимодействовать с приложением в движении.
3. Не отправлять SET-команды обогрева из VoiceApp ради теста. Если переключение безопасно и уместно, менять состояние только штатным OEM-контролем; иначе наблюдать текущее состояние без принудительного переключения.
4. По возможности держать зажигание и остальные условия постоянными. Для каждого состояния OEM `OFF`/`ON` открыть QuickPanel и оставить его открытым минимум на **35 секунд**; записать показание OEM и QuickPanel. Если выполняется обратный переход, сделать это только безопасным штатным способом.
5. Закрытие и повторное открытие QuickPanel на стоянке создаёт `panel_open`; оставить панель открытой не менее 35 секунд, чтобы увидеть heartbeat. Изменения OEM-контроля могут быть видны на периодических poll; специально вызывать `post_action` командой VoiceApp не нужно.

### ADB

Начать захват до теста с подключённого компьютера:

```sh
adb devices
adb logcat -v threadtime -s QuickPanelHvac:I > task3-windshield.log
```

После прогона остановить запись `Ctrl+C`. Буфер logcat очищать не нужно. В захвате искать `HVAC_WINDSHIELD_READBACK` и сохранять строки до/после каждого перехода.

Через UI можно открыть **Инструменты → Отладка HVAC / SystemUI → Журналы приложения и Android → «Журнал VoiceApp»**; он показывает путь и хвост последних 200 строк. Встроенная кнопка **«Последний logcat»** фильтрует `CENTRAL_*` и ограничена последними 120 строками, поэтому она может не показать тег `QuickPanelHvac`.

### Интерпретация

- Сопоставить `enable_id/area/status/raw/decoded`, `scene_id/area/status/raw/decoded`, timestamps, age и `reason` с состоянием OEM.
- `decoded=unknown` при невалидном status/area/type/timestamp, отсутствии значений или конфликте двух пригодных источников означает отсутствие подтверждённого readback, а не успешный OFF.
- Убедиться, что значение `alias_*` для `0x10200C00` не меняет `decoded` QuickPanel.
- В передаваемой выборке оставить только нужные строки диагностики и короткий контекст; не прикладывать VIN, регистрационный номер или полный несвязанный logcat.

## Итог приёмки

| Критерий | Статус | Основание / ограничение |
|---|---|---|
| Глобальные IDs и декодирование `enable 1/0`, `scene 1/4` | **PASS в коде/JVM** | Закреплено reader-тестами; поведение целевого VHAL не проверено |
| Area/status/type/timing gates | **PASS в коде/JVM** | Валидируется перед декодированием; age cutoff намеренно отсутствует |
| Unknown при invalid/conflicting readback без stale ON | **PASS в коде/JVM** | Reader и regression tests |
| Alias `WINDSHIELD_HEAT` не определяет UI state | **PASS в коде/JVM** | Только диагностический кандидат |
| Контекстные и ограниченные по частоте логи | **PASS в code/contract tests** | Устройство и пользовательский log export не проверены |
| Изменение SET-поведения | **НЕ МЕНЯЛОСЬ** | Изменения ограничены readback/диагностикой и QuickPanel snapshot |
| Android build / install / VHAL на ГУ | **NOT VERIFIED** | Требуются полноценный SDK, APK и безопасный аппаратный прогон |
