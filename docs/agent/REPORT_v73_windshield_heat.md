# Отчёт: статус обогрева лобового стекла

- **Дата:** 2026-10-22
- **Ветка:** `fix/v2`
- **База изменений:** `7a8bd7edc4775dea5b0d8d4e16b96708ffa8e93c` (на момент начала работы локальная ветка и `origin/fix/v2` совпадали)
- **Эталон v69:** `20ebfb6d66bb72c0a752825e9f98d06ec8851658` (`versionName=1.0.69`; Git-тег для v69 не найден)

## Подтверждение поведения v69

В эталонном `app/src/main/java/com/example/voiceapp3/car/HvacPanelStateReader.kt`:

- `readGlobalGlassHeatFlag()` в строках 158–166 декодирует `GLASS_HEAT_ENABLE` как `1 = on`, `0 = off`, а `GLASS_HEAT_SCENE` как `1 = on`, `4 = off`. При конфликте двух валидных global-readback источников результат `null`; иначе используется единственный валидный источник.
- `app/src/main/java/com/example/voiceapp3/ui/QuickPanel.kt` очищает HVAC-снимок при скрытии панели (строки 132–140 эталонного файла) и после ошибки чтения возвращается к пустому снимку (строки 166–173). Статус UI поэтому не сохраняется как подтверждённый факт после скрытия/сбоя.

**Ограничение по неподтверждённому alias:** v69 также настраивал `WINDSHIELD_HEAT (0x10200C00)` и читал его напрямую (`HvacPanelStateReader.kt`, строки 64–80 и 112–120 эталона). Код v69 сам по себе не доказывает, что GET валиден на данном ГУ. Поэтому alias намеренно не восстановлен: статус берётся только из подтверждённых `GLASS_HEAT_ENABLE (0x2140A606)` и `GLASS_HEAT_SCENE (0x2140A605)`, как требуют актуальные ограничения задачи.

## Что изменено

- `HvacPanelStateReader.kt`: удалены сохранение последнего подтверждённого статуса и stale-состояние. Конфликт, отсутствие, невалидное значение или unreadable readback не превращаются в `on`/`off`; single-source разрешён, как в v69.
- `VehiclePropertyHelper.kt`: добавлен отдельный read-only typed readback для двух global-флагов. Он проверяет VHAL status через общий `vhalStatusIsAvailable`, сохраняет VHAL timestamp и время чтения. Существующие nullable getters для остальных потребителей не менялись.
- `QuickPanel.kt`: hide и ошибка чтения сбрасывают снимок; лобовое показывается как «нет данных» до нового подтверждённого readback. HVAC-команды и цифровые props не менялись; новых SET-вызовов нет.
- `MainActivity.kt`: подключена структурированная диагностика при изменении данных/ошибки. Строка содержит source, ID и area, raw/decoded values, VHAL/read timestamps, age и unknown reason; текст исключения/персональные данные не записываются. Одинаковое состояние не логируется на каждом poll.
- Тесты обновлены для mappings, conflict, single-source, missing/unreadable, отсутствия stale-retention, перехода raw `1/1 → 0/4`, alias exclusion и диагностического формата/дедупликации.

## Изменённые файлы

1. `app/src/main/java/com/example/voiceapp3/MainActivity.kt`
2. `app/src/main/java/com/example/voiceapp3/car/HvacPanelStateReader.kt`
3. `app/src/main/java/com/example/voiceapp3/car/VehiclePropertyHelper.kt`
4. `app/src/main/java/com/example/voiceapp3/ui/QuickPanel.kt`
5. `app/src/test/java/com/example/voiceapp3/car/HvacPanelStateReaderTest.kt`
6. `app/src/test/java/com/example/voiceapp3/ui/QuickPanelHvacContractTest.kt`

Цифровые HVAC props, prefs, backups и несвязанные климатические контролы не менялись.

## Проверки

- Фокусный прямой JVM/JUnit прогон: **15/15 PASS**. Компилировались реальные `Ex2Vehicle.kt`, `VehiclePropertyHelper.kt`, `HvacPanelStateReader.kt` и тесты; для Android/Car API использовались временные compile-time stubs, а не устройство. QuickPanel hide/read-failure дополнительно покрыты source-contract тестом.
- `git diff --check`: **PASS**.
- `./gradlew :app:testDebugUnitTest`: Gradle остановился до выполнения задач, поскольку Gradle 9.1 требует JDK 17+, а окружение использует JDK 11. Полный Android test/build/lint поэтому не подтверждён.
- VHAL-снимок с `ENABLE=0`, `SCENE=4` подтверждает только состояние off в этом снимке. Отдельный unit-тест проверяет декодирование наблюдавшихся значений `1/1 → 0/4`, но не является доказательством, что такой переход реально выполняется автомобилем.

## Приёмка

| Критерий | Статус | Комментарий |
|---|---|---|
| Найден фактический v69 source и зафиксирован SHA | **PASS** | `20ebfb6d66bb72c0a752825e9f98d06ec8851658`; конкретные файлы/строки указаны выше |
| Подтверждённые global mappings, conflict и single-source | **PASS** | Закреплено тестами |
| Unknown при missing/unreadable и отсутствие stale-подмены | **PASS** | Reader и QuickPanel очищают статус; тесты проверяют отсутствие удержания |
| `WINDSHIELD_HEAT (0x10200C00)` не используется как readback | **PASS** | GET-контракт не подтверждён, alias оставлен вне status reader |
| Диагностика change/error-based с source, ID, raw/decoded, timestamp/age и причиной | **PASS** | Формат и отсутствие повторных timestamp-only строк проверены тестом |
| HVAC SET/цифровые props и несвязанные prefs/функции не менялись | **PASS** | Изменения read-only и ограничены статусом/диагностикой |
| Реальный park-to-motion переход на head unit | **NOT VERIFIED** | Доступный снимок переход не устанавливает; тест моделирует только значения |
| Полный Android Gradle test/build/lint | **NOT VERIFIED** | Gradle не дошёл до задач из-за JDK 11; нужен JDK 17+ и доступный Android SDK |
| Установка/проверка на ГУ | **NOT VERIFIED** | Не выполнялась |

**Итог:** восстановлена подтверждённая v69-семантика статуса по global glass-heat readbacks и сбросу stale display. Неподтверждённый прямой GET alias намеренно исключён. Реальное поведение при движении и Android-сборка остаются непроверенными.