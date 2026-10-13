#!/usr/bin/env bash
# Build the backend boot jar and roll it out on the staging server.
#
#   infra/staging/deploy.sh                       build the working tree and deploy it
#   infra/staging/deploy.sh --jar app.jar --label <label>   deploy a jar built elsewhere (CI)
#
# DEPLOY_HOST is an ssh destination, by default the `escrow-staging` alias from ~/.ssh/config.
set -euo pipefail

host=${DEPLOY_HOST:-escrow-staging}
repo=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
jar=""
label=""

while (($#)); do
    case $1 in
    --jar) jar=$2; shift 2 ;;
    --label) label=$2; shift 2 ;;
    *) echo "usage: $0 [--jar path] [--label label]" >&2; exit 2 ;;
    esac
done

if [[ -z $jar ]]; then
    (cd "$repo/backend" && ./gradlew bootJar --quiet)
    jar=$(find "$repo/backend/build/libs" -name '*.jar' ! -name '*-plain.jar' -print -quit)
fi
[[ -f $jar ]] || { echo "no boot jar at '$jar'" >&2; exit 1; }

if [[ -z $label ]]; then
    label=$(git -C "$repo" rev-parse --short=12 HEAD)
    [[ -z $(git -C "$repo" status --porcelain -- backend) ]] || label="$label-dirty-$(date +%H%M%S)"
fi

echo "deploying $label to $host"
ssh "$host" /opt/escrow/bin/receive-deploy deploy "$label" <"$jar"
