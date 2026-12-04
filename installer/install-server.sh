#!/usr/bin/env bash
# PanksVPN: автоустановщик сервера (панель 3x-ui PanksVPN + сертификат + заглушка).
#
# Запуск вручную (спросит всё сам):
#   bash <(curl -Ls https://raw.githubusercontent.com/PanksNotDead/PanksVPN-Suite/main/installer/install-server.sh)
# Запуск из админского приложения: параметры приходят переменными окружения
# PANKS_* (см. ниже), вопросов не задаётся.
#
# Что делает:
#   1. обновляет систему без интерактивных вопросов;
#   2. ставит nginx-заглушку на 127.0.0.1:8000 (ваш HTML или стандартная страница);
#   3. ставит панель PanksVPN (форк 3x-ui) на выбранный порт и получает
#      сертификат Let's Encrypt на домен (панель и подписка — по домену, не по IP);
#   4. создаёт подключение VLESS · RAW · TLS на 443 с fallback на заглушку;
#   5. включает подписку на домене, прописывает соседние серверы;
#   6. добавляет пользователей (новых или перенесённых с других серверов);
#   7. открывает в фаерволе только нужные порты (SSH не трогает).
# В конце печатает строку PANKS_RESULT {...} с данными для админки.
set -Eeuo pipefail

REPO="PanksNotDead/PanksVPN-Suite"
RAW="https://raw.githubusercontent.com/${REPO}/main"

red='\033[0;31m'; green='\033[0;32m'; yellow='\033[0;33m'; plain='\033[0m'
info() { echo -e "${green}[PanksVPN]${plain} $*"; }
warn() { echo -e "${yellow}[PanksVPN]${plain} $*"; }
die() { echo -e "${red}[PanksVPN] Ошибка:${plain} $*" >&2; echo "PANKS_RESULT {\"ok\":false,\"error\":$(json_str "$*")}"; exit 1; }
json_str() { python3 -c 'import json,sys; print(json.dumps(sys.argv[1]))' "$1"; }

[[ $EUID -eq 0 ]] || die "запустите от root"
command -v apt-get > /dev/null || die "поддерживаются Debian и Ubuntu"

INTERACTIVE=1
[[ "${PANKS_NONINTERACTIVE:-0}" == "1" || ! -t 0 ]] && INTERACTIVE=0

ask() { # ask VAR "Вопрос" "по умолчанию"
    local __var="$1" __q="$2" __def="${3:-}" __ans=""
    if [[ -n "${!__var:-}" ]]; then return; fi
    if [[ $INTERACTIVE -eq 1 ]]; then
        read -rp "$__q${__def:+ [$__def]}: " __ans
    fi
    printf -v "$__var" '%s' "${__ans:-$__def}"
}

# ---------- Параметры ----------
SERVER_IP="$(curl -4fsS --max-time 8 https://api.ipify.org 2> /dev/null || hostname -I | awk '{print $1}')"
info "IP сервера: ${SERVER_IP}"
ask PANKS_DOMAIN "Домен сервера (A-запись должна указывать на ${SERVER_IP})" ""
ask PANKS_PANEL_PORT "Порт панели" "$(shuf -i 20000-60000 -n 1)"
ask PANKS_SUB_PORT "Порт подписки" "2096"
ask PANKS_REMARK "Название подключения (например 🇵🇱Poland)" "PanksVPN"
ask PANKS_TRAFFIC_GB "Лимит трафика подключения, ГБ (0 — без лимита)" "5120"
ask PANKS_RESET_DAY "День ежемесячного сброса трафика (1–31)" "24"
ask PANKS_ACME_EMAIL "E-mail для Let's Encrypt (можно пусто)" ""
ask PANKS_SITE_HTML "Путь к HTML-файлу сайта-заглушки на сервере (пусто — стандартная страница)" ""

DOMAIN="${PANKS_DOMAIN,,}"; DOMAIN="${DOMAIN// /}"
[[ "$DOMAIN" =~ ^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,}$ ]] || die "некорректный домен: '${PANKS_DOMAIN}'"
PANEL_PORT="${PANKS_PANEL_PORT}"; SUB_PORT="${PANKS_SUB_PORT}"
for p in "$PANEL_PORT" "$SUB_PORT"; do
    [[ "$p" =~ ^[0-9]+$ && $p -ge 1024 && $p -le 65535 ]] || die "порт должен быть 1024–65535: $p"
