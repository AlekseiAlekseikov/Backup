package com.example.voiceapp3.tools

/**
 * Shell-скрипт TTL/HL — iter49 §5: **доказанное владение, а не совпадение подстроки**.
 *
 * Что было не так к iter48 (подтверждено кодом `46c30cf` и аудитом):
 *  1. переходы искались `grep -- "-j VAPP_TTL"`: эта подстрока совпадает и с `-j VAPP_TTL_OTHER`,
 *     поэтому `-D`/chain-wide operations могли затронуть ЧУЖУЮ цепочку с похожим именем;
 *  2. само имя `VAPP_TTL` считалось доказательством: существующая ОДНОИМЁННАЯ чужая цепочка
 *     молча очищалась chain-wide delete, а затем удалялась;
 *  3. `iptables -S` вызывался с `2>/dev/null`, пустой результат превращался в ноль: отказ
 *     чтения (нет бинарника, permission, xtables lock) выглядел как «правил нет», и OFF
 *     заявлялся подтверждённым;
 *  4. проверка ON опиралась на «счётчик ≥ 1» и «первый найденный переход», без проверки точной
 *     спецификации и дубликатов.
 *
 * Как сделано теперь:
 *  • владение = exact comment marker в одном ожидаемом TTL/HL rule либо per-family device
 *    creation marker для unmarked legacy rule; создание пустой цепи дополнительно требует
 *    положительного `-S` readback. Имя и совпадающее тело по отдельности не являются proof;
 *  • каждый app jump получает тот же exact marker, точный `-o <uplink>` и target; итоговый
 *    успех требует одного rule, одного matching jump и отсутствия иных references;
 *  • цепочка с другим содержимым — `collision`: НЕ чистим, НЕ удаляем, НЕ дополняем; семья
 *    пропускается с диагностикой (fail-safe: лучше не применить TTL, чем сломать чужое);
 *  • пустая цепочка с нашим именем — `empty` и `action=keep`, если происхождение не доказано;
 *    единственное исключение — точный durable-маркер создания этой цепи ИМЕННО для этого
 *    семейства (`chain`, `gen`, `v4=created`/`v6=created`) и существующая цепь. Тогда это
 *    `empty_owned`: при ON цепь переиспользуется после проверки всех ссылок, при OFF остаётся
 *    пустой и без references; пустая цепь без такого маркера остаётся неизменной;
 *  • чтение различается: `READ=ok|failed`. При `failed` состояние НЕ называется `absent`, OFF
 *    получает `result=UNKNOWN`, а не «OK»;
 *  • ON подтверждается только по одному согласованному final `iptables -S` snapshot на семью:
 *    ровно одно доказанное rule, один точный marked jump на ожидаемый uplink и никаких иных
 *    references; дубликаты или partial readback не дают applied=true;
 *  • чужие правила (`ttl-set`/`hl-set` вне нашей цепочки) не удаляются никогда, только
 *    перечисляются (`TTL_FOREIGN`, `TTL_LEGACY … action=keep reason=ownership_unproven`);
 *  • IPv6: если `ip6tables` недоступен, это `v6=unsupported`, а не «OK» и не «провал».
 *
 * Чего скрипт НЕ делает и не заявляет:
 *  • TTL на проводе не измеряется (`wire=not_measured`): правило — не измерение пакетов;
 *  • Wi-Fi/CarPlay не переключаются, глобальное правило не ставится;
 *  • неизвестная цепочка/чужой источник не присваиваются даже при совпадении значения 65.
 */
internal object TtlScript {
    private const val D = "$"

    /**
     * Имя цепи ПО УМОЛЧАНИЮ. Production подставляет своё уникальное имя установки
     * ([TtlOwnership.chainFor]); перегрузка со значением по умолчанию нужна тестам и
     * совместимости.
     */
    internal const val OUR_CHAIN = "VAPP_TTL"

    /** Историческое имя цепи до iter54: только для отчёта, никогда не изменяется. */
    internal const val LEGACY_CHAIN = "VAPP_TTL"

    /** Ожидаемое содержимое нашей цепочки (тело правила после `-A <OUR> `). */
    internal const val RULE_V4 = "-j TTL --ttl-set 65"
    internal const val RULE_V6 = "-j HL --hl-set 65"

