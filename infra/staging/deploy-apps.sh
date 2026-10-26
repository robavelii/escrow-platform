#!/usr/bin/env bash
# Build the customer web app and the operator console for staging and install them on the server, where Caddy serves
# them (escrow.caddy): the web app on https://escrow-staging.rfh.et, the console on https://escrow-console-staging.rfh.et.
#
#   infra/staging/deploy-apps.sh            both
#   infra/staging/deploy-apps.sh web        or only one: web | console
#
# DEPLOY_HOST is an ssh destination, by default the `escrow-staging` alias from ~/.ssh/config. Each app is uploaded to a
# new directory and swapped in, so a half-copied build is never served.
set -euo pipefail

host=${DEPLOY_HOST:-escrow-staging}
repo=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
issuer=https://escrow-staging.rfh.et/auth/realms/escrow
which=${1:-both}

install_app() {
    local dir=$1 target=$2
    local stage="/opt/escrow/.$target.new"
    ssh "$host" "rm -rf $stage && mkdir -p $stage"
    tar -C "$dir" -cf - . | ssh "$host" "tar -C $stage -xf - && chmod -R a+rX $stage &&
        rm -rf /opt/escrow/.$target.old && { [ ! -d /opt/escrow/$target ] || mv /opt/escrow/$target /opt/escrow/.$target.old; } &&
        mv $stage /opt/escrow/$target && rm -rf /opt/escrow/.$target.old"
    echo "installed $target ($(du -sh "$dir" | cut -f1))"
}

if [[ $which == both || $which == web ]]; then
    (cd "$repo/apps/web" && npm ci --no-audit --no-fund --silent && npm run --silent generate &&
        NEXT_PUBLIC_OIDC_AUTHORITY=$issuer NEXT_PUBLIC_OIDC_CLIENT_ID=escrow-web NEXT_PUBLIC_API_BASE="" npx next build >/dev/null)
    install_app "$repo/apps/web/out" web
fi
if [[ $which == both || $which == console ]]; then
    (cd "$repo/apps/backoffice" && npm ci --no-audit --no-fund --silent && npm run --silent generate &&
        VITE_OIDC_AUTHORITY=$issuer VITE_OIDC_CLIENT_ID=escrow-backoffice VITE_API_BASE="" npx vite build >/dev/null)
    install_app "$repo/apps/backoffice/dist" console
fi