done
[[ "$PANEL_PORT" != "$SUB_PORT" ]] || die "порты панели и подписки должны отличаться"
[[ "$PANKS_TRAFFIC_GB" =~ ^[0-9]+$ ]] || die "лимит трафика — целое число ГБ"
[[ "$PANKS_RESET_DAY" =~ ^[0-9]+$ && $PANKS_RESET_DAY -ge 1 && $PANKS_RESET_DAY -le 31 ]] || die "день сброса 1–31"

# Домен должен указывать на этот сервер, иначе Let's Encrypt не выдаст сертификат.
DOMAIN_IP="$(getent ahostsv4 "$DOMAIN" 2> /dev/null | awk 'NR==1{print $1}')"
if [[ -n "$SERVER_IP" && "$DOMAIN_IP" != "$SERVER_IP" ]]; then
    die "домен ${DOMAIN} указывает на '${DOMAIN_IP:-нет записи}', а сервер — ${SERVER_IP}. Исправьте A-запись и повторите"
fi

# ---------- 1. Система ----------
info "Обновляю систему (без вопросов)…"
export DEBIAN_FRONTEND=noninteractive
apt-get update -y
apt-get -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold upgrade -y
apt-get install -y curl socat nginx jq python3 ca-certificates ufw

# ---------- 2. Заглушка nginx на 127.0.0.1:8000 ----------
info "Настраиваю сайт-заглушку на 127.0.0.1:8000…"
cat > /etc/nginx/sites-available/default <<'NGINX'
# PanksVPN: сайт-заглушка. Доступен только локально — его показывает VLESS
# (fallback) посетителям https://домен/, отдельный порт наружу не открыт.
server {
    listen 127.0.0.1:8000 default_server;
    root /var/www/html;
    index index.html index.htm index.nginx-debian.html;
    server_name _;
    server_tokens off;
    location / {
        try_files $uri $uri/ =404;
    }
}
NGINX
ln -sf /etc/nginx/sites-available/default /etc/nginx/sites-enabled/default
mkdir -p /var/www/html
if [[ -n "${PANKS_SITE_HTML}" ]]; then
    [[ -s "${PANKS_SITE_HTML}" ]] || die "HTML-файл заглушки не найден: ${PANKS_SITE_HTML}"
    install -m 644 "${PANKS_SITE_HTML}" /var/www/html/index.html
fi
nginx -t
systemctl enable --now nginx
systemctl restart nginx

# ---------- 3. Панель + сертификат ----------
PANEL_USER="${PANKS_PANEL_USER:-$(tr -dc 'a-z0-9' < /dev/urandom | head -c 10)}"
PANEL_PASS="${PANKS_PANEL_PASS:-$(tr -dc 'A-Za-z0-9' < /dev/urandom | head -c 20)}"
WEB_BASE_PATH="${PANKS_WEB_BASE_PATH:-$(tr -dc 'A-Za-z0-9' < /dev/urandom | head -c 16)}"
info "Ставлю панель PanksVPN на порт ${PANEL_PORT} с сертификатом для ${DOMAIN}…"
installer="$(mktemp)"
curl -fsSL --retry 3 "${RAW}/panel/install.sh" -o "$installer" || die "не удалось скачать установщик панели"
XUI_NONINTERACTIVE=1 XUI_PANEL_PORT="$PANEL_PORT" XUI_USERNAME="$PANEL_USER" XUI_PASSWORD="$PANEL_PASS" \
    XUI_WEB_BASE_PATH="$WEB_BASE_PATH" XUI_SSL_MODE=domain XUI_DOMAIN="$DOMAIN" \
    XUI_ACME_EMAIL="${PANKS_ACME_EMAIL}" bash "$installer" ${PANKS_PANEL_VERSION:-} < /dev/null
