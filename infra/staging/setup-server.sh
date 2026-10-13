#!/usr/bin/env bash
# Install or update the staging stack's server-side files. Idempotent; rerun after changing
# anything in infra/staging other than deploy.sh.
#
#   infra/staging/setup-server.sh [ci-deploy-key.pub]
#
# With a public key, it is authorised for CI, but only to run receive-deploy (forced command,
# no forwarding, no pty). DEPLOY_HOST defaults to the `escrow-staging` ssh alias.
set -euo pipefail

host=${DEPLOY_HOST:-escrow-staging}
here=$(cd "$(dirname "$0")" && pwd)
ci_key=${1:-}

ssh "$host" 'set -e
    sudo install -d -o "$(id -un)" -g "$(id -gn)" -m 755 /opt/escrow /opt/escrow/bin
    if [ ! -f /opt/escrow/.env ]; then
        (umask 077; printf "POSTGRES_PASSWORD=%s\n" "$(openssl rand -hex 24)" >/opt/escrow/.env)
    fi
    [ -f /opt/escrow/backend.env ] || install -m 600 /dev/null /opt/escrow/backend.env'

scp -q "$here/compose.yml" "$here/Dockerfile" "$host:/opt/escrow/"
scp -q "$here/receive-deploy" "$host:/opt/escrow/bin/receive-deploy"
ssh "$host" 'chmod 755 /opt/escrow/bin/receive-deploy'

if [[ -n $ci_key ]]; then
    key=$(awk '{print $1" "$2}' "$ci_key")
    ssh "$host" "grep -qF '$key' ~/.ssh/authorized_keys ||
        echo 'restrict,command=\"/opt/escrow/bin/receive-deploy\" $key escrow-ci-deploy' >>~/.ssh/authorized_keys"
fi

echo "staging server ready; deploy with infra/staging/deploy.sh"