    fun build(
        enable: Boolean,
        gen: String = "default",
        ownChain: String = OUR_CHAIN,
        legacyChain: String = LEGACY_CHAIN,
        /**
         * iter54 §6.1: реестр собственной идентичности unknown ⇒ таблица НЕ изменяется вообще
         * (ни ON, ни OFF). Это не «выключение функции навсегда»: причина и путь восстановления
         * видны в отчёте, а выбор владельца остаётся сохранённым.
         */
        registryUnknown: Boolean = false,
        /**
         * iter61 §4.1 — ОГРАЖДЕНИЕ СТАРОЙ ПОПЫТКИ ПОКОЛЕНИЕМ.
         *
         * Отсутствие файлов на устройстве НЕ доказывает, что отправленный ранее shell не начнёт
         * исполняться позже. Поэтому вместо «доказанного NotSent по пустому readback» вводится
         * механизм, который делает ПОЗДНЮЮ попытку безвредной: каждая попытка несёт свой номер
         * поколения, а в начале payload читает durable-файл поколения на устройстве и отказывается
         * что-либо менять, если поколение уже сменилось (`exit 90`, код `superseded`).
         *
         * Так «старая попытка» перестаёт быть неопределённостью: её исход больше не влияет на
         * таблицу, и можно безопасно продолжать к последнему выбору владельца — без вечной
         * блокировки и без ложного утверждения «не отправлено».
         *
         * [guardGen] — номер поколения этой попытки; [genFile] — путь durable-файла на устройстве.
         * Пустые значения выключают ограждение (совместимость со старыми вызовами).
         */
        guardGen: String = "",
        genFile: String = ""
    ): String {
        val enableBit = if (registryUnknown) "2" else if (enable) "1" else "0"
        // `gen` — токен УСТАНОВКИ (не константа): он делает владение проверяемым настолько,
        // насколько это возможно для iptables — метка в самом правиле. Имя цепи тоже уникально
        // для установки, поэтому «одноимённая чужая цепь» перестаёт быть неразрешимой коллизией.
        val safeGen = gen.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(32)
            .ifEmpty { "default" }
        // Имя цепи iptables ограничено 28 символами: гарантируем это здесь.
        val safeChain = ownChain.filter { it.isLetterOrDigit() || it == '_' }.take(28)
            .ifEmpty { OUR_CHAIN }
        val safeLegacy = legacyChain.filter { it.isLetterOrDigit() || it == '_' }.take(28)
            .ifEmpty { LEGACY_CHAIN }
        val safeGuard = guardGen.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(32)
        val safeGenFile = genFile.filter { it.isLetterOrDigit() || it == '/' || it == '_' || it == '.' || it == '-' }
        // Ограждение выключено (старый вызов без поколения): `_gen_ok` обязан существовать —
        // вызовы перед мутациями стоят в скрипте ВСЕГДА. Иначе `_gen_ok: not found` и rc 90 на
        // каждом шаге, то есть TTL перестаёт работать не из-за смены поколения, а из-за
        // отсутствующей функции (дефект, найденный прогоном Iter50TtlArgvTest).
        val guard = if (safeGuard.isEmpty() || safeGenFile.isEmpty()) """
# ---------- iter62 §A2: ограждение поколением не запрошено ----------
# Скрипт собран без guardGen/genFile (совместимость со старыми вызовами). Проверки
# `_gen_ok || exit 90` перед мутациями остаются, но ничего не запрещают.
_gen_ok() { return 0; }
_gen_ok
""" else """
# ---------- iter62 §A2: ОГРАЖДЕНИЕ ПОКОЛЕНИЕМ ----------
# Дефекты iter61, воспроизведённые аудитом:
#  1) проверка стояла ОДИН раз в заголовке ⇒ успевший скрипт применял правила после нового
#     (новый OFF → поздний ON ⇒ итог ON при желании OFF);
#  2) отсутствие файла поколения считалось «другим поколением» ⇒ на обновлённом устройстве TTL
#     не включался ВООБЩЕ (rc 90).
# Теперь: `gen_ok` вызывается ПЕРЕД КАЖДОЙ мутацией таблицы, а отсутствие файла — это
# «ещё не инициализировано», не приговор: первый скрипт сам публикует своё поколение с readback.
TTL_SLOT_GEN='${safeGuard}'
TTL_SLOT_FILE='${safeGenFile}'
# iter63 §P1-2 — ТРИ РАЗНЫХ СЛУЧАЯ ВМЕСТО ДВУХ.
#
# Дефект iter62: различались только «файла нет» и «значение не совпало». Если файл остался от
# прежней версии/копии, от чужой прошивки или не читается (нет прав, каталог вместо файла), скрипт
# уходил в вечный `exit 90` БЕЗ объяснения, и TTL молча не работал.
#
# Теперь:
#   1) файла нет      → публикуем своё поколение с readback (`VAPP_TTL_GEN_INIT`);
#   2) файл наш       → значение совпало (`VAPP_TTL_GEN_OK`);
#   3) файл есть, но НЕ читается или содержит не наше значение → это «чужой/нечитаемый»:
#      восстанавливаем своим поколением с readback (`VAPP_TTL_GEN_ADOPT`) и продолжаем.
#      Такой файл не является доказательством чужого исполнения: доказательство — это собственная
#      запись с readback, а не отсутствие прав на чтение.
# Во всех трёх случаях в отчёт идёт ПУТЬ файла и прочитанное значение.
_gen_owner_check() {
  _g_path=${D}TTL_SLOT_FILE
  _g_cur=
  if [ -r "${D}_g_path" ]; then
    _g_cur=${D}(cat "${D}_g_path" 2>/dev/null)
  fi
  if [ -e "${D}_g_path" ] && [ ! -f "${D}_g_path" ]; then
    _g_cur="<not_a_file>"
  fi
  if [ ! -e "${D}_g_path" ]; then
    printf '%s' "${D}TTL_SLOT_GEN" > "${D}_g_path" 2>/dev/null
    _g_rb=${D}(cat "${D}_g_path" 2>/dev/null)
    echo "VAPP_TTL_GEN_INIT gen=${D}TTL_SLOT_GEN file=${D}_g_path readback=${D}{_g_rb:-none}"
    [ "${D}_g_rb" = "${D}TTL_SLOT_GEN" ] && return 0
    echo "VAPP_TTL_GEN_UNWRITABLE file=${D}_g_path readback=${D}{_g_rb:-none} action=refuse"
    exit 90
  fi
  if [ "${D}_g_cur" = "${D}TTL_SLOT_GEN" ]; then
    echo "VAPP_TTL_GEN_OK gen=${D}TTL_SLOT_GEN file=${D}_g_path"
    return 0
  fi
  if [ -z "${D}_g_cur" ] || [ ! -r "${D}_g_path" ] || [ "${D}_g_cur" = "<not_a_file>" ]; then
    printf '%s' "${D}TTL_SLOT_GEN" > "${D}_g_path" 2>/dev/null
    _g_rb=${D}(cat "${D}_g_path" 2>/dev/null)
    echo "VAPP_TTL_GEN_ADOPT gen=${D}TTL_SLOT_GEN file=${D}_g_path was=${D}{_g_cur:-unreadable} readback=${D}{_g_rb:-none}"
    [ "${D}_g_rb" = "${D}TTL_SLOT_GEN" ] && return 0
    echo "VAPP_TTL_GEN_UNWRITABLE file=${D}_g_path readback=${D}{_g_rb:-none} action=refuse"
    exit 90
  fi
  echo "VAPP_TTL_SUPERSEDED gen=${D}TTL_SLOT_GEN file=${D}_g_path cur=${D}_g_cur"
  exit 90
}
_gen_ok() {
  _gen_owner_check
}
_gen_ok
"""
        return """
set +e""" + guard + "\n" + """ENABLE=@ENABLE_VALUE@
REGISTRY_UNKNOWN=@REGISTRY_UNKNOWN@
OUR=@OUR_CHAIN@
# Историческое имя цепи (только для отчёта; никогда не изменяется). iter54 §6.1.
LEGACY=@LEGACY_CHAIN@
# Метка владения: поколение операции приходит из production (стабильно в пределах применения).
OWN_GEN=@OWN_GEN@
APPLY_GEN=@APPLY_GEN@
RULE4='@RULE_V4@'
RULE6='@RULE_V6@'
echo '=== TTL_SCRIPT start enable='${D}ENABLE' chain='${D}OUR' ==='

# ---------- диагностика (read-only) ----------
LINK=${D}(ip link 2>/dev/null)
ADDR=${D}(ip -br addr 2>/dev/null)
ROUTE_GET=${D}(ip route get 1.1.1.1 2>/dev/null)
ROUTE_DEF=${D}(ip route show default 2>/dev/null | head -1)
IFACES=${D}(echo "${D}LINK" | sed -n 's/^[0-9][0-9]*: \([A-Za-z0-9_.@-]*\):.*/\1/p' | sed 's/@.*//' | grep -v '^lo${D}' | tr '\n' ',' | sed 's/,${D}//')
CARPLAY=${D}(echo "${D}IFACES" | tr ',' '\n' | grep -E '^(rndis|ncm|usb|p2p|ap0)' | tr '\n' ',' | sed 's/,${D}//')
UPLINK=${D}(echo "${D}ROUTE_GET" | awk '{for(i=1;i<=NF;i++) if(${D}i=="dev") {print ${D}(i+1); exit}}')
[ -z "${D}UPLINK" ] && UPLINK=${D}(echo "${D}ROUTE_DEF" | awk '{for(i=1;i<=NF;i++) if(${D}i=="dev") {print ${D}(i+1); exit}}')
# CarPlay/групповой p2p никогда не uplink: правило на него ставить запрещено.
case "${D}UPLINK" in
  p2p*|rndis*|ncm*|usb*|ap0*) echo "TTL_UPLINK_REJECT uplink=${D}UPLINK reason=carplay_iface"; UPLINK="" ;;
esac
if [ -n "${D}UPLINK" ]; then
  case "${D}UPLINK" in
    *[!A-Za-z0-9_.:@-]*) echo "TTL_UPLINK_REJECT reason=invalid_iface"; UPLINK="" ;;
  esac
  if [ "${D}{#UPLINK}" -gt 32 ] 2>/dev/null; then
    echo "TTL_UPLINK_REJECT reason=invalid_iface_length"
    UPLINK=""
  fi
fi
SRC_IP=${D}(echo "${D}ROUTE_GET" | awk '{for(i=1;i<=NF;i++) if(${D}i=="src") {print ${D}(i+1); exit}}')
V6_SUPPORTED=0
command -v ip6tables >/dev/null 2>&1 && V6_SUPPORTED=1

# iter53 §8.1 — ДОКАЗУЕМОЕ ВЛАДЕНИЕ ЦЕПОЧКОЙ.
# Имя цепи и содержимое правила могут совпасть у чужой цепи, поэтому правила и переходы
# получают точный comment marker. Возможность marker match проверяется read-only; если модуль
# недоступен, ON не меняет таблицу. OFF удаляет только ранее доказанные точные спецификации.
OWN_TAG="voiceapp3:ttl:${D}OWN_GEN"
# iter57 §8.1 — DEVICE-SIDE МАРКЕР СОЗДАНИЯ.
# Совпадение ИМЕНИ и ТЕЛА немаркированной цепи владение НЕ доказывает: точно такую же цепь
# могло создать другое приложение или прежняя версия (аудит iter56). Поэтому «своя без
# комментария» — это только та, которую МЫ создали сами, и факт создания записан на устройстве
# (`-N` вернул rc=0 → пишем маркер). Маркер переживает рестарт приложения и обновление, а при
# удалении цепи удаляется. Потеря маркера = НЕДОКАЗАННОЕ владение (без chain-wide операций), а не «наша
# цепь по имени».
TTL_STATE_DIR=${D}{VAPP_TTL_STATE:-/data/local/tmp}
OWNMARK=${D}TTL_STATE_DIR/voiceapp3_ttl_own_${D}OWN_GEN
ownmark_ok() {
  _ok_fam=${D}{1:-v4}
  [ -f "${D}OWNMARK" ] || return 1
  grep -q "^chain=${D}OUR${D}" "${D}OWNMARK" 2>/dev/null || return 1
  # iter58 §5.2: маркер привязан к ПОКОЛЕНИЮ установки. Без этого файл, оставшийся от прежнего
  # поколения, «доказывал» бы владение цепью, которую создал кто-то другой с тем же именем.
  grep -q "^gen=${D}OWN_GEN${D}" "${D}OWNMARK" 2>/dev/null || return 1
  # iter59 §6: владение доказывается ПО СЕМЕЙСТВУ. Раньше проверка всегда читала v4-цепь:
  # наличие своей v4-цепи «доказывало» и одноимённую v6-цепь, которую мог создать кто-то другой
  # (аудит iter58). Теперь нужна строка создания ИМЕННО этого семейства и чтение тем же
  # инструментом, что и будет изменяться.
  grep -Eq "^${D}{_ok_fam}=(created|empty_owned)${D}" "${D}OWNMARK" 2>/dev/null || return 1
  # Маркер сам по себе не вечен: нужен положительный chain declaration readback, не один rc=0.
  case "${D}{_ok_fam}" in
    v6) _ok_out=${D}(ip6tables -w 5 -t mangle -S "${D}OUR" 2>/dev/null) || return 1 ;;
    *)  _ok_out=${D}(iptables -w 5 -t mangle -S "${D}OUR" 2>/dev/null) || return 1 ;;
  esac
  printf '%s\n' "${D}_ok_out" | grep -Fx -- "-N ${D}OUR" >/dev/null 2>&1 || return 1
  return 0
}

# Сохраняет per-family evidence только после доказанного создания цепи или точного owned-rule
# readback. Перед удалением последнего правила пишется empty_owned, чтобы restart не принимал
# пустую цепь за отсутствующую/чужую. Существующий чужой/несовпадающий marker не перезаписываем.
mark_family_owned() {
  _gen_ok || exit 90
  _mf_fam=${D}1; _mf_kind=${D}2
  case "${D}_mf_fam:${D}_mf_kind" in
    v4:created|v6:created|v4:empty_owned|v6:empty_owned) : ;;
    *) return 1 ;;
  esac
  if [ ! -d "${D}TTL_STATE_DIR" ]; then
    _gen_ok || exit 90
    mkdir -p "${D}TTL_STATE_DIR" 2>/dev/null || return 1
  fi
  if [ ! -e "${D}OWNMARK" ]; then
    printf 'chain=%s\ngen=%s\nrecorded=%s\n' "${D}OUR" "${D}OWN_GEN" \
      "${D}(date +%s 2>/dev/null)" > "${D}OWNMARK" 2>/dev/null || return 1
  fi
  [ -f "${D}OWNMARK" ] && [ -r "${D}OWNMARK" ] || return 1
  grep -qx "chain=${D}OUR" "${D}OWNMARK" 2>/dev/null || return 1
  grep -qx "gen=${D}OWN_GEN" "${D}OWNMARK" 2>/dev/null || return 1
  if grep -qx "${D}_mf_fam=${D}_mf_kind" "${D}OWNMARK" 2>/dev/null; then return 0; fi
  if [ "${D}_mf_kind" = "created" ] && \
     grep -qx "${D}_mf_fam=empty_owned" "${D}OWNMARK" 2>/dev/null; then return 0; fi
  printf '%s=%s\n' "${D}_mf_fam" "${D}_mf_kind" >> "${D}OWNMARK" 2>/dev/null || return 1
  grep -qx "${D}_mf_fam=${D}_mf_kind" "${D}OWNMARK" 2>/dev/null
}
COMMENT_OK=0
# Read-only capability check: never create/flush/delete a probe chain. Exact ownership for both
# the owned rule and its POSTROUTING jump requires the comment match. If unsupported, ON fails
# closed before any table mutation; OFF may still remove only previously proven marked rules.
if iptables -m comment -h >/dev/null 2>&1; then
  if [ "${D}V6_SUPPORTED" != "1" ] || ip6tables -m comment -h >/dev/null 2>&1; then
    COMMENT_OK=1
  fi
fi
echo "OWN_MARKER comment_supported=${D}COMMENT_OK probe=read_only_help"
MARK_ARGS=""
[ "${D}COMMENT_OK" = "1" ] && MARK_ARGS="-m comment --comment ${D}OWN_TAG"
snapshot_has_postrouting_policy() {
  printf '%s\n' "${D}1" | awk '
    ${D}1=="-P" && ${D}2=="POSTROUTING" && NF==3 &&
      (${D}3=="ACCEPT" || ${D}3=="DROP") { n++ }
    END { exit !(n==1) }'
}
snapshot_has_chain() {
  printf '%s\n' "${D}1" | awk -v chain="${D}2"     '$1=="-N" && $2==chain { n++ } END { exit !(n==1) }'
}

# Legacy unmarked rules are accepted only when a matching per-family creation marker exists;
# names or matching bodies alone never establish ownership. New application requires markers.
REGISTRY_UNKNOWN=@REGISTRY_UNKNOWN@
# iter59 §6: владение немаркированной цепью ДОКАЗЫВАЕТСЯ ОТДЕЛЬНО ДЛЯ КАЖДОГО СЕМЕЙСТВА.
# Дефект iter58: один общий флаг считался по v4, поэтому своя v4-цепь «доказывала» и v6-цепь с
# тем же именем — и чужая v6-цепь могла быть изменена/удалена как «наша».
NAMED_OWN_V4=0
NAMED_OWN_V6=0
NAMED_OWN=0
if [ "${D}REGISTRY_UNKNOWN" = "0" ] && [ -n "${D}OUR" ] && [ "${D}OUR" != "${D}LEGACY" ]; then
  ownmark_ok v4 && NAMED_OWN_V4=1
  if [ "${D}V6_SUPPORTED" = "1" ]; then ownmark_ok v6 && NAMED_OWN_V6=1; fi
  if [ "${D}NAMED_OWN_V4" = "1" ] || [ "${D}NAMED_OWN_V6" = "1" ]; then NAMED_OWN=1; fi
fi
echo "TTL_IDENTITY comment_supported=${D}COMMENT_OK registry_unknown=${D}REGISTRY_UNKNOWN " \
  "named_ownership=${D}NAMED_OWN named_v4=${D}NAMED_OWN_V4 named_v6=${D}NAMED_OWN_V6 " \
  "chain=${D}OUR token_id=${D}OWN_GEN apply_gen=${D}APPLY_GEN"

# ---------- владение: точные сравнения, а не подстроки ----------
# ССЫЛКИ НА НАШУ ЦЕПОЧКУ ИЗ ЛЮБОЙ ЦЕПИ таблицы mangle — и `-j`, и `-g`.
# Любая ссылка вне exact owned POSTROUTING jump блокирует cleanup и применение.
# Формат строки: <цепь>\t<target>\t<спецификация ЦЕЛИКОМ>.
# `__READ_FAILED__` — прочитать таблицу не удалось (это НЕ «ссылок нет»).
ref_specs() {
  r_tool=${D}1
  if ! r_out=${D}(${D}r_tool -w 5 -t mangle -S 2>/dev/null); then echo "__READ_FAILED__"; return 0; fi
  if ! snapshot_has_postrouting_policy "${D}r_out"; then echo "__READ_FAILED__"; return 0; fi
  printf '%s\n' "${D}r_out" | awk -v our="${D}OUR" '
    /^-A / {
      chain = ${D}2
      spec = substr(${D}0, index(${D}0, ${D}3))
      n = split(spec, a, " ")
      for (i = 1; i < n; i++)
        if ((a[i] == "-j" || a[i] == "-g") && a[i+1] == our) { print chain "\t" a[i] "\t" spec; next }
    }'
}
# Подпись для диагностики. Сами спецификации правил никогда не выводятся в logcat.
# SHA-256 используется, если доступен; на минимальных образах fallback — POSIX cksum.
rule_signature() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum 2>/dev/null | awk 'NR==1 { print $1; exit }'
  elif command -v cksum >/dev/null 2>&1; then
    cksum 2>/dev/null | awk 'NR==1 { print $1 "_" $2; exit }'
  else
    echo unavailable
  fi
}

# Итоговый readback одного семейства: число и хеш точных сериализованных правил,
# число/хеш jump-спецификаций и ссылки из всей mangle-таблицы. Содержимое не раскрывается.
readback_fields() {
  rb_tool=${D}1; rb_family=${D}2
  rb_fail() {
    echo "snapshot_read_${D}rb_family=failed snapshot_owner_${D}rb_family=unknown " \
      "rule_count_${D}rb_family=-1 rule_sig_${D}rb_family=unknown " \
      "jump_count_${D}rb_family=-1 expected_jump_count_${D}rb_family=-1 jump_sig_${D}rb_family=unknown " \
      "refs_out_${D}rb_family=-1 refs_any_${D}rb_family=-1"
  }
  if ! rb_out=${D}(${D}rb_tool -w 5 -t mangle -S 2>/dev/null); then rb_fail; return; fi
  # rc=0 plus empty/partial stdout is not a table readback. A positive built-in-chain policy
  # line must be present before zero counts are trusted.
  if ! snapshot_has_postrouting_policy "${D}rb_out"; then rb_fail; return; fi
  rb_chain_count=${D}(printf '%s\n' "${D}rb_out" | awk -v chain="${D}OUR" \
    '$1=="-N" && $2==chain { n++ } END { print n+0 }')
  rb_rules=${D}(printf '%s\n' "${D}rb_out" | awk -v chain="${D}OUR" \
    '$1=="-A" && $2==chain { print }')
  rb_rule_count=${D}(printf '%s\n' "${D}rb_rules" | awk 'NF { n++ } END { print n+0 }')
  rb_rule_sig=${D}(printf '%s' "${D}rb_rules" | rule_signature)
  rb_jumps=${D}(printf '%s\n' "${D}rb_out" | awk -v our="${D}OUR" '
    /^-A POSTROUTING / {
      spec=substr(${D}0,16); n=split(spec,a," ")
      for(i=1;i<n;i++) if(a[i]=="-j" && a[i+1]==our) {print spec; next}
    }')
  rb_jump_count=${D}(printf '%s\n' "${D}rb_jumps" | awk 'NF { n++ } END { print n+0 }')
  rb_jump_sig=${D}(printf '%s' "${D}rb_jumps" | rule_signature)
  rb_expected_jump_count=0
  while IFS= read -r rb_jump; do
    [ -z "${D}rb_jump" ] && continue
    if expected_jump_matches "${D}rb_jump"; then rb_expected_jump_count=${D}((rb_expected_jump_count+1)); fi
  done <<EOF_EXPECTED_JUMPS
${D}rb_jumps
EOF_EXPECTED_JUMPS
  rb_exp_plain="-o ${D}UPLINK -m comment --comment ${D}OWN_TAG -j ${D}OUR"
  rb_exp_double=${D}(printf '%s "%s" %s' "-o ${D}UPLINK -m comment --comment" "${D}OWN_TAG" "-j ${D}OUR")
  rb_exp_single=${D}(printf "%s '%s' %s" "-o ${D}UPLINK -m comment --comment" "${D}OWN_TAG" "-j ${D}OUR")
  rb_refs=${D}(printf '%s\n' "${D}rb_out" | awk -v our="${D}OUR" \
    -v want1="${D}rb_exp_plain" -v want2="${D}rb_exp_double" -v want3="${D}rb_exp_single" '
    /^-A / {
      chain=${D}2; spec=substr(${D}0,index(${D}0,${D}3)); n=split(spec,a," "); target=""
      for(i=1;i<n;i++) if((a[i]=="-j" || a[i]=="-g") && a[i+1]==our) {target=a[i];break}
      if(target!="") {
        any++
        if(!(chain=="POSTROUTING" && target=="-j" &&
             (spec==want1 || spec==want2 || spec==want3))) other++
      }
    }
    END {print other+0, any+0}')
  set -- ${D}rb_refs
  rb_refs_out=${D}1; rb_refs_any=${D}2
  rb_owner=unknown; rb_owner_basis=none; rb_owner_reason=readback_unclassified
  case "${D}rb_chain_count:${D}rb_rule_count" in
    0:0) rb_owner=absent; rb_owner_basis=none; rb_owner_reason=chain_absent ;;
    1:0)
      rb_legacy_empty_ok=1
      if [ "${D}OUR" = "${D}LEGACY" ]; then
        case "${D}rb_family" in
          v4) [ "${D}LEGACY_OWNED_V4" = "1" ] || rb_legacy_empty_ok=0 ;;
          v6) [ "${D}LEGACY_OWNED_V6" = "1" ] || rb_legacy_empty_ok=0 ;;
          *) rb_legacy_empty_ok=0 ;;
        esac
      fi
      if [ "${D}REGISTRY_UNKNOWN" = "0" ] && [ "${D}rb_legacy_empty_ok" = "1" ] && \
         ownmark_ok "${D}rb_family"; then
        rb_owner=empty_owned; rb_owner_basis=device_creation_marker; rb_owner_reason=verified_empty_chain
      else
        rb_owner=empty; rb_owner_basis=none; rb_owner_reason=empty_chain_origin_unproven
      fi ;;
    1:*)
      rb_all_marked=1; rb_body=""; rb_norm=""
      while IFS= read -r rb_line; do
        [ -z "${D}rb_line" ] && continue
        rb_body=${D}(printf '%s\n' "${D}rb_line" | sed -n "s/^-A ${D}OUR //p")
        rb_norm=${D}(strip_owned_marker "${D}rb_body" 2>/dev/null) || { rb_all_marked=0; continue; }
        if [ "${D}rb_family" = "v4" ]; then
          [ "${D}rb_norm" = "${D}RULE4" ] || rb_all_marked=0
        elif [ "${D}rb_family" = "v6" ]; then
          [ "${D}rb_norm" = "${D}RULE6" ] || rb_all_marked=0
        else
          rb_all_marked=0
        fi
      done <<EOF_RB_RULES
${D}rb_rules
EOF_RB_RULES
      if [ "${D}rb_rule_count" -gt 1 ] 2>/dev/null; then
        if [ "${D}rb_all_marked" = "1" ]; then
          rb_owner=owned; rb_owner_basis=registry_marker_exact_rule; rb_owner_reason=verified_exact_marked_duplicates
        else
          rb_owner=collision; rb_owner_basis=none; rb_owner_reason=chain_or_rule_count_mismatch
        fi
      elif { [ "${D}rb_family" = "v4" ] && [ "${D}rb_norm" = "${D}RULE4" ] && [ "${D}rb_all_marked" = "1" ]; } || \
           { [ "${D}rb_family" = "v6" ] && [ "${D}rb_norm" = "${D}RULE6" ] && [ "${D}rb_all_marked" = "1" ]; }; then
        rb_owner=owned; rb_owner_basis=registry_marker_exact_rule; rb_owner_reason=verified_exact_marker_rule
      elif [ "${D}rb_rule_count" = "1" ]; then
        rb_named=${D}NAMED_OWN_V4
        [ "${D}rb_family" = "v6" ] && rb_named=${D}NAMED_OWN_V6
        if { [ "${D}rb_family" = "v4" ] && [ "${D}rb_body" = "${D}RULE4" ] || \
             [ "${D}rb_family" = "v6" ] && [ "${D}rb_body" = "${D}RULE6" ]; } && \
           [ "${D}rb_named" = "1" ]; then
          rb_owner=owned; rb_owner_basis=device_creation_marker_exact_rule; rb_owner_reason=verified_named_fallback
        elif [ -n "${D}rb_norm" ]; then
          rb_owner=collision; rb_owner_basis=none; rb_owner_reason=rule_signature_mismatch
        else
          rb_owner=unproven; rb_owner_basis=none; rb_owner_reason=owner_marker_missing
        fi
      else
        rb_owner=collision; rb_owner_basis=none; rb_owner_reason=chain_or_rule_count_mismatch
      fi ;;
    *) rb_owner=collision; rb_owner_basis=none; rb_owner_reason=chain_or_rule_count_mismatch ;;
  esac
  echo "snapshot_read_${D}rb_family=ok snapshot_owner_${D}rb_family=${D}rb_owner " \
    "snapshot_owner_basis_${D}rb_family=${D}rb_owner_basis snapshot_owner_reason_${D}rb_family=${D}rb_owner_reason " \
    "rule_count_${D}rb_family=${D}rb_rule_count rule_sig_${D}rb_family=${D}rb_rule_sig " \
    "jump_count_${D}rb_family=${D}rb_jump_count expected_jump_count_${D}rb_family=${D}rb_expected_jump_count " \
    "jump_sig_${D}rb_family=${D}rb_jump_sig refs_out_${D}rb_family=${D}rb_refs_out refs_any_${D}rb_family=${D}rb_refs_any"
}


# Read a single key=value field from the fixed, internally generated readback record.
readback_value() {
  _rv_data=${D}1; _rv_key=${D}2
  for _rv_token in ${D}_rv_data; do
    case "${D}_rv_token" in
      "${D}_rv_key="*) printf '%s' "${D}{_rv_token#${D}_rv_key=}"; return 0 ;;
    esac
  done
  printf 'unknown'
}

readback_is_applied() {
  _ria_tool=${D}1; _ria_family=${D}2
  _ria_fields=${D}(readback_fields "${D}_ria_tool" "${D}_ria_family")
  [ "${D}(readback_value "${D}_ria_fields" "snapshot_read_${D}_ria_family")" = "ok" ] &&
  [ "${D}(readback_value "${D}_ria_fields" "snapshot_owner_${D}_ria_family")" = "owned" ] &&
  [ "${D}(readback_value "${D}_ria_fields" "rule_count_${D}_ria_family")" = "1" ] &&
  [ "${D}(readback_value "${D}_ria_fields" "jump_count_${D}_ria_family")" = "1" ] &&
  [ "${D}(readback_value "${D}_ria_fields" "expected_jump_count_${D}_ria_family")" = "1" ] &&
  [ "${D}(readback_value "${D}_ria_fields" "refs_out_${D}_ria_family")" = "0" ] &&
  [ "${D}(readback_value "${D}_ria_fields" "refs_any_${D}_ria_family")" = "1" ]
}

readback_is_off() {
  _rio_tool=${D}1; _rio_family=${D}2
  _rio_fields=${D}(readback_fields "${D}_rio_tool" "${D}_rio_family")
  _rio_owner=${D}(readback_value "${D}_rio_fields" "snapshot_owner_${D}_rio_family")
  [ "${D}(readback_value "${D}_rio_fields" "snapshot_read_${D}_rio_family")" = "ok" ] &&
  { [ "${D}_rio_owner" = "absent" ] || [ "${D}_rio_owner" = "empty_owned" ] || [ "${D}_rio_owner" = "empty" ]; } &&
  [ "${D}(readback_value "${D}_rio_fields" "rule_count_${D}_rio_family")" = "0" ] &&
  [ "${D}(readback_value "${D}_rio_fields" "jump_count_${D}_rio_family")" = "0" ] &&
  [ "${D}(readback_value "${D}_rio_fields" "refs_any_${D}_rio_family")" = "0" ]
}

ownership_trace_fields() {
  ot_family=${D}1; ot_state=${D}2
  case "${D}ot_state" in
    ours|ours_duplicate) ot_owner=owned; ot_basis=registry_marker_exact_rule; ot_reason=verified_exact_marker_rule ;;
    ours_named) ot_owner=owned; ot_basis=device_creation_marker_exact_rule; ot_reason=verified_named_fallback ;;
    empty_owned) ot_owner=owned; ot_basis=device_creation_marker; ot_reason=verified_empty_chain_origin ;;
    absent)     ot_owner=absent; ot_basis=none; ot_reason=chain_absent ;;
    empty)      ot_owner=keep; ot_basis=none; ot_reason=empty_chain_origin_unproven ;;
    unproven)   ot_owner=keep; ot_basis=none; ot_reason=ownership_unproven ;;
    collision)  ot_owner=keep; ot_basis=none; ot_reason=rule_count_or_exact_signature_mismatch ;;
    *)          ot_owner=unknown; ot_basis=none; ot_reason=read_failed ;;
  esac
  echo "owner_${D}ot_family=${D}ot_owner owner_basis_${D}ot_family=${D}ot_basis owner_reason_${D}ot_family=${D}ot_reason"
}

# Удаляет ровно один наш comment marker из сериализованной строки iptables -S.
# iptables-save/-S канонизирует comment как --comment "<value>" даже если при -A
# аргумент был передан без кавычек. Раньше ниже снимался только некавыченный вид, поэтому
# собственное правило с правильным token/TTL на живом устройстве выглядело как collision.
# Разрешены только точные значения marker (без префиксных/суффиксных совпадений); после
# удаления оставшееся тело всё равно обязано ТОЧНО совпасть с RULE4/RULE6.
strip_owned_marker() {
  _som_body=${D}1
  _som_count=${D}(printf '%s\n' "${D}_som_body" | awk -v tag="${D}OWN_TAG" '
    {
      for (i=1; i<=NF-3; i++)
        if (${D}i=="-m" && ${D}(i+1)=="comment" && ${D}(i+2)=="--comment") {
          v=${D}(i+3)
          if (v==tag || v=="\"" tag "\"" || v=="\047" tag "\047") n++
        }
    }
    END { print n+0 }')
  [ "${D}_som_count" = "1" ] || return 1
  _som_norm=${D}(printf '%s\n' "${D}_som_body" | sed \
    -e "s/-m comment --comment \"${D}OWN_TAG\" //" \
    -e "s/-m comment --comment '${D}OWN_TAG' //" \
    -e "s/-m comment --comment ${D}OWN_TAG //")
  case "${D}_som_norm" in *"${D}OWN_TAG"*) return 1 ;; esac
  printf '%s\n' "${D}_som_norm"
}

# Разбирает только наш сериализованный marked jump вида:
#   -o <safe-iface> -m comment --comment <exact-token> -j <exact-chain>
# Ни подстроки, ни -g, ни extra matches не принимаются как ownership proof.
owned_jump_iface() {
  _oj_spec=${D}1
  _oj_base=${D}(strip_owned_marker "${D}_oj_spec") || return 1
  _oj_old_ifs=${D}IFS
  set -f
  IFS=' '
  set -- ${D}_oj_base
  IFS=${D}_oj_old_ifs
  set +f
  [ ${D}# -eq 4 ] || return 1
  [ "${D}1" = "-o" ] && [ "${D}3" = "-j" ] && [ "${D}4" = "${D}OUR" ] || return 1
  _oj_iface=${D}2
  [ -n "${D}_oj_iface" ] && [ "${D}{#_oj_iface}" -le 32 ] || return 1
  case "${D}_oj_iface" in *[!A-Za-z0-9_.:@-]*) return 1 ;; esac
  _oj_plain="-o ${D}_oj_iface -m comment --comment ${D}OWN_TAG -j ${D}OUR"
  _oj_double=${D}(printf '%s "%s" %s' "-o ${D}_oj_iface -m comment --comment" "${D}OWN_TAG" "-j ${D}OUR")
  _oj_single=${D}(printf "%s '%s' %s" "-o ${D}_oj_iface -m comment --comment" "${D}OWN_TAG" "-j ${D}OUR")
  [ "${D}_oj_spec" = "${D}_oj_plain" ] || [ "${D}_oj_spec" = "${D}_oj_double" ] || \
    [ "${D}_oj_spec" = "${D}_oj_single" ] || return 1
  printf '%s' "${D}_oj_iface"
}

expected_jump_matches() {
  [ -n "${D}UPLINK" ] || return 1
  [ "${D}(owned_jump_iface "${D}1" 2>/dev/null)" = "${D}UPLINK" ]
}

del_owned_jump() {
  dj_tool=${D}1; dj_spec=${D}2
  dj_iface=${D}(owned_jump_iface "${D}dj_spec") || return 1
  _gen_ok || exit 90
  ${D}dj_tool -w 5 -t mangle -D POSTROUTING -o "${D}dj_iface" \
    -m comment --comment "${D}OWN_TAG" -j "${D}OUR"
}

del_owned_rule() {
  dr_tool=${D}1; dr_family=${D}2; dr_state=${D}3
  dr_want=${D}RULE4
  case "${D}dr_family" in v6) dr_want=${D}RULE6 ;; esac
  dr_now=${D}(chain_state "${D}dr_tool" "${D}dr_want")
  case "${D}dr_state:${D}dr_now" in
    ours:ours|ours:ours_duplicate|ours_duplicate:ours_duplicate|ours_named:ours_named) : ;;
    *) return 1 ;;
  esac
  dr_out=${D}(${D}dr_tool -w 5 -t mangle -S "${D}OUR" 2>/dev/null) || return 1
  snapshot_has_chain "${D}dr_out" "${D}OUR" || return 1
  dr_count=${D}(printf '%s\n' "${D}dr_out" | awk -v chain="${D}OUR" \
    '$1=="-A" && $2==chain { n++ } END { print n+0 }')
  case "${D}dr_state:${D}dr_count" in
    ours:1|ours_duplicate:*) : ;;
    ours_named:1) : ;;
    *) return 1 ;;
  esac
  while [ "${D}dr_count" -gt 0 ]; do
    _gen_ok || exit 90
    case "${D}dr_family:${D}dr_state" in
      v4:ours|v4:ours_duplicate)
        ${D}dr_tool -w 5 -t mangle -D "${D}OUR" -m comment --comment "${D}OWN_TAG" \
          -j TTL --ttl-set 65 || return 1 ;;
      v4:ours_named)
        ${D}dr_tool -w 5 -t mangle -D "${D}OUR" -j TTL --ttl-set 65 || return 1 ;;
      v6:ours|v6:ours_duplicate)
        ${D}dr_tool -w 5 -t mangle -D "${D}OUR" -m comment --comment "${D}OWN_TAG" \
          -j HL --hl-set 65 || return 1 ;;
      v6:ours_named)
        ${D}dr_tool -w 5 -t mangle -D "${D}OUR" -j HL --hl-set 65 || return 1 ;;
      *) return 1 ;;
    esac
    dr_count=${D}((dr_count-1))
  done
}
# Состояние нашей цепочки: absent | empty | empty_owned | ours | collision | unknown.
# `empty_owned` требует durable-маркер создания с совпавшими chain/gen/семейством и readback
# существующей цепи. Один токен в имени, одноимённая v6-цепь или пустое содержимое не подходят.
# unknown — прочитать нельзя (нет бинарника/прав/lock): это НЕ «правил нет».
chain_state() {
  tool=${D}1; want=${D}2
  nown=${D}NAMED_OWN_V4
  state_family=v4
  case "${D}tool" in ip6tables) nown=${D}NAMED_OWN_V6; state_family=v6 ;; esac
  if out=${D}(${D}tool -w 5 -t mangle -S "${D}OUR" 2>/dev/null); then
    # rc=0 with empty/malformed output is not evidence that a chain is empty.
    if ! snapshot_has_chain "${D}out" "${D}OUR"; then echo unknown; return; fi
  else
    if ! full_out=${D}(${D}tool -w 5 -t mangle -S 2>/dev/null); then echo unknown; return; fi
    if ! snapshot_has_postrouting_policy "${D}full_out"; then echo unknown; return; fi
    if printf '%s\n' "${D}full_out" | awk -v chain="${D}OUR" \
       '$1=="-N" && $2==chain || $1=="-A" && $2==chain { found=1 } END { exit !found }'; then
      echo unknown
    else
      echo absent
    fi
    return
  fi
  declarations=${D}(printf '%s\n' "${D}out" | awk -v chain="${D}OUR" \
    '$1=="-N" && $2==chain { n++ } END { print n+0 }')
  [ "${D}declarations" = "1" ] || { echo collision; return; }
  n=${D}(printf '%s\n' "${D}out" | awk -v chain="${D}OUR" \
    '$1=="-A" && $2==chain { n++ } END { print n+0 }')
  if [ "${D}n" = "0" ]; then
    # A legacy-name empty chain is not adopted from its marker alone. The exception is only a
    # chain whose exact owned rule was proven at script entry and which this same script just emptied.
    legacy_empty_ok=1
    if [ "${D}OUR" = "${D}LEGACY" ]; then
      case "${D}state_family" in
        v4) [ "${D}LEGACY_OWNED_V4" = "1" ] || legacy_empty_ok=0 ;;
        v6) [ "${D}LEGACY_OWNED_V6" = "1" ] || legacy_empty_ok=0 ;;
        *) legacy_empty_ok=0 ;;
      esac
    fi
    if [ "${D}REGISTRY_UNKNOWN" = "0" ] && [ "${D}legacy_empty_ok" = "1" ] && \
       ownmark_ok "${D}state_family"; then
      echo empty_owned
    else
      echo empty
    fi
    return
  fi

  bodies=${D}(printf '%s\n' "${D}out" | awk -v chain="${D}OUR" \
    '$1=="-A" && $2==chain { sub(/^-A [^ ]+ /, ""); print }')
  all_marked_owned=1
  only_body=""
  while IFS= read -r body; do
    [ -z "${D}body" ] && continue
    only_body=${D}body
    normalized=${D}(strip_owned_marker "${D}body" 2>/dev/null) || {
      all_marked_owned=0
      continue
    }
    if [ "${D}normalized" != "${D}want" ]; then all_marked_owned=0; fi
  done <<EOF_CHAIN_BODIES
${D}bodies
EOF_CHAIN_BODIES
  if [ "${D}all_marked_owned" = "1" ]; then
    if [ "${D}n" = "1" ]; then echo ours; else echo ours_duplicate; fi
    return
  fi
  if [ "${D}n" = "1" ] && [ "${D}only_body" = "${D}want" ] && [ "${D}nown" = "1" ]; then
    echo ours_named; return
  fi
  echo collision
}
# Сколько правил ttl-set/hl-set в POSTROUTING (чужое + возможное наше вне цепочки).
# При отказе чтения — -1 (неизвестно), а не 0.
count_ttl_rules() {
  tool=${D}1; pat=${D}2
  if ! c_out=${D}(${D}tool -w 5 -t mangle -S POSTROUTING 2>/dev/null); then echo -1; return; fi
  if ! snapshot_has_postrouting_policy "${D}c_out"; then echo -1; return; fi
  printf '%s\n' "${D}c_out" | grep -c "${D}pat"
}

# ---------- отчёт о чужом (read-only) ----------
# iter54 §6.1: историческое имя цепи (до появления уникального имени установки) проверяется
# ОТДЕЛЬНО и только для отчёта. Такая цепь НИКОГДА не чистится, не удаляется и не «мигрирует»:
# происхождение по имени/содержимому не доказывается (её могло создать другое приложение или
# прежняя версия), а сломать чужое правило нельзя.
LEGACY_PRESENT=no
legacy_chain_report() {
  [ -z "${D}LEGACY" ] && return 0
  if [ "${D}LEGACY" = "${D}OUR" ]; then
    # Если историческое имя совпадает с текущим, отчитываем его только когда exact per-family
    # evidence отсутствует; доказанный app-owned объект не называем чужим legacy.
    case "${D}(chain_state iptables "${D}RULE4")" in
      ours|ours_named|ours_duplicate|absent|empty|empty_owned) return 0 ;;
    esac
  fi
  _gen_ok || exit 90
  for lt in iptables ip6tables; do
    [ "${D}lt" = "ip6tables" ] && [ "${D}V6_SUPPORTED" != "1" ] && continue
    lout=${D}(${D}lt -w 5 -t mangle -S "${D}LEGACY" 2>/dev/null) || continue
    ln=${D}(printf '%s\n' "${D}lout" | grep -c '^-A ')
    lj=${D}(${D}lt -w 5 -t mangle -S POSTROUTING 2>/dev/null | awk -v lg="${D}LEGACY" \
      '/^-A POSTROUTING / { for(i=1;i<=NF;i++) if(${D}i=="-j"||${D}i=="-g"){ if(${D}(i+1)==lg){c++; break} } } END{print c+0}')
    if [ "${D}ln" != "0" ] || [ "${D}lj" != "0" ]; then
      LEGACY_PRESENT=yes
      echo "TTL_LEGACY_CHAIN family=${D}lt chain=${D}LEGACY rules=${D}ln jumps=${D}lj action=keep " \
        "reason=ownership_unproven origin=unknown " \
        "note=\"историческое имя цепи не доказывает владение: не изменяется; TTL может применяться и этой цепью\""
    fi
  done
  return 0
}

report_foreign_family() {
  f_tool=${D}1; f_family=${D}2; f_pat=${D}3; f_rule=${D}4
  if ! f_out=${D}(${D}f_tool -w 5 -t mangle -S POSTROUTING 2>/dev/null) || \
     ! snapshot_has_postrouting_policy "${D}f_out"; then
    echo "TTL_FOREIGN family=${D}f_family read=failed reason=iptables_S_unproven"
    return 0
  fi
  f_rules=${D}(printf '%s\n' "${D}f_out" | grep "${D}f_pat")
  f_count=${D}(printf '%s\n' "${D}f_rules" | grep -c . | tr -d ' ')
  f_sig=${D}(printf '%s' "${D}f_rules" | rule_signature)
  echo "TTL_FOREIGN family=${D}f_family read=ok rules=${D}f_count sig=${D}f_sig action=keep"
  f_state=${D}(chain_state "${D}f_tool" "${D}f_rule")
  if [ "${D}f_count" != "0" ] && [ "${D}f_state" != "ours" ] && \
     [ "${D}f_state" != "ours_duplicate" ] && [ "${D}f_state" != "ours_named" ]; then
    echo "TTL_LEGACY family=${D}f_family action=keep reason=ownership_unproven " \
      "rules=${D}f_count sig=${D}f_sig chain=${D}OUR"
  fi
}

report_foreign() {
  report_foreign_family iptables v4 ttl-set "${D}RULE4"
  if [ "${D}V6_SUPPORTED" = "1" ]; then
    report_foreign_family ip6tables v6 hl-set "${D}RULE6"
  else
    echo "TTL_FOREIGN family=v6 read=unsupported rules=0 sig=none action=keep"
  fi
  true
}

# ---------- снятие ТОЛЬКО доказанно своего ----------
DROP_RESULT_V4=none
DROP_RESULT_V6=none
drop_family() {
  tool=${D}1; want=${D}2; fam=${D}3
  st=${D}(chain_state "${D}tool" "${D}want")
  all_refs=${D}(ref_specs "${D}tool")
  if [ "${D}all_refs" = "__READ_FAILED__" ]; then
    echo "TTL_OWN family=${D}fam state=${D}st action=skip reason=refs_read_failed"
    echo "${D}fam:unknown"; return 0
  fi
  case "${D}st" in
    unknown)
      echo "TTL_OWN family=${D}fam state=unknown action=skip reason=read_failed"
      echo "${D}fam:unknown"; return 0 ;;
    collision|empty|unproven)
      echo "TTL_OWN family=${D}fam state=${D}st action=keep reason=ownership_unproven"
      echo "${D}fam:skip"; return 0 ;;
  esac
  refs_before=${D}(printf '%s\n' "${D}all_refs" | awk 'NF { n++ } END { print n+0 }')
  if [ "${D}st" = "absent" ]; then
    if [ "${D}refs_before" = "0" ]; then
      echo "TTL_OWN family=${D}fam state=absent action=none refs=0"
      echo "${D}fam:none"
    else
      echo "TTL_OWN family=${D}fam state=absent action=keep reason=dangling_or_foreign_reference refs=${D}refs_before"
      echo "TTL_REF_KEEP family=${D}fam reason=target_chain_absent ownership=unproven"
      echo "${D}fam:partial"
    fi
    return 0
  fi

  # Preflight every reference before mutation. Only a marked, exact POSTROUTING -o IFACE -j
  # OUR jump is ours. A goto, other-chain reference, unmarked jump, or extended spec blocks all
  # cleanup; no foreign rule is guessed at or deleted.
  owned_jumps=""
  ref_unknown=0
  while IFS="${D}(printf '\t')" read -r ref_chain ref_target ref_spec; do
    [ -z "${D}ref_chain" ] && continue
    if [ "${D}ref_chain" = "POSTROUTING" ] && [ "${D}ref_target" = "-j" ] && \
       [ -n "${D}(owned_jump_iface "${D}ref_spec" 2>/dev/null)" ]; then
      owned_jumps="${D}owned_jumps${D}ref_spec
"
    else
      ref_unknown=1
    fi
  done <<EOF_REFS
${D}all_refs
EOF_REFS
  if [ "${D}ref_unknown" = "1" ]; then
    echo "TTL_REF_KEEP family=${D}fam action=keep reason=ownership_unproven"
    echo "TTL_OWN family=${D}fam state=referenced action=keep refs=${D}refs_before reason=foreign_or_unproven_reference"
    echo "${D}fam:partial"; return 0
  fi

  del_ok=0; del_fail=0
  while IFS= read -r spec; do
    [ -z "${D}spec" ] && continue
    if del_owned_jump "${D}tool" "${D}spec" >/dev/null 2>&1; then
      del_ok=${D}((del_ok+1))
      echo "TTL_DEL family=${D}fam jump=owned rc=0"
    else
      del_fail=${D}((del_fail+1))
      echo "TTL_DEL family=${D}fam jump=owned rc=nonzero"
    fi
  done <<EOF_OWNED_JUMPS
${D}owned_jumps
EOF_OWNED_JUMPS
  if [ "${D}del_fail" != "0" ]; then
    echo "TTL_OWN family=${D}fam state=partial action=keep jumps_failed=${D}del_fail reason=owned_jump_removal_failed"
    echo "${D}fam:partial"; return 0
  fi

  refs_after=${D}(ref_specs "${D}tool")
  if [ "${D}refs_after" = "__READ_FAILED__" ]; then
    echo "TTL_OWN family=${D}fam state=unknown action=keep reason=refs_readback_failed"
    echo "${D}fam:unknown"; return 0
  fi
  refs_left=${D}(printf '%s\n' "${D}refs_after" | awk 'NF { n++ } END { print n+0 }')
  if [ "${D}refs_left" != "0" ]; then
    echo "TTL_REF_KEEP family=${D}fam action=keep refs=${D}refs_left reason=reference_remained_after_delete"
    echo "TTL_OWN family=${D}fam state=referenced action=keep refs=${D}refs_left reason=foreign_or_racing_reference"
    echo "${D}fam:partial"; return 0
  fi

  if [ "${D}st" = "empty_owned" ]; then
    echo "TTL_OWN family=${D}fam state=empty_owned action=keep_empty jumps_deleted=${D}del_ok refs=0"
    if [ "${D}del_ok" != "0" ]; then
      if [ "${D}fam" = "v4" ]; then TOUCHED_v4=yes; else TOUCHED_v6=yes; fi
    fi
    echo "${D}fam:empty_owned"; return 0
  fi

  # Persist family-specific evidence before deleting the last owned rule. Retain the empty
  # chain; remove only the exact readback-proven application rule with separate argv.
  if ! mark_family_owned "${D}fam" empty_owned; then
    echo "TTL_OWNMARK write=failed family=${D}fam action=stop reason=empty_owner_not_persisted"
    echo "${D}fam:partial"; return 0
  fi
  if del_owned_rule "${D}tool" "${D}fam" "${D}st" >/dev/null 2>&1; then
    rule_rc=0
  else
    rule_rc=${D}?
  fi
  echo "TTL_DEL family=${D}fam rule=owned rc=${D}rule_rc basis=${D}st"
  if [ "${D}rule_rc" != "0" ]; then
    echo "TTL_OWN family=${D}fam state=partial action=keep reason=owned_rule_removal_failed"
    echo "${D}fam:partial"; return 0
  fi
  if [ "${D}fam" = "v4" ]; then TOUCHED_v4=yes; else TOUCHED_v6=yes; fi
  st2=${D}(chain_state "${D}tool" "${D}want")
  refs_final=${D}(ref_specs "${D}tool")
  if [ "${D}refs_final" = "__READ_FAILED__" ]; then
    echo "TTL_OWN family=${D}fam state=unknown removed=unproven reason=final_refs_read_failed"
    echo "${D}fam:unknown"; return 0
  fi
  refs_final_count=${D}(printf '%s\n' "${D}refs_final" | awk 'NF { n++ } END { print n+0 }')
  case "${D}st2:${D}refs_final_count" in
    empty_owned:0)
      echo "TTL_OWN family=${D}fam state=empty_owned removed=owned_rule jumps_deleted=${D}del_ok refs=0 chain_retained=yes"
      echo "${D}fam:ok" ;;
    *)
      echo "TTL_OWN family=${D}fam state=${D}st2 removed=partial refs=${D}refs_final_count chain_retained=yes"
      echo "${D}fam:partial" ;;
  esac
}
LEGACY_OWNED_V4=0; LEGACY_OWNED_V6=0
CS_V4=${D}(chain_state iptables "${D}RULE4")
case "${D}CS_V4" in ours|ours_named|ours_duplicate) LEGACY_OWNED_V4=1 ;; esac
CS_V6=none
if [ "${D}V6_SUPPORTED" = "1" ]; then
  CS_V6=${D}(chain_state ip6tables "${D}RULE6")
  case "${D}CS_V6" in ours|ours_named|ours_duplicate) LEGACY_OWNED_V6=1 ;; esac
fi
READ_V4=ok; [ "${D}CS_V4" = "unknown" ] && READ_V4=failed
READ_V6=ok; [ "${D}CS_V6" = "unknown" ] && READ_V6=failed
echo "TTL_OWNERSHIP v4=${D}CS_V4 v6=${D}CS_V6 v6_supported=${D}V6_SUPPORTED read_v4=${D}READ_V4 read_v6=${D}READ_V6 own_chain=${D}OUR"

VARIANT=none
TTL_STOP=0
ROLLED_BACK=no
TOUCHED_v4=no
TOUCHED_v6=no
if [ "${D}ENABLE" = "2" ]; then
  # Реестр идентичности неизвестен: НИ ОДНОГО изменения таблицы. Желание владельца не
  # переписывается и не «выключается» — сообщается причина и что именно проверить.
  VARIANT=none
  echo "TTL_TRY action=skip_all reason=registry_unknown " \
    "note=\"идентичность своей цепи не установлена (реестр неизвестен): таблица не изменяется; " \
    "желание владельца сохранено, повтор — после восстановления реестра\""
elif [ "${D}ENABLE" = "1" ]; then
  if [ -z "${D}UPLINK" ]; then
    echo "TTL_TRY variant=none scope=\"\" reason=no_uplink"
  else
    echo "TTL_TRY variant=uplink scope=\"-o ${D}UPLINK\" carplay=${D}{CARPLAY:-none}"
    # iter57 §8.1: РАБОЧИЙ путь без поддержки комментария.
    # Раньше здесь стоял полный запрет любых изменений — то есть на прошивке без `-m comment`
    # TTL не включался НИКОГДА («бессрочный отказ» вместо результата). Теперь запрет касается
    # только ЧУЖИХ/неизвестных объектов: СВОЮ цепь мы вправе создать (создание доказуемо — `-N`
    # вернул 0, и это записано маркером на устройстве). Опасная операция — не создание, а
    # дописывание в уже существующую цепь неизвестного происхождения; она проверяется ниже
    # (ветка `-N` rc≠0). Отдельного глобального стопа здесь больше нет.
    # Историческое имя цепи (его использует прошлая версия приложения) НЕ создаётся и не
    # изменяется: иначе «своя по маркеру» цепь могла бы оказаться цепью прежней версии, которую
    # другой код считает своей. Это единственный безусловный стоп по имени.
    if [ -n "${D}LEGACY" ] && [ "${D}OUR" = "${D}LEGACY" ] && \
       [ "${D}COMMENT_OK" = "0" ] && ! ownmark_ok v4; then
      TTL_STOP=1
      echo "TTL_TRY action=stop reason=legacy_name_not_owned chain=${D}OUR " \
        "note=\"историческое имя цепи не создаётся и не изменяется: владение по нему не " \
        "доказывается (его использует прежняя версия приложения)\""
    fi
    if [ "${D}TTL_STOP" = "0" ] && [ "${D}COMMENT_OK" = "0" ] && [ "${D}NAMED_OWN" = "0" ]; then
      echo "TTL_IDENTITY action=create_only comment_supported=0 " \
        "note=\"маркера нет: разрешено только СОЗДАНИЕ своей цепи; существующая цепь без " \
        "маркера не изменяется\""
    fi
    # Если ХОТЬ ОДНА семья в неизвестном или не нашем состоянии — не применяем НИЧЕГО:
    # половинчатое состояние (только v6) выглядит как «TTL работает», хотя v4 не наш.
    NOT_OWNED=""
    if [ "${D}COMMENT_OK" != "1" ]; then NOT_OWNED="comment_marker_unavailable"; fi
    case "${D}CS_V4" in
      collision|empty|unknown|unproven)
        if [ -n "${D}NOT_OWNED" ]; then NOT_OWNED="${D}NOT_OWNED v4=${D}CS_V4"
        else NOT_OWNED="v4=${D}CS_V4"; fi ;;
    esac
    if [ "${D}V6_SUPPORTED" = "1" ]; then
      case "${D}CS_V6" in
        collision|empty|unknown|unproven)
          if [ -n "${D}NOT_OWNED" ]; then NOT_OWNED="${D}NOT_OWNED v6=${D}CS_V6"
          else NOT_OWNED="v6=${D}CS_V6"; fi ;;
      esac
    fi
    # POSIX: никаких ${D}{NOT_OWNED// /} — `//` это bashism, на #!/bin/sh (dash) это
    # «Bad substitution» и скрипт обрывается на середине.
    if [ -n "${D}NOT_OWNED" ]; then
      # iter55 §6.1: состояние КАЖДОЙ семьи называется, даже когда изменять нельзя: отчёт не
      # должен терять причину из-за того, что мы ничего не трогаем.
      case "${D}CS_V4" in
        unproven) echo "TTL_OWN family=v4 state=unproven action=keep reason=ownership_unproven " \
          "comment_supported=${D}COMMENT_OK named_ownership=${D}NAMED_OWN note=\"совпадение имени/тела не доказывает владение\"" ;;
        *) echo "TTL_OWN family=v4 state=${D}CS_V4 action=keep reason=chain_state_not_ours" ;;
      esac
      if [ "${D}V6_SUPPORTED" = "1" ]; then
        case "${D}CS_V6" in
          unproven) echo "TTL_OWN family=v6 state=unproven action=keep reason=ownership_unproven" ;;
          *) echo "TTL_OWN family=v6 state=${D}CS_V6 action=keep reason=chain_state_not_ours" ;;
        esac
      fi
      echo "TTL_TRY action=skip_all reason=family_not_owned ${D}NOT_OWNED"
    else
      VARIANT=uplink
      # --- v4 ---
      # iter54 §6.1: «нашим» считается ТОЛЬКО доказанно помеченное состояние (`ours`).
      # Немаркированная цепь — не наша: её не трогаем и НЕ считаем уже применённой.
      drop_out4=${D}(drop_family iptables "${D}RULE4" v4); echo "${D}drop_out4"
      # iter50 §5.1(3): если своё снять НЕ удалось (partial/unknown/collision/skip),
      # безусловно продолжать -N/-A нельзя — рядом со старым правилом появилось бы второе,
      # а «слепой rollback» чужого состояния запрещён. Явный отказ с причиной.
      case "${D}drop_out4" in
        *:partial*|*:unknown*|*:collision*|*:skip*) echo "TTL_TRY action=stop reason=v4_own_not_removed"; TTL_STOP=1 ;;
      esac
      if [ "${D}TTL_STOP" = "0" ]; then
      # iter55 §6.2: rc создания цепи ПРОВЕРЯЕТСЯ. Раньше `-N` игнорировался: если цепь уже
      # существовала (конкурент создал одноимённую чужую), следующий `-A` дописывал правило в
      # ЧУЖОЙ объект. Теперь дописывать можно только в СВОЮ доказанную цепь.
      _gen_ok || exit 90
      iptables -w 5 -t mangle -N "${D}OUR" 2>/dev/null; rc_n=${D}?
      if [ "${D}rc_n" = "0" ]; then TOUCHED_v4=yes; fi
      if [ "${D}rc_n" = "0" ]; then
        # rc=0 is not proof by itself: require the created chain declaration in readback,
        # then persist and reread family-specific creation evidence before adding any rule.
        if [ "${D}(chain_state iptables "${D}RULE4")" = "empty" ] && mark_family_owned v4 created; then
          echo "TTL_OWNMARK write=ok chain=${D}OUR gen=${D}OWN_GEN family=v4 readback=ok"
          if [ "${D}COMMENT_OK" = "0" ]; then NAMED_OWN_V4=1; NAMED_OWN=1; fi
        else
          echo "TTL_OWNMARK write=failed family=v4 action=stop chain_retained=empty"
          echo "TTL_TRY action=stop reason=ownmark_not_persisted family=v4 " \
            "note=\"цепь сохранена без правил: создание не подтверждено\""
          TTL_STOP=1
        fi
      fi
      if [ "${D}rc_n" != "0" ]; then
        st_n=${D}(chain_state iptables "${D}RULE4")
        case "${D}st_n" in
          ours|ours_named)
            echo "TTL_ADD family=v4 chain=${D}OUR action=reuse reason=chain_exists_ours state=${D}st_n" ;;
          empty_owned)
            echo "TTL_ADD family=v4 chain=${D}OUR action=reuse reason=verified_empty_chain_creation_marker state=${D}st_n" ;;
          *)
            echo "TTL_TRY action=stop reason=chain_exists_not_ours family=v4 state=${D}st_n rc_n=${D}rc_n " \
              "note=\"цепь с нашим именем уже существует и не доказана как наша: правило не дописывается\""
            TTL_STOP=1 ;;
        esac
      fi
      if [ "${D}TTL_STOP" = "0" ]; then
      # shellcheck disable=SC2086
      _gen_ok || exit 90
      iptables -w 5 -t mangle -A "${D}OUR" ${D}MARK_ARGS -j TTL --ttl-set 65 2>&1
      rc_a=${D}?; echo "TTL_ADD family=v4 chain=${D}OUR marker=${D}COMMENT_OK rc=${D}rc_a"
      _gen_ok || exit 90
      iptables -w 5 -t mangle -A POSTROUTING -o "${D}UPLINK" ${D}MARK_ARGS -j "${D}OUR" 2>&1
      rc_j=${D}?; echo "TTL_ADD family=v4 jump scope=\"-o ${D}UPLINK\" rc=${D}rc_j"
      # iter56 §8: учёт КАЖДОГО успешного действия, а не только создания цепи. Раньше
      # TOUCHED_v4 поднимался лишь при `-N` rc=0: правило, добавленное в УЖЕ СУЩЕСТВУЮЩУЮ свою
      # цепь (rc_n≠0, -A rc=0), считалось «ничего не меняли», и откат при последующем сбое не
      # выполнялся — на устройстве оставалось живое правило при отчёте «не изменяли».
      if [ "${D}rc_n" = "0" ] || [ "${D}rc_a" = "0" ] || [ "${D}rc_j" = "0" ]; then TOUCHED_v4=yes; fi
      fi
      fi
      # --- v6 ---
      if [ "${D}V6_SUPPORTED" = "1" ] && [ "${D}TTL_STOP" = "0" ]; then
        drop_out6=${D}(drop_family ip6tables "${D}RULE6" v6); echo "${D}drop_out6"
        case "${D}drop_out6" in
          *:partial*|*:unknown*|*:collision*|*:skip*) echo "TTL_TRY action=stop reason=v6_own_not_removed"; TTL_STOP=1 ;;
        esac
      fi
      if [ "${D}V6_SUPPORTED" = "1" ] && [ "${D}TTL_STOP" = "0" ]; then
        _gen_ok || exit 90
        ip6tables -w 5 -t mangle -N "${D}OUR" 2>/dev/null; rc_n6=${D}?
        if [ "${D}rc_n6" = "0" ]; then TOUCHED_v6=yes; fi
        if [ "${D}rc_n6" = "0" ]; then
          if [ "${D}(chain_state ip6tables "${D}RULE6")" = "empty" ] && mark_family_owned v6 created; then
            echo "TTL_OWNMARK write=ok chain=${D}OUR gen=${D}OWN_GEN family=v6 readback=ok"
            if [ "${D}COMMENT_OK" = "0" ]; then NAMED_OWN_V6=1; NAMED_OWN=1; fi
          else
            echo "TTL_OWNMARK write=failed family=v6 action=stop chain_retained=empty"
            echo "TTL_TRY action=stop reason=ownmark_not_persisted family=v6 " \
              "note=\"цепь сохранена без правил: создание не подтверждено\""
            TTL_STOP=1
          fi
        fi
        if [ "${D}rc_n6" != "0" ]; then
          st_n6=${D}(chain_state ip6tables "${D}RULE6")
          case "${D}st_n6" in
            ours|ours_named)
              echo "TTL_ADD family=v6 chain=${D}OUR action=reuse reason=chain_exists_ours state=${D}st_n6" ;;
            empty_owned)
              echo "TTL_ADD family=v6 chain=${D}OUR action=reuse reason=verified_empty_chain_creation_marker state=${D}st_n6" ;;
            *)
              echo "TTL_TRY action=stop reason=chain_exists_not_ours family=v6 state=${D}st_n6 rc_n=${D}rc_n6"
              TTL_STOP=1 ;;
          esac
        fi
        if [ "${D}TTL_STOP" = "0" ]; then
        # shellcheck disable=SC2086
        _gen_ok || exit 90
        ip6tables -w 5 -t mangle -A "${D}OUR" ${D}MARK_ARGS -j HL --hl-set 65 2>&1
        rc_a6=${D}?; echo "TTL_ADD family=v6 chain=${D}OUR marker=${D}COMMENT_OK rc=${D}rc_a6"
        _gen_ok || exit 90
        ip6tables -w 5 -t mangle -A POSTROUTING -o "${D}UPLINK" ${D}MARK_ARGS -j "${D}OUR" 2>&1
        rc_j6=${D}?; echo "TTL_ADD family=v6 jump scope=\"-o ${D}UPLINK\" rc=${D}rc_j6"
        # Record any actual family mutation for partial-apply rollback decisions.
        if [ "${D}rc_n6" = "0" ] || [ "${D}rc_a6" = "0" ] || [ "${D}rc_j6" = "0" ]; then TOUCHED_v6=yes; fi
        fi
      fi
      # Apply rc is advisory; a fresh full-table readback is mandatory. Any rc=0 mismatch
      # or partial family causes a rollback attempt through the same exact ownership gates.
      need_rb=no
      if [ "${D}TOUCHED_v4" = "yes" ]; then
        [ "${D}rc_a" != "0" ] && need_rb=yes
        [ "${D}rc_j" != "0" ] && need_rb=yes
        readback_is_applied iptables v4 || need_rb=yes
      fi
      if [ "${D}TOUCHED_v6" = "yes" ]; then
        [ "${D}rc_a6" != "0" ] && need_rb=yes
        [ "${D}rc_j6" != "0" ] && need_rb=yes
        readback_is_applied ip6tables v6 || need_rb=yes
      fi
      if [ "${D}TTL_STOP" = "1" ] && \
         { [ "${D}TOUCHED_v4" = "yes" ] || [ "${D}TOUCHED_v6" = "yes" ]; }; then
        need_rb=yes
        echo "TTL_TRY action=stop reason=partial_after_stop v4=${D}TOUCHED_v4 v6=${D}TOUCHED_v6"
      fi

      if [ "${D}need_rb" = "yes" ]; then
        echo "TTL_ROLLBACK reason=incomplete rc4=${D}{rc_a:-n}/${D}{rc_j:-n} rc6=${D}{rc_a6:-n}/${D}{rc_j6:-n}"
        if [ "${D}TOUCHED_v6" = "yes" ]; then
          rb_drop6=${D}(drop_family ip6tables "${D}RULE6" v6)
          echo "${D}rb_drop6"
          echo "TTL_ROLLBACK family=v6 action=drop_owned chain_retained=yes"
          TOUCHED_v6=no
        fi
        if [ "${D}TOUCHED_v4" = "yes" ]; then
          rb_drop4=${D}(drop_family iptables "${D}RULE4" v4)
          echo "${D}rb_drop4"
          echo "TTL_ROLLBACK family=v4 action=drop_owned chain_retained=yes"
          TOUCHED_v4=no
        fi

        rb4=${D}(readback_fields iptables v4)
        rb4_owner=${D}(readback_value "${D}rb4" snapshot_owner_v4)
        rb4_state=${D}rb4_owner
        [ "${D}rb4_owner" = "owned" ] && rb4_state=ours
        rb4_jumps=${D}(readback_value "${D}rb4" jump_count_v4)
        rb4_read_rc=1; [ "${D}(readback_value "${D}rb4" snapshot_read_v4)" = "ok" ] && rb4_read_rc=0
        rb6_state=unsupported; rb6_jumps=0; rb6_read_rc=0
        if [ "${D}V6_SUPPORTED" = "1" ]; then
          rb6=${D}(readback_fields ip6tables v6)
          rb6_owner=${D}(readback_value "${D}rb6" snapshot_owner_v6)
          rb6_state=${D}rb6_owner
          [ "${D}rb6_owner" = "owned" ] && rb6_state=ours
          rb6_jumps=${D}(readback_value "${D}rb6" jump_count_v6)
          rb6_read_rc=1; [ "${D}(readback_value "${D}rb6" snapshot_read_v6)" = "ok" ] && rb6_read_rc=0
        fi
        echo "TTL_ROLLBACK_VERIFY v4_chain=${D}rb4_state v4_jumps=${D}rb4_jumps v4_read_rc=${D}rb4_read_rc " \
          "v6_chain=${D}rb6_state v6_jumps=${D}rb6_jumps v6_read_rc=${D}rb6_read_rc"
        if readback_is_off iptables v4 && \
           { [ "${D}V6_SUPPORTED" != "1" ] || readback_is_off ip6tables v6; }; then
          VARIANT=none
          ROLLED_BACK=yes
          echo "TTL_ROLLBACK result=proved v4_chain=${D}rb4_state v4_jumps=${D}rb4_jumps v6_chain=${D}rb6_state v6_jumps=${D}rb6_jumps"
        else
          VARIANT=none
          ROLLED_BACK=no
          echo "TTL_ROLLBACK result=unproven v4_chain=${D}rb4_state v4_jumps=${D}rb4_jumps v6_chain=${D}rb6_state v6_jumps=${D}rb6_jumps action=keep"
        fi
      fi
    fi
  fi
else
  VARIANT=none
  drop_out4=${D}(drop_family iptables "${D}RULE4" v4); echo "${D}drop_out4"
  if [ "${D}V6_SUPPORTED" = "1" ]; then
    drop_out6=${D}(drop_family ip6tables "${D}RULE6" v6); echo "${D}drop_out6"
  fi
fi

report_foreign
legacy_chain_report

# ---------- final authoritative snapshot (one full -S read per family) ----------
READBACK_FIELDS_V4=${D}(readback_fields iptables v4)
READBACK_FIELDS_V6="snapshot_read_v6=unsupported snapshot_owner_v6=unknown rule_count_v6=0 rule_sig_v6=none jump_count_v6=0 expected_jump_count_v6=0 jump_sig_v6=none refs_out_v6=0 refs_any_v6=0"
if [ "${D}V6_SUPPORTED" = "1" ]; then READBACK_FIELDS_V6=${D}(readback_fields ip6tables v6); fi

RB_READ_V4=${D}(readback_value "${D}READBACK_FIELDS_V4" snapshot_read_v4)
RB_OWNER_V4=${D}(readback_value "${D}READBACK_FIELDS_V4" snapshot_owner_v4)
RB_BASIS_V4=${D}(readback_value "${D}READBACK_FIELDS_V4" snapshot_owner_basis_v4)
RB_RULES_V4=${D}(readback_value "${D}READBACK_FIELDS_V4" rule_count_v4)
RB_JUMPS_V4=${D}(readback_value "${D}READBACK_FIELDS_V4" jump_count_v4)
RB_EXPECTED_V4=${D}(readback_value "${D}READBACK_FIELDS_V4" expected_jump_count_v4)
RB_REFS_OUT_V4=${D}(readback_value "${D}READBACK_FIELDS_V4" refs_out_v4)
RB_REFS_ANY_V4=${D}(readback_value "${D}READBACK_FIELDS_V4" refs_any_v4)

RB_READ_V6=unsupported; RB_OWNER_V6=unknown; RB_BASIS_V6=none
RB_RULES_V6=0; RB_JUMPS_V6=0; RB_EXPECTED_V6=0; RB_REFS_OUT_V6=0; RB_REFS_ANY_V6=0
if [ "${D}V6_SUPPORTED" = "1" ]; then
  RB_READ_V6=${D}(readback_value "${D}READBACK_FIELDS_V6" snapshot_read_v6)
  RB_OWNER_V6=${D}(readback_value "${D}READBACK_FIELDS_V6" snapshot_owner_v6)
  RB_BASIS_V6=${D}(readback_value "${D}READBACK_FIELDS_V6" snapshot_owner_basis_v6)
  RB_RULES_V6=${D}(readback_value "${D}READBACK_FIELDS_V6" rule_count_v6)
  RB_JUMPS_V6=${D}(readback_value "${D}READBACK_FIELDS_V6" jump_count_v6)
  RB_EXPECTED_V6=${D}(readback_value "${D}READBACK_FIELDS_V6" expected_jump_count_v6)
  RB_REFS_OUT_V6=${D}(readback_value "${D}READBACK_FIELDS_V6" refs_out_v6)
  RB_REFS_ANY_V6=${D}(readback_value "${D}READBACK_FIELDS_V6" refs_any_v6)
fi

rb_chain_state() {
  rbc_owner=${D}1; rbc_basis=${D}2; rbc_rules=${D}3
  case "${D}rbc_owner" in
    owned)
      if [ "${D}rbc_basis" = "device_creation_marker_exact_rule" ]; then echo ours_named
      elif [ "${D}rbc_rules" -gt 1 ] 2>/dev/null; then echo ours_duplicate
      else echo ours; fi ;;
    absent|empty|empty_owned|collision|unproven|unknown) echo "${D}rbc_owner" ;;
    *) echo unknown ;;
  esac
}
CS2_V4=${D}(rb_chain_state "${D}RB_OWNER_V4" "${D}RB_BASIS_V4" "${D}RB_RULES_V4")
CS2_V6=none
[ "${D}V6_SUPPORTED" = "1" ] && CS2_V6=${D}(rb_chain_state "${D}RB_OWNER_V6" "${D}RB_BASIS_V6" "${D}RB_RULES_V6")
READ_V4=${D}RB_READ_V4; [ "${D}READ_V4" = "ok" ] || READ_V4=failed
READ_V6=${D}RB_READ_V6
[ "${D}V6_SUPPORTED" = "1" ] && { [ "${D}READ_V6" = "ok" ] || READ_V6=failed; }
J4=${D}RB_JUMPS_V4; J6=${D}RB_JUMPS_V6
REFS_OUT4=${D}RB_REFS_OUT_V4; REFS_ANY4=${D}RB_REFS_ANY_V4
REFS_OUT6=${D}RB_REFS_OUT_V6; REFS_ANY6=${D}RB_REFS_ANY_V6
if [ "${D}READ_V4" != "ok" ] || { [ "${D}V6_SUPPORTED" = "1" ] && [ "${D}READ_V6" != "ok" ]; }; then
  echo "TTL_REF_READ result=failed refs_out4=${D}REFS_OUT4 refs_any4=${D}REFS_ANY4 refs_out6=${D}REFS_OUT6 refs_any6=${D}REFS_ANY6 action=none"
fi
if [ "${D}REFS_OUT4" != "0" ] || [ "${D}REFS_OUT6" != "0" ]; then
  echo "TTL_REF_FOREIGN refs_out4=${D}REFS_OUT4 refs_out6=${D}REFS_OUT6 note=\"reference exists outside the exact expected scoped jump\""
fi
ALL_V4=${D}(count_ttl_rules iptables 'ttl-set')
ALL_V6=0; [ "${D}V6_SUPPORTED" = "1" ] && ALL_V6=${D}(count_ttl_rules ip6tables 'hl-set')
FOREIGN_V4=${D}ALL_V4
FOREIGN_V6=${D}ALL_V6

OWN_OK_V4=no
case "${D}CS2_V4" in ours|ours_named|ours_duplicate) OWN_OK_V4=yes ;; esac
OWN_OK_V6=no
case "${D}CS2_V6" in ours|ours_named|ours_duplicate) OWN_OK_V6=yes ;; esac
OWN_V4=0; [ "${D}OWN_OK_V4" = "yes" ] && OWN_V4=1; [ "${D}READ_V4" != "ok" ] && OWN_V4=-1
OWN_V6=0; [ "${D}OWN_OK_V6" = "yes" ] && OWN_V6=1
[ "${D}V6_SUPPORTED" = "1" ] && [ "${D}READ_V6" != "ok" ] && OWN_V6=-1
RULE_TTL=-1; [ "${D}OWN_V4" = "1" ] && [ "${D}RB_RULES_V4" -gt 0 ] 2>/dev/null && RULE_TTL=65
RULE_HL=-1; [ "${D}OWN_V6" = "1" ] && [ "${D}RB_RULES_V6" -gt 0 ] 2>/dev/null && RULE_HL=65

OWNER_TRACE_V4=${D}(ownership_trace_fields v4 "${D}CS2_V4")
OWNER_TRACE_V6=${D}(ownership_trace_fields v6 "${D}CS2_V6")
echo "TTL_RULE_READBACK phase=final chain=${D}OUR token_id=${D}OWN_GEN apply_gen=${D}APPLY_GEN " \
  "state_v4=${D}CS2_V4 state_v6=${D}CS2_V6 ${D}OWNER_TRACE_V4 ${D}OWNER_TRACE_V6 " \
  "${D}READBACK_FIELDS_V4 ${D}READBACK_FIELDS_V6"

# Success uses this single final snapshot, not mutation rc or earlier independent counts.
VERIFY_V4=FAIL
if [ "${D}READ_V4" != "ok" ]; then VERIFY_V4=UNKNOWN
elif [ "${D}RB_OWNER_V4" = "collision" ] || [ "${D}RB_OWNER_V4" = "unproven" ]; then VERIFY_V4=COLLISION
elif [ "${D}ENABLE" = "1" ] && [ "${D}RB_OWNER_V4" = "absent" ] && [ "${D}TOUCHED_v4" != "yes" ]; then VERIFY_V4=NOT_APPLIED
elif [ "${D}ENABLE" = "1" ]; then
  if [ "${D}RB_OWNER_V4" = "owned" ] && [ "${D}RB_RULES_V4" = "1" ] && \
     [ "${D}RB_JUMPS_V4" = "1" ] && [ "${D}RB_EXPECTED_V4" = "1" ] && \
     [ "${D}RB_REFS_OUT_V4" = "0" ] && [ "${D}RB_REFS_ANY_V4" = "1" ]; then VERIFY_V4=OK; fi
else
  if { [ "${D}RB_OWNER_V4" = "absent" ] || [ "${D}RB_OWNER_V4" = "empty_owned" ] || [ "${D}RB_OWNER_V4" = "empty" ]; } && \
     [ "${D}RB_RULES_V4" = "0" ] && [ "${D}RB_JUMPS_V4" = "0" ] && [ "${D}RB_REFS_ANY_V4" = "0" ]; then VERIFY_V4=OFF_OK; fi
fi
VERIFY_V6=SKIPPED
if [ "${D}V6_SUPPORTED" = "1" ]; then
  VERIFY_V6=FAIL
  if [ "${D}READ_V6" != "ok" ]; then VERIFY_V6=UNKNOWN
  elif [ "${D}RB_OWNER_V6" = "collision" ] || [ "${D}RB_OWNER_V6" = "unproven" ]; then VERIFY_V6=COLLISION
  elif [ "${D}ENABLE" = "1" ] && [ "${D}RB_OWNER_V6" = "absent" ] && [ "${D}TOUCHED_v6" != "yes" ]; then VERIFY_V6=NOT_APPLIED
  elif [ "${D}ENABLE" = "1" ]; then
    if [ "${D}RB_OWNER_V6" = "owned" ] && [ "${D}RB_RULES_V6" = "1" ] && \
       [ "${D}RB_JUMPS_V6" = "1" ] && [ "${D}RB_EXPECTED_V6" = "1" ] && \
       [ "${D}RB_REFS_OUT_V6" = "0" ] && [ "${D}RB_REFS_ANY_V6" = "1" ]; then VERIFY_V6=OK; fi
  else
    if { [ "${D}RB_OWNER_V6" = "absent" ] || [ "${D}RB_OWNER_V6" = "empty_owned" ] || [ "${D}RB_OWNER_V6" = "empty" ]; } && \
       [ "${D}RB_RULES_V6" = "0" ] && [ "${D}RB_JUMPS_V6" = "0" ] && [ "${D}RB_REFS_ANY_V6" = "0" ]; then VERIFY_V6=OFF_OK; fi
  fi
fi

SCOPE_UPLINK_ONLY=no
SCOPED=no
if [ "${D}READ_V4" = "ok" ] && [ "${D}RB_JUMPS_V4" = "1" ] && \
   [ "${D}RB_EXPECTED_V4" = "1" ] && [ "${D}REFS_OUT4" = "0" ] && [ -n "${D}UPLINK" ]; then
  SCOPE_UPLINK_ONLY=yes
  SCOPED=yes
fi
if [ "${D}ENABLE" = "1" ] && [ -z "${D}UPLINK" ]; then
  echo "TTL_SCOPE result=failed scoped=no uplink_only=no uplink=none expected_jumps=${D}RB_EXPECTED_V4 reason=no_uplink"
else
  echo "TTL_SCOPE result=${D}([ "${D}SCOPED" = "yes" ] && echo scoped || echo unscoped)" \
    "scoped=${D}SCOPED uplink_only=${D}SCOPE_UPLINK_ONLY uplink=${D}{UPLINK:-none} " \
    "jumps=${D}J4 expected_jumps=${D}RB_EXPECTED_V4 refs_out=${D}REFS_OUT4"
fi

if [ "${D}ENABLE" = "0" ]; then
  if [ "${D}VERIFY_V4" = "UNKNOWN" ] || [ "${D}VERIFY_V6" = "UNKNOWN" ]; then
    # Отказ чтения ≠ «правил нет»: снятие НЕ подтверждено.
    echo "TTL_OFF own_v4=${D}OWN_V4 own_v6=${D}OWN_V6 result=UNKNOWN reason=read_failed read_v4=${D}READ_V4 read_v6=${D}{READ_V6} refs_out4=${D}REFS_OUT4 refs_any4=${D}REFS_ANY4 refs_out6=${D}REFS_OUT6 refs_any6=${D}REFS_ANY6"
  elif [ "${D}VERIFY_V4" = "OFF_OK" ] && { [ "${D}VERIFY_V6" = "OFF_OK" ] || [ "${D}VERIFY_V6" = "SKIPPED" ]; }; then
    if [ "${D}FOREIGN_V4" = "0" ] && [ "${D}FOREIGN_V6" = "0" ]; then
      echo "TTL_OFF own_v4=0 own_v6=0 foreign_v4=${D}FOREIGN_V4 foreign_v6=${D}FOREIGN_V6 result=OK v6=${D}{VERIFY_V6}"
    else
      echo "TTL_OFF own_v4=0 own_v6=0 foreign_v4=${D}FOREIGN_V4 foreign_v6=${D}FOREIGN_V6 result=PARTIAL reason=foreign_rules_remain"
    fi
  elif [ "${D}VERIFY_V4" = "COLLISION" ] || [ "${D}VERIFY_V6" = "COLLISION" ]; then
    echo "TTL_OFF own_v4=${D}OWN_V4 own_v6=${D}OWN_V6 result=PARTIAL reason=foreign_chain_collision action=keep"
  elif [ "${D}REFS_ANY4" != "0" ] || [ "${D}REFS_ANY6" != "0" ]; then
    # iter53 §8.1: цепочку нельзя ни чистить, ни удалять, пока на неё ссылаются из других мест —
    # иначе сломается ЧУЖОЕ поведение. Это не «снято» и не «сломалось»: честный PARTIAL с причиной.
    echo "TTL_OFF own_v4=${D}OWN_V4 own_v6=${D}OWN_V6 foreign_v4=${D}FOREIGN_V4 foreign_v6=${D}FOREIGN_V6 result=PARTIAL reason=referenced_elsewhere action=keep refs_out4=${D}REFS_OUT4 refs_any4=${D}REFS_ANY4 refs_out6=${D}REFS_OUT6 refs_any6=${D}REFS_ANY6"
  fi
fi

echo "TTL_V4=${D}OWN_V4 TTL_V6=${D}OWN_V6 OWN_V4=${D}OWN_V4 OWN_V6=${D}OWN_V6 OWN_J4=${D}J4 OWN_J6=${D}J6 FOREIGN_V4=${D}FOREIGN_V4 FOREIGN_V6=${D}FOREIGN_V6 VERIFY_V4=${D}VERIFY_V4 VERIFY_V6=${D}VERIFY_V6 CHAIN4=${D}CS2_V4 CHAIN6=${D}CS2_V6 READ_V4=${D}READ_V4 READ_V6=${D}READ_V6"

if [ "${D}ENABLE" = "2" ]; then
  VERDICT=CHECK_OWNER
elif [ "${D}ENABLE" = "1" ]; then
  if [ "${D}VERIFY_V4" = "UNKNOWN" ] || [ "${D}VERIFY_V6" = "UNKNOWN" ]; then VERDICT=READ_UNKNOWN
  elif [ "${D}VERIFY_V4" = "COLLISION" ] || [ "${D}VERIFY_V6" = "COLLISION" ]; then VERDICT=CHAIN_COLLISION
  elif [ "${D}ROLLED_BACK" = "yes" ]; then VERDICT=APPLY_FAILED
  # An unproven rollback is never reported as applied.
  elif [ "${D}TTL_STOP" = "1" ]; then VERDICT=OWN_LEFT_STOP
  elif [ "${D}REFS_OUT4" != "0" ] || [ "${D}REFS_OUT6" != "0" ]; then VERDICT=REF_ELSEWHERE
  elif [ "${D}VERIFY_V4" = "OK" ] && [ "${D}VERIFY_V6" = "OK" ] && [ "${D}SCOPE_UPLINK_ONLY" = "yes" ]; then VERDICT=SCOPED_OK
  elif [ "${D}VERIFY_V4" = "OK" ] && [ "${D}VERIFY_V6" = "SKIPPED" ] && [ "${D}SCOPE_UPLINK_ONLY" = "yes" ]; then VERDICT=SCOPED_V4_ONLY
  elif [ "${D}VERIFY_V4" = "NOT_APPLIED" ] || [ "${D}VERIFY_V6" = "NOT_APPLIED" ]; then VERDICT=NOT_APPLIED
  else VERDICT=CHECK_OWNER; fi
else
  if [ "${D}VERIFY_V4" = "UNKNOWN" ] || [ "${D}VERIFY_V6" = "UNKNOWN" ]; then VERDICT=READ_UNKNOWN
  elif [ "${D}VERIFY_V4" = "OFF_OK" ] && { [ "${D}VERIFY_V6" = "OFF_OK" ] || [ "${D}VERIFY_V6" = "SKIPPED" ]; }; then
    if [ "${D}FOREIGN_V4" = "0" ] && [ "${D}FOREIGN_V6" = "0" ]; then VERDICT=OFF_OK; else VERDICT=OFF_OWN_FOREIGN_LEFT; fi
  elif [ "${D}VERIFY_V4" = "COLLISION" ] || [ "${D}VERIFY_V6" = "COLLISION" ]; then VERDICT=CHAIN_COLLISION
  elif [ "${D}REFS_ANY4" != "0" ] || [ "${D}REFS_ANY6" != "0" ]; then VERDICT=REF_ELSEWHERE
  else VERDICT=CHECK_OWNER; fi
fi

echo "TTL_CHECK: rule_v4=${D}{RULE_TTL:-none} rule_v6=${D}{RULE_HL:-none} real=UNKNOWN expected=65 src=${D}{SRC_IP:-unknown} dst=1.1.1.1 iface=${D}{UPLINK:-none} method=rules_not_wire reason=wire_not_measured jumps_v4=${D}J4 jumps_v6=${D}J6 chain_v4=${D}CS2_V4 chain_v6=${D}CS2_V6 ARROW ${D}VERDICT"
echo "TTL_RESULT rule_v4=${D}{RULE_TTL:-none} rule_v6=${D}{RULE_HL:-none} verify_v4=${D}VERIFY_V4 verify_v6=${D}VERIFY_V6 wire_v4=not_measured enable=${D}ENABLE scoped=${D}SCOPED uplink=${D}{UPLINK:-none} variant=${D}VARIANT own_chain=${D}OUR own_token=${D}OWN_GEN apply_gen=${D}APPLY_GEN foreign_v4=${D}FOREIGN_V4 foreign_v6=${D}FOREIGN_V6 chain_v4=${D}CS2_V4 chain_v6=${D}CS2_V6 read_v4=${D}READ_V4 read_v6=${D}{READ_V6} refs_out4=${D}REFS_OUT4 refs_any4=${D}REFS_ANY4 refs_out6=${D}REFS_OUT6 refs_any6=${D}REFS_ANY6"
echo '=== TTL_SCRIPT end ==='
""".trimIndent()
            .replace("ARROW", "\u2192")
            .replace("@ENABLE_VALUE@", enableBit)
            .replace("@OUR_CHAIN@", safeChain)
            .replace("@LEGACY_CHAIN@", safeLegacy)
            .replace("@REGISTRY_UNKNOWN@", if (registryUnknown) "1" else "0")
            .replace("@OWN_GEN@", safeGen)
            .replace("@APPLY_GEN@", safeGuard.ifEmpty { "none" })
            .replace("@RULE_V4@", RULE_V4)
            .replace("@RULE_V6@", RULE_V6)
    }

    /** Скрипт стартовой санации (boot / приложение стартовало): снять только своё. */
    fun sanitizeScript(): String = build(false)
}