rm -f "$installer"
[[ -f /etc/x-ui/install-result.env ]] || die "панель не сообщила результат установки"
# shellcheck disable=SC1091
. /etc/x-ui/install-result.env
TOKEN="${XUI_API_TOKEN:-}"
[[ -n "$TOKEN" ]] || die "панель не выдала API-токен"
CERT_DIR="/root/cert/${DOMAIN}"
[[ -s "${CERT_DIR}/fullchain.pem" && -s "${CERT_DIR}/privkey.pem" ]] || die "сертификат для ${DOMAIN} не получен (порт 80 должен быть свободен)"
API="https://${DOMAIN}:${PANEL_PORT}/${WEB_BASE_PATH%/}"
API="${API%/}/panel/api"

api() { # api METHOD PATH [JSON]
    local method="$1" path="$2" body="${3:-}" out
    for _ in 1 2 3 4 5 6 7 8 9 10; do
        if out=$(curl -fsS --max-time 20 -X "$method" "${API}${path}" \
            -H "Authorization: Bearer ${TOKEN}" -H 'Content-Type: application/json' \
            ${body:+--data "$body"} 2>&1); then
            if [[ "$(jq -r '.success // true' <<< "$out" 2> /dev/null)" == "false" ]]; then
                echo "$out" >&2; return 1
            fi
            echo "$out"; return 0
        fi
        sleep 3
    done
    echo "$out" >&2
    return 1
}

info "Жду запуска панели…"
api GET /server/status > /dev/null || die "панель не отвечает по ${API}"

# ---------- 4. Подписка на домене ----------
info "Включаю подписку https://${DOMAIN}:${SUB_PORT}/sub/…"
settings="$(api POST /setting/all)" || die "не удалось прочитать настройки панели"
new_settings="$(jq -c --arg d "$DOMAIN" --argjson p "$SUB_PORT" \
    --arg c "${CERT_DIR}/fullchain.pem" --arg k "${CERT_DIR}/privkey.pem" \
    --arg uri "https://${DOMAIN}:${SUB_PORT}/sub/" --arg t "$PANKS_REMARK" '
    .obj + {subEnable: true, subPort: $p, subPath: "/sub/", subDomain: $d,
            subCertFile: $c, subKeyFile: $k, subURI: $uri, subTitle: $t,
            webDomain: $d}' <<< "$settings")"
api POST /setting/update "$new_settings" > /dev/null || die "не удалось сохранить настройки подписки"

# ---------- 5. Подключение VLESS · RAW · TLS · fallback → заглушка ----------
info "Создаю подключение «${PANKS_REMARK}» (VLESS · RAW · TLS · 443)…"
inbound_settings='{"clients":[],"decryption":"none","encryption":"none","fallbacks":[{"dest":8000,"xver":0}]}'
stream_settings="$(jq -nc --arg d "$DOMAIN" --arg c "${CERT_DIR}/fullchain.pem" --arg k "${CERT_DIR}/privkey.pem" '{
    network: "tcp", security: "tls",
    tcpSettings: {acceptProxyProtocol: false, header: {type: "none"}},
    tlsSettings: {serverName: $d, minVersion: "1.2", maxVersion: "1.3", cipherSuites: "",
        rejectUnknownSni: false, disableSystemRoot: false, enableSessionResumption: false,
        alpn: ["http/1.1"],
        certificates: [{certificateFile: $c, keyFile: $k, ocspStapling: 0, oneTimeLoading: false, usage: "encipherment"}],
        settings: {allowInsecure: false, fingerprint: "chrome"}}}')"
sniffing='{"enabled":true,"destOverride":["http","tls","quic","fakedns"],"metadataOnly":false,"routeOnly":false}'
total_bytes=$(( PANKS_TRAFFIC_GB * 1024 * 1024 * 1024 ))
reset_mode="never"; [[ $PANKS_TRAFFIC_GB -gt 0 ]] && reset_mode="monthly"
inbound_json="$(jq -nc --arg r "$PANKS_REMARK" --arg s "$inbound_settings" --arg st "$stream_settings" \
    --arg sn "$sniffing" --argjson total "$total_bytes" --arg mode "$reset_mode" --argjson day "$PANKS_RESET_DAY" '{
    remark: $r, enable: true, listen: "", port: 443, protocol: "vless",
    settings: $s, streamSettings: $st, sniffing: $sn, total: $total, expiryTime: 0,
    trafficReset: $mode, trafficResetDay: $day, subSortIndex: 1}')"
