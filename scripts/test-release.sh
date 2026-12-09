#!/bin/sh
# Scenarios of scripts/release.sh with a stub Gradle: no secret reaches the build, the version is 0.5.<commits>,
# a published commit is not published again, a failed one is not retried, a new commit is.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
t=$(mktemp -d)
trap 'rm -rf "$t"' EXIT
git init -q "$t/repo"
mkdir "$t/repo/scripts"
cp "$here/release.sh" "$t/repo/scripts/"
git -C "$t/repo" -c user.name=t -c user.email=t@t add . && git -C "$t/repo" -c user.name=t -c user.email=t@t commit -qm one
cat > "$t/gradlew" <<'STUB'
#!/bin/sh
echo "$* | key=${KOLEKTYV_PLUGIN_PRIVATE_KEY:-} token=${JETBRAINS_MARKETPLACE_TOKEN:-}" >> "$LOG"
case "$*" in *publishPlugin*) [ -z "${FAIL_PUBLISH:-}" ] ;; esac
STUB
chmod +x "$t/gradlew"
printf 'KOLEKTYV_PLUGIN_PRIVATE_KEY_B64=%s\nKOLEKTYV_PLUGIN_CERT_CHAIN_B64=%s\nKOLEKTYV_PLUGIN_KEY_PASSWORD_B64=\nJETBRAINS_MARKETPLACE_TOKEN=perm-x\n' \
    "$(printf 'PRIV' | base64)" "$(printf 'CHAIN' | base64)" > "$t/secrets"
export KOLEKTYV_SECRETS="$t/secrets" KOLEKTYV_PLUGIN_STATE="$t/state" KOLEKTYV_GRADLEW="$t/gradlew" LOG="$t/log"
run() { : > "$LOG"; sh "$t/repo/scripts/release.sh" > "$t/out" 2>&1; }
ok() { echo "ok: $1"; }
no() { echo "FAIL: $1"; cat "$t/out" "$LOG"; exit 1; }

run || no "first release"
grep -q "pluginVersion=0.5.1 clean buildPlugin test | key= token=$" "$LOG" || no "build sees no secret, version 0.5.1"
grep -q "signPlugin publishPlugin | key=PRIV token=perm-x$" "$LOG" || no "sign/publish get the secrets"
ok "build without secrets, publish with them, version 0.5.1"

run || no "second run"
[ ! -s "$LOG" ] || no "published commit is not built again"
ok "published commit is not published again"

git -C "$t/repo" -c user.name=t -c user.email=t@t commit -qm two --allow-empty
FAIL_PUBLISH=1 run && no "failed upload exits non-zero"
grep -q "0.5.2" "$t/out" || no "failure names the version"
run || no "run after failure"
[ ! -s "$LOG" ] && grep -q "failed before" "$t/out" || no "failed commit is not retried"
ok "failed commit is not retried"

git -C "$t/repo" -c user.name=t -c user.email=t@t commit -qm three --allow-empty
run || no "new commit after failure"
grep -q "pluginVersion=0.5.3 signPlugin publishPlugin" "$LOG" && [ ! -e "$t/state/failed" ] || no "new commit is published"
ok "new commit after a failure is published"

: > "$t/secrets.empty"
git -C "$t/repo" -c user.name=t -c user.email=t@t commit -qm four --allow-empty
KOLEKTYV_SECRETS="$t/secrets.empty" run && no "missing token exits non-zero"
grep -q "missing in the secrets file" "$t/out" && ! grep -q publishPlugin "$LOG" || no "no upload without secrets"
ok "no upload when the secrets file lacks them"
