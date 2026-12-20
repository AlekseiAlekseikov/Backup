# Task 3 — корректный статус обогрева лобового стекла

## Отчёт

- **Дата:** 2026-10-22
- **Репозиторий / ветка:** `Backup` / `fix/v2`
- **База:** `d9b0cf47a99d5fecb38fc64e5fd568c38530c8de`
- **Коммит кода:** `fe0291031103f99e902a1df68d65e796bb3614f0` (`fix: correct windshield heat status lifecycle`)
- **Статус:** код и отчёт отправляются в `origin/fix/v2`.
- **Acceptance на целевом ГУ:** **NOT VERIFIED**. Владелец выбрал ручную проверку на машине; результаты и диагностические строки ожидаются.

## Цель

Не превращать возраст ON_CHANGE-сэмпла в неподтверждённый общий TTL статуса и не отображать отправленное пользователем действие как уже подтверждённое состояние. Фактический статус QuickPanel должен оставаться readback-backed во время долгого `ON`, конфликтов источников и переключения режимов автомобиля.

## Что изменено

1. Удалён общий 30-секундный cutoff HVAC-сэмплов. Возраст остаётся в диагностике; структурные проверки status, типа, area, положительных временных меток и порядка timestamp/read-time сохранены. На основании AOSP-семантики ON_CHANGE возраст сэмпла сам по себе не используется как универсальный срок годности UI-факта.
2. Статус лобового по-прежнему разрешается из глобальных `GLASS_HEAT_ENABLE` (`0x2140A606`) и `GLASS_HEAT_SCENE` (`0x2140A605`): одна валидная сторона может дать статус, два противоречащих валидных readback дают `unknown`. `WINDSHIELD_HEAT` (`0x10200C00`, area `117`) остаётся только diagnostic probe и не становится источником статуса.
3. QuickPanel хранит запрос лобового отдельно от VHAL readback. UI показывает pending-intent с фактическим readback; pending завершается на совпавшем readback, ошибке отправки либо тайм-ауте 10 секунд. Возврат callback JS/bridge логируется явно как **не** подтверждение VHAL.
4. Диагностика reader и события запроса (`INTENT`, `DISPATCH`, результат, исключение чтения) направлены через `AppLog.iAndVerbose` в основной и verbose tiers. Добавлен ограниченный pre-init буфер verbose-событий. Реальное создание файлов и их выгрузка на ГУ этим изменением не подтверждены.
5. Обновлены тесты политики возраста, конфликтов, дедупликации диагностики, pending-vs-readback и source contracts QuickPanel/AppLog.

## Изменённые файлы

- `app/src/main/java/com/example/voiceapp3/MainActivity.kt`
- `app/src/main/java/com/example/voiceapp3/car/HvacPanelStateReader.kt`
- `app/src/main/java/com/example/voiceapp3/tools/AppLog.kt`
- `app/src/main/java/com/example/voiceapp3/ui/QuickPanel.kt`
- `app/src/test/java/com/example/voiceapp3/car/HvacPanelStateReaderTest.kt`
- `app/src/test/java/com/example/voiceapp3/ui/QuickPanelHvacContractTest.kt`

## Проверки

### Изолированный JVM subset — PASS

Фактические `HvacPanelStateReader.kt`, `HvacPanelStateReaderTest.kt` и source-contract `QuickPanelHvacContractTest.kt` были скомпилированы Kotlin compiler 2.2.0 с target 11 и запущены JUnit 4.13.2. Для узкой JVM-проверки использовались временные stubs VHAL status/`Ex2Vehicle`/`VehiclePropertyHelper`; это не Android/AGP compile и не runtime QuickPanel.

Результат: **OK (24 tests)**.

Покрыты, среди прочего:

- ON и OFF со значительным возрастом sample не превращаются в unknown только из-за возраста;
- возрастной дрейф сам по себе не создаёт переход состояния или диагностический шум;
- валидные конфликтующие источники дают unknown;
- неизменившийся post-action readback не дублирует диагностическое событие, а изменение evidence логируется;
- pending-запрос отделён от подтверждённого состояния по source contract.

`git diff --check`: **PASS**.

### Полная сборка / устройство — NOT VERIFIED

Попытка целевого Gradle-теста:

```bash
./gradlew :app:testDebugUnitTest \
  --tests 'com.example.voiceapp3.car.HvacPanelStateReaderTest' \
  --tests 'com.example.voiceapp3.ui.QuickPanelHvacContractTest' \
  --no-daemon
```

остановилась до конфигурации проекта: Gradle 9.1 требует JVM 17+, а в окружении доступна Java 11. Кроме того, `local.properties` ссылается на отсутствующий `/Users/aleks/Library/Android/sdk`. Полный Android build и APK не собирались. Команда `adb` отсутствует, поэтому целевое ГУ и файловую доставку логов проверить не удалось.

## Acceptance summary

| Критерий | Результат | Граница доказательства |
|---|---|---|
| Возраст HVAC ON_CHANGE-сэмпла сам по себе не истекает через 30 секунд | **PASS** | Изолированные reader unit tests; поведение фактического VHAL ГУ не подтверждено |
| Проверка status/type/area/timestamp и конфликтов сохранена | **PASS** | Изолированные reader unit tests; property mappings/смысл `GLASS_HEAT_*` на целевой машине всё ещё требуют подтверждения |
| QuickPanel не выдаёт intent за confirmed readback | **PASS** по source contract; 10-секундный timeout реализован в коде; **NOT VERIFIED** для Android UI runtime | Полный Gradle/Android compile не состоялся |
| Reader/request diagnostics направлены в main + verbose sinks | **PASS** для source wiring; **NOT VERIFIED** для фактических файлов/экспорта | Требуется проверка на устройстве |
| Отображение в режимах Eco/Comfort/Sport и устойчивость `ON` >90 секунд | **NOT VERIFIED** | Требуется ручная проверка на целевом ГУ |

## Ручная аппаратная проверка, ожидаемая от владельца

Только на неподвижном автомобиле и без переключения режимов во время движения:

1. В каждом режиме, который безопасно доступен на стоянке, сравнить штатный статус обогрева и QuickPanel.
2. Проверить `OFF → ON`, оставить `ON` минимум на 90 секунд, затем проверить `OFF`.
3. При запросе через QuickPanel проверить pending-подпись; затем зафиксировать совпадение с readback либо отсутствие подтверждения/тайм-аут примерно через 10 секунд.
4. Записать режим и примерное время каждого этапа: HVAC-строки сами по себе drive mode не содержат.
5. Передать релевантные строки из файлов основного tier `voiceapp3-*` и verbose tier `voiceapp3-verbose-*` из `getExternalFilesDir(null)/logs` (либо фактического внутреннего fallback). Нужные маркеры: `HVAC_WINDSHIELD_READBACK`, `HVAC_WINDSHIELD_INTENT`, `HVAC_WINDSHIELD_DISPATCH`, `HVAC_WINDSHIELD_ACTION_RESULT`, `HVAC_WINDSHIELD_SNAPSHOT_FAILURE`.

Не прикладывать VIN и посторонние системные логи. До получения этих результатов утверждать аппаратную приёмку или успешный end-to-end экспорт диагностики нельзя.