inbound="$(api POST /inbounds/add "$inbound_json")" || die "не удалось создать подключение VLESS"
INBOUND_ID="$(jq -r '.obj.id' <<< "$inbound")"
[[ "$INBOUND_ID" =~ ^[0-9]+$ ]] || die "панель не вернула id подключения"

# ---------- 6. Пользователи ----------
# PANKS_USERS_JSON: [{"email":"ivan","id":"<uuid>","subId":"…","expiryTime":0,"group":"","enable":true}]
# Для первого сервера админка генерирует id/subId, для переноса — берёт их со
# старого сервера, чтобы у пользователя осталась та же подписка.
users_added=0
if [[ -n "${PANKS_USERS_JSON:-}" ]]; then
    count="$(jq 'length' <<< "$PANKS_USERS_JSON")" || die "PANKS_USERS_JSON — не JSON-массив"
    for ((i = 0; i < count; i++)); do
        client="$(jq -c --argjson i "$i" '.[$i] | {
            id: (.id // ""), email: .email, flow: "xtls-rprx-vision",
            subId: (.subId // ""), expiryTime: (.expiryTime // 0), enable: (.enable // true),
            group: (.group // ""), comment: (.comment // ""), limitIp: 0, totalGB: 0, tgId: ""}' <<< "$PANKS_USERS_JSON")"
        body="$(jq -nc --argjson c "$client" --argjson ib "$INBOUND_ID" '{client: $c, inboundIds: [$ib]}')"
        if api POST /clients/add "$body" > /dev/null; then
            users_added=$((users_added + 1))
        else
            warn "пользователь $(jq -r .email <<< "$client") не добавлен"
        fi
    done
fi

# ---------- 7. Соседние серверы ----------
# PANKS_PEERS: адреса подписок соседей, по одному на строку.
if [[ -n "${PANKS_PEERS:-}" ]]; then
    printf '%s\n' "${PANKS_PEERS}" | grep -E '^https://' > /etc/x-ui/panks-peers.txt || true
    chmod 644 /etc/x-ui/panks-peers.txt
fi

# ---------- 8. Фаервол ----------
info "Открываю порты 443, ${PANEL_PORT}, ${SUB_PORT} и 80 (продление сертификата)…"
ssh_port="$(ss -tlnp 2> /dev/null | awk '/sshd/ {sub(".*:", "", $4); print $4; exit}')"
ufw allow "${ssh_port:-22}/tcp" > /dev/null
for p in 80 443 "$PANEL_PORT" "$SUB_PORT"; do ufw allow "${p}/tcp" > /dev/null; done
ufw allow 443/udp > /dev/null
if [[ -n "${PANKS_EXTRA_PORTS:-}" ]]; then
    for p in ${PANKS_EXTRA_PORTS}; do ufw allow "$p" > /dev/null; done
fi
ufw --force enable > /dev/null

api POST /setting/restartPanel > /dev/null || true

info "Готово!"
echo "  Панель:   https://${DOMAIN}:${PANEL_PORT}/${WEB_BASE_PATH}"
echo "  Логин:    ${PANEL_USER}"
echo "  Пароль:   ${PANEL_PASS}"
echo "  Подписка: https://${DOMAIN}:${SUB_PORT}/sub/<subId>"
jq -nc --arg ip "$SERVER_IP" --arg d "$DOMAIN" --argjson pp "$PANEL_PORT" --argjson sp "$SUB_PORT" \
    --arg bp "$WEB_BASE_PATH" --arg u "$PANEL_USER" --arg p "$PANEL_PASS" --arg t "$TOKEN" \
    --argjson ib "$INBOUND_ID" --argjson n "$users_added" '{
    ok: true, ip: $ip, domain: $d, panelPort: $pp, subPort: $sp, webBasePath: $bp,
    username: $u, password: $p, apiToken: $t, inboundId: $ib, usersAdded: $n,
    panelUrl: ("https://" + $d + ":" + ($pp|tostring) + "/" + $bp),
    subBase: ("https://" + $d + ":" + ($sp|tostring) + "/sub/")}' | sed 's/^/PANKS_RESULT /'
