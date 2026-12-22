# Task 4 — TTL: безопасное применение и verified jump/readback

## Отчёт

**Дата:** 2026-10-22
**Репозиторий / ветка:** `Backup` / `fix/v2`
**Кодовый коммит:** `9863498f235f07233b600a7ea5787f7b9e829204` (`fix: harden TTL ownership and verified readback`)
**Статус:** source/test этап Task 4 закоммичен и запушен; этот отчёт добавляется отдельным follow-up commit. Полный Android build, файловая AppLog-проверка и аппаратная TTL-проверка остаются **NOT VERIFIED**.

## Source identity и границы

- Кодовый коммит `9863498f235f07233b600a7ea5787f7b9e829204` был подтверждён как `origin/fix/v2` до подготовки этого отчёта.
- `app/build.gradle.kts` по-прежнему задаёт `versionCode=73`, `versionName=1.0.73`; `app/buildinfo.properties` содержит `SOURCE_SHA=00328dd632f969b67b48a66bf3307dbce894c019`. Эти значения не идентифицируют новый кодовый коммит как собранную v74 APK. APK не собирался и не устанавливался.
- Обязательный read-only EX2ToolsIV reference: `/home/user/ex2toolsiv_task4_reference`, проверенный commit `73a4bacfae6f607b791b5bdcdb0c2a58b5456b57`; в ходе аудита изучался `Ttl65.java`. Reference не является доказательством target-device поведения.
- Ранее приложенный TTL log без build marker и script traces не подтверждает результат этого коммита или текущий owner/readback state на ГУ.

## Что изменено

1. `TtlScript` применяет rule в token-derived owner chain и помеченный jump в `mangle/POSTROUTING` только с валидным ожидаемым uplink. Uplink валидируется до использования; недопустимое значение не приводит к table mutation.
2. Владение не выводится из одного имени цепи или похожего тела. Используются exact comment marker и, для unmarked legacy rule, family-specific durable creation evidence с readback. Пустая legacy chain не переиспользуется только на основании оставшегося creation marker.
3. Cleanup сначала читает references по всей mangle-таблице. Чужой/unmarked/goto/неожиданный reference, read failure или недоказанное состояние блокируют удаление. Удаляются только точный marked jump и точное TTL/HL rule через отдельные argv; chain-wide flush/delete не применяется.
4. Duplicate own rules/jumps нормализуются, затем проверяются по readback. `rc=0` сам по себе не означает применение: mismatch и partial family запускают ownership-gated rollback.
5. Финальная проверка формирует структурированные IPv4 и IPv6 snapshots с owner state, counts/signatures, expected jump и references. `SCOPED_OK` требует подтверждения обоих поддерживаемых семейств; неизвестное чтение не выдаётся за отсутствие правила. Wire TTL явно остаётся `not_measured`.
6. Тестовый fake iptables уточнён для comment-help probe, canonical quoted-comment deletion, `-w/-t` options, readback и `rc=0` без изменения состояния.

## Изменённые кодовые файлы

В кодовом коммите `9863498f235f07233b600a7ea5787f7b9e829204`:

- `app/src/main/java/com/example/voiceapp3/tools/TtlScript.kt`
- `app/src/test/java/com/example/voiceapp3/tools/Iter50Stand.kt`
- `app/src/test/java/com/example/voiceapp3/tools/Iter50TtlArgvTest.kt`
- `app/src/test/java/com/example/voiceapp3/tools/Iter63TtlGenStateTest.kt`
- `app/src/test/java/com/example/voiceapp3/tools/Iter63TtlGuardCoverageTest.kt`
- `app/src/test/java/com/example/voiceapp3/tools/TtlOwnershipReadbackRegressionTest.kt`
- `app/src/test/java/com/example/voiceapp3/tools/TtlScriptTest.kt`
- `TASK4_HANDOFF.md`

## Тесты и проверки

### Android-free TTL subset — PASS

Команда, выполненная из `/home/user/voiceapp3_task4_push_checkout`:

```sh
JAVA_HOME=/tmp/temurin17 PATH=/tmp/temurin17/bin:$PATH ./gradlew -p /tmp/ttl-mini-gradle test --no-daemon --console=plain
```

Перед запуском в `/tmp/ttl-mini-gradle` были скопированы актуальные `TtlScript.kt`, `TtlVerify.kt`, `TtlGenDiag.kt` и выбранные TTL tests. Результат: **BUILD SUCCESSFUL; 45 tests, 0 failures, 0 errors, 0 skipped** (5 XML suites).

Покрытие включает quoted/foreign/goto references, empty legacy chain, duplicate rule+jump, missing jump repair, invalid uplink, generation superseded, restart/idempotence, `rc=0` при несовпавшем readback и partial IPv6 rollback.

`git show --check --oneline HEAD`: **PASS**. Исполняемый generated script не содержит `iptables -F/-X`; соответствующие guard/no-chain-wide-mutation tests прошли.

### Полный Android модуль, AppLog files и устройство — NOT VERIFIED

- Полный `:app:testDebugUnitTest`/APK build не запускался: `ANDROID_HOME` и `ANDROID_SDK_ROOT` не заданы; `local.properties` ссылается на отсутствующий `/Users/aleks/Library/Android/sdk`; `/home/user/android-sdk` содержит только `licenses` и `platform-tools`, без Android platforms/build-tools.
- `NetworkTtl.kt` этим коммитом не изменялся. Встроенные TTL trace parsing/AppLog вызовы не проверялись end-to-end до `voiceapp3.log` и `voiceapp3-verbose.log`, включая rotation/export; logging acceptance — **NOT VERIFIED**.
- На ГУ не проверялись реальные iptables/ip6tables, uplink route, `TTL`/`HL` kernel targets или значения TTL в пакетах. `wire_v4=not_measured`; device acceptance — **NOT VERIFIED**.

## Acceptance summary

| Критерий | Статус | Основание / ограничение |
|---|---|---|
| Own marked rule + expected-uplink POSTROUTING jump, idempotence, duplicate repair | **PASS** | Generated-script tests; readback-verified fake tables |
| Не трогать foreign/unproven rules; fail-closed при неизвестном readback | **PASS** | Foreign/goto/quoted/legacy ownership regressions |
| Отсутствие `iptables -F/-X` и проверка generation guards | **PASS** | Production generated-script coverage tests |
| `rc=0` mismatch и partial-family rollback | **PASS** | Специальные fake-iptables regressions |
| IPv4/IPv6 final readback | **PASS** для source/test | Аппаратный readback не выполнялся |
| Полный Android build и source marker v74 | **NOT VERIFIED** | Текущие build markers остаются 73 / старый `SOURCE_SHA`; Android SDK отсутствует |
| AppLog до файлов/rotation/export | **NOT VERIFIED** | End-to-end файловая проверка не выполнялась |
| Реальный packet TTL / target device | **NOT VERIFIED** | `wire_v4=not_measured` |

APK install, изменение данных, release и аппаратные операции не выполнялись.
