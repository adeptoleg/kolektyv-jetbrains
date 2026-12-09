#!/bin/sh
# Publishes origin/main to JetBrains Marketplace when it changed. Run by the systemd timer of the maintainer's
# machine (scripts/systemd/, README «Automatic releases») from a dedicated clone that only follows origin/main —
# code a human merged. Build and tests run without secrets; the signing key and the Marketplace token are read
# from an env file (KOLEKTYV_SECRETS) only for signPlugin / publishPlugin. One version per commit:
# 0.5.<commit count>; a commit is published once, and a failed one is not retried (a new commit or removing
# $STATE/failed retries it).
set -eu
SECRETS=${KOLEKTYV_SECRETS:?KOLEKTYV_SECRETS: env file with KOLEKTYV_PLUGIN_*_B64 and JETBRAINS_MARKETPLACE_TOKEN}
STATE=${KOLEKTYV_PLUGIN_STATE:-$HOME/.local/state/kolektyv-plugin-release}
LOCAL_IDE=${KOLEKTYV_LOCAL_IDE:-$HOME/.local/share/JetBrains/Toolbox/apps/phpstorm}
GRADLEW=${KOLEKTYV_GRADLEW:-./gradlew}
cd "$(dirname "$0")/.."
head=$(git rev-parse HEAD)
mkdir -p "$STATE"
[ "$(cat "$STATE/published" 2>/dev/null)" = "$head" ] && exit 0
if [ "$(cat "$STATE/failed" 2>/dev/null)" = "$head" ]; then
    echo "release: $head failed before, waiting for a new commit"
    exit 0
fi
version="0.5.$(git rev-list --count HEAD)"
fail() {
    echo "$head" > "$STATE/failed"
    echo "release: $version ($head): $1" >&2
    exit 1
}
[ -r "$SECRETS" ] || fail "no secrets file"
gradle() { "$GRADLEW" --no-daemon -q -PlocalIde="$LOCAL_IDE" -PpluginVersion="$version" "$@"; }

# 1. Build and test: no secret in the environment (build scripts and dependencies run here).
gradle clean buildPlugin test || fail "build or tests failed"

# 2. Sign and publish.
v() { grep -m1 "^$1=" "$SECRETS" | cut -d= -f2-; }
KOLEKTYV_PLUGIN_PRIVATE_KEY=$(v KOLEKTYV_PLUGIN_PRIVATE_KEY_B64 | base64 -d)
KOLEKTYV_PLUGIN_CERT_CHAIN=$(v KOLEKTYV_PLUGIN_CERT_CHAIN_B64 | base64 -d)
KOLEKTYV_PLUGIN_KEY_PASSWORD=$(v KOLEKTYV_PLUGIN_KEY_PASSWORD_B64 | base64 -d)
JETBRAINS_MARKETPLACE_TOKEN=$(v JETBRAINS_MARKETPLACE_TOKEN)
[ -n "$KOLEKTYV_PLUGIN_PRIVATE_KEY" ] && [ -n "$KOLEKTYV_PLUGIN_CERT_CHAIN" ] && [ -n "$JETBRAINS_MARKETPLACE_TOKEN" ] \
    || fail "signing key, certificate or Marketplace token missing in the secrets file"
export KOLEKTYV_PLUGIN_PRIVATE_KEY KOLEKTYV_PLUGIN_CERT_CHAIN KOLEKTYV_PLUGIN_KEY_PASSWORD JETBRAINS_MARKETPLACE_TOKEN
gradle signPlugin publishPlugin || fail "signing or upload failed"

echo "$head" > "$STATE/published"
rm -f "$STATE/failed"
echo "release: published $version ($head)"
