#!/usr/bin/env bash
# Give staging its Telegram bot (docs/TELEGRAM.md): asks for the token from @BotFather on this machine, without echoing
# it, and writes it over SSH stdin (never a command line) into the server's keycloak.env and backend.env, mode 600.
# On the server it generates TELEGRAM_WEBHOOK_SECRET once and sets TELEGRAM_APP_URL, then recreates Keycloak and the
# backend so they read the new environment; the backend registers the webhook and the menu button at start.
#
#   infra/staging/set-telegram-bot.sh [app-url]      default https://escrow-staging.rfh.et
#
# Rerun it to replace the token (for example after /revoke in @BotFather). DEPLOY_HOST defaults to escrow-staging.
set -euo pipefail

host=${DEPLOY_HOST:-escrow-staging}
app_url=${1:-https://escrow-staging.rfh.et}
[[ $app_url == https://* ]] || { echo "the app URL must be https" >&2; exit 1; }

read -rsp "Bot token from @BotFather (hidden): " token; echo
token=${token//[$'\t\r\n ']/}
if [[ ! $token =~ ^[0-9]{5,}:[A-Za-z0-9_-]{30,}$ ]]; then
    echo "That does not look like a bot token (digits, a colon, then 35 or so characters)." >&2
    exit 1
fi

# Runs on the server: set KEY=VALUE lines from stdin in each file, keeping mode 600.
read -r -d '' remote <<'PY' || true
import os, re, secrets, sys
token, app_url = sys.stdin.read().split("\n")[:2]
def update(path, values):
    lines = open(path).read().splitlines() if os.path.exists(path) else []
    seen, out = set(), []
    for line in lines:
        m = re.match(r"^([A-Z_]+)=", line)
        if m and m.group(1) in values:
            out.append(f"{m.group(1)}={values[m.group(1)]}"); seen.add(m.group(1))
        else:
            out.append(line)
    out += [f"{k}={v}" for k, v in values.items() if k not in seen]
    tmp = path + ".tmp"
    with os.fdopen(os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w") as f:
        f.write("\n".join(out) + "\n")
    os.replace(tmp, path)
backend = "/opt/escrow/backend.env"
existing = open(backend).read() if os.path.exists(backend) else ""
secret = re.search(r"^TELEGRAM_WEBHOOK_SECRET=(\S{16,})$", existing, re.M)
update(backend, {"TELEGRAM_BOT_TOKEN": token, "TELEGRAM_APP_URL": app_url,
                 "TELEGRAM_WEBHOOK_SECRET": secret.group(1) if secret else secrets.token_hex(24)})
update("/opt/escrow/keycloak.env", {"TELEGRAM_BOT_TOKEN": token})
print("updated backend.env and keycloak.env")
PY

b64=$(printf '%s' "$remote" | base64 -w0)
printf '%s\n%s\n' "$token" "$app_url" | ssh -o BatchMode=yes "$host" "python3 -c \"\$(echo $b64 | base64 -d)\""
token=""

ssh -o BatchMode=yes "$host" 'set -e
    cd /opt/escrow
    docker compose up -d --no-deps --force-recreate keycloak backend >/dev/null 2>&1
    for i in $(seq 1 80); do
        curl -sf -o /dev/null http://127.0.0.1:8090/actuator/health/readiness && curl -sf -o /dev/null http://127.0.0.1:8180/auth/realms/escrow/.well-known/openid-configuration && break
        sleep 3
    done
    docker compose logs --since 5m backend 2>&1 | grep -o "telegram bot registered.*" | tail -1 || echo "no registration line yet: check docker compose logs backend"'
echo "Done. Open the bot in Telegram and send /start."
