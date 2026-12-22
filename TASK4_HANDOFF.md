# Task 4 continuation handoff — TTL

## Активная задача и требования

Точный заголовок из актуального v74 prompt: **«Task 4 — TTL: безопасное применение и verified jump/readback»**.

Scope — только TTL. Без `iptables -F/-X`, без adoption по имени, без удаления чужих/неподтверждённых правил. Применение считается успешным только после достоверного final IPv4/IPv6 readback; device/wire acceptance отдельно.

## Checkout / Git

- Checkout: `/home/user/voiceapp3_task4_push_checkout`; `.git` присутствует.
- Branch: `fix/v2`.
- Base `HEAD`: `2d8afad8b6d412c5a652676e92083bc63f997ae3` (`docs: report Task 3 windshield heat status`).
- `origin`: `https://github.com/AlekseiAlekseikov/Backup.git`.
- После `git fetch --no-tags origin fix/v2`: local HEAD и `origin/fix/v2` совпали на `2d8afad8b6d412c5a652676e92083bc63f997ae3`; `git rev-list --left-right --count HEAD...origin/fix/v2` вернул `0 0`.
- Снимок handoff: 2026-10-22, до commit/push; на этот момент commit/push не выполнялись и изменения не staged.
- В checkout уже есть `AGENT_HANDOFF.md`, но он относится к Task 5 (CarPlay); он прочитан и оставлен без изменений. Этот Task4-specific handoff создан отдельно, чтобы не переписывать чужую задачу.

## Текущий diff — подтверждённые Task 4-файлы

1. `app/src/main/java/com/example/voiceapp3/tools/TtlScript.kt` — безопасная identity/readback, точные marked rule/jump удаления, family-specific ownership marker, partial rollback и финальный snapshot; добавлена защита исторической пустой цепи.
2. `app/src/test/java/com/example/voiceapp3/tools/Iter50Stand.kt` — fake iptables поддерживает read-only comment-help probe, canonicalized quoted comment deletion и rc=0 без изменения таблицы; raw shell comments корректны для `/bin/sh`.
3. `app/src/test/java/com/example/voiceapp3/tools/Iter50TtlArgvTest.kt` — marked jump argv и отказ менять чужие/сложные references.
4. `app/src/test/java/com/example/voiceapp3/tools/Iter63TtlGenStateTest.kt` — fake iptables распознаёт `-w/-t` перед operation, имитирует chain readback и задаёт writable `VAPP_TTL_STATE`.
5. `app/src/test/java/com/example/voiceapp3/tools/Iter63TtlGuardCoverageTest.kt` — generation guards в deletion helpers и запрет chain-wide flush/delete.
6. `app/src/test/java/com/example/voiceapp3/tools/TtlOwnershipReadbackRegressionTest.kt` — duplicate/foreign/invalid-uplink/partial-family/rc=0 mismatch/idempotence/readback regressions.
7. `app/src/test/java/com/example/voiceapp3/tools/TtlScriptTest.kt` — argv-safe owned jump deletion, no dynamic eval/chain-wide operations, final readback expectations.
8. `TASK4_HANDOFF.md` — этот checkpoint.

Последняя проверка до добавления handoff: `git diff --check` прошёл. Рабочая ветка была чиста относительно `origin/fix/v2`, кроме перечисленных семи Task4-файлов; точный staged/status/diff после добавления handoff перепроверить до commit.

## Проверки, выполненные реально

Команда (из `/home/user/voiceapp3_task4_push_checkout`):

```sh
JAVA_HOME=/tmp/temurin17 PATH=/tmp/temurin17/bin:$PATH ./gradlew -p /tmp/ttl-mini-gradle test --no-daemon --console=plain
```

В `/tmp/ttl-mini-gradle` перед прогоном были скопированы текущие TTL-источники (`TtlScript.kt`, `TtlVerify.kt`, `TtlGenDiag.kt`) и выбранные TTL-тесты. Итог последнего прогона: **BUILD SUCCESSFUL; 45 tests, 0 failures**. Это Android-free subset, не полный Android app build.

Проверки безопасности:

- Сканирование исполняемых строк `TtlScript.kt` на chain-wide `iptables -F/-X`: совпадений нет. `Iter63TtlGuardCoverageTest.deletionHelpersAreGuardedAndNoChainWideMutationExists` и `TtlScriptTest.ownedJumpDeletionUsesValidatedArgumentsWithoutDynamicEval` прошли на generated production script.
- `drop_family` читает все references и при read-failure/чужой, goto, unmarked или иной неподтверждённой ссылке не удаляет цепь/правило. `del_owned_jump` разбирает exact marker + безопасный interface и делает точный argv `-D`; `del_owned_rule` повторно проверяет ownership и удаляет только точную TTL/HL спецификацию.
- Final readback — полный `iptables -S` и, если поддержан, `ip6tables -S`; `VERIFY_V4/V6=OK` требует одного owned rule, одного exact expected-uplink jump и отсутствия других references. `SCOPED_OK` требует оба семейства; rc=0/readback mismatch и partial IPv6 регрессии прошли.
- Прошли тесты на чужие/quoted/goto references, empty legacy chain, duplicate rules+jumps, invalid uplink, missing jumps, restart/idempotence, generation superseded, rc=0 mismatch и partial-family rollback.
- Системный Android SDK для полного app test отсутствует: `local.properties` указывает на отсутствующий `/Users/aleks/Library/Android/sdk`; `/home/user/android-sdk` содержит только `licenses` и `platform-tools`, без платформы. Полный Android Gradle test/build не заявлять как PASS.

## Ограничения

- Устройство не доступно; реальные `iptables`, IPv4/IPv6 packet TTL и wire behavior не проверены (`wire_v4=not_measured`).
- Встроенный AppLog routing/rotation для Task 4 в этом шаге заново не проверялся; `NetworkTtl.kt` не изменялся. Это `NOT VERIFIED`, не выдавать за PASS.

## Точный следующий шаг

1. Перепроверить `git status`, полный `git diff`, `git diff --check` и staged diff.
2. Stage только семь перечисленных Task4 source/test-файлов и `TASK4_HANDOFF.md`; подтвердить отсутствие посторонних файлов.
3. Создать один commit из этих файлов и выполнить обычный fast-forward `git push origin HEAD:refs/heads/fix/v2` (никакого force).
4. После push проверить `git ls-remote origin refs/heads/fix/v2` и подтвердить, что удалённый HEAD равен SHA нового commit. Если remote изменился, возник конфликт/посторонний diff или push невозможен — ничего не переписывать и сообщить точную причину.
