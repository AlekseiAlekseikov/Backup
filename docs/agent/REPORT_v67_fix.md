# Отчёт v67 — задержка сетевой диагностики `wlan0` и защита от дубликатов

Ветка `fix/v2`, версия не менялась: `versionCode=67`, `versionName=1.0.67`. Этот отчёт покрывает только стартовую read-only диагностику сети и не подтверждает выполнение остальных пунктов PROMPT_JIT_FIX_1.0.67.md.

## Коммиты

| Коммит | Изменение |
|---|---|
| `fc44ed1` | Перенос стартовой диагностики после запуска Wi-Fi watchdog; окно восстановления + 15 с на появление/ассоциацию `wlan0`. |
| `ad20b68` | Однократный admission gate для внешнего запроса диагностики и регрессия на дублирующие запросы. Внутренние ограниченные повторы одного runner сохранены. |

## Диагноз и правка

В предоставленном `/home/user/uploads/voiceapp3-04.12.2026.log` ранний снимок сообщает `Device "wlan0" does not exist` (строка 333). Позже интерфейс уже существует, но сначала в состоянии `DOWN` (строка 1608), затем `UP,LOWER_UP` (строка 1804); последующий итог содержит `ping_ip=ok/echo_received` и `ping_name=ok/echo_received` (строка 1906). Это исторические данные лога, а не проверка новой версии на устройстве.

- `app/src/main/java/com/example/voiceapp3/VoiceAssistantService.kt:269-280`: сначала запускается `JitWatchdogService`, затем запрашивается стартовая диагностика с combined delay.
- `app/src/main/java/com/example/voiceapp3/tools/JitNet.kt:20-22`: watchdog restore — 15 000 мс; дополнительное settling-окно — 15 000 мс; диагностика планируется через 30 000 мс от запроса после старта watchdog. Команды включения Wi-Fi в диагностику не добавлялись; сбор остаётся read-only.
- `app/src/main/java/com/example/voiceapp3/tools/JitNet.kt:117-140` и `app/src/main/java/com/example/voiceapp3/tools/JitNetCore.kt:565-584`: один внешний вызов на процесс допускается через `DiagRequestGate`; повторный до завершения сбора явно пропускается как `duplicate_request` и не создаёт второй runner. Лимитированные попытки принадлежат принятому runner и не отключены.

## Регрессии и проверки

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

## Ограничения и статус

- **Проверка на устройстве не выполнялась.** Не утверждается, что новая задержка подтвердила доступность `wlan0` на ГУ.
- Android Gradle build в этой работе не запускался; ранее он не стартовал в этой среде, поскольку Gradle 9.1 требует JVM 17+, а доступна JVM 11.
- Другие задачи из общего v67-промпта (меню, status-bar/HVAC, остальные JIT/звук/prefs пункты и т. п.) этим отчётом не заявляются как выполненные.
- Первые попытки обычного `git push origin fix/v2` были отклонены GitHub (`Authentication failed`); временные файлы авторизации удалены. После повторной авторизации обычный push прошёл: `9d62e43..bbb02e7 fix/v2 -> fix/v2`. `main` не затрагивалась, `--force` не применялся; секрет в репозиторий или отчёт не добавлялся.
