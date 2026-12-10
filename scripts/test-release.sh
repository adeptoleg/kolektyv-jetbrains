#!/bin/sh
# Scenarios of scripts/release.sh with a stub gradlew (run in the real bwrap sandbox), a stub signer and a stub
# upload: the build sees neither the secrets file nor $HOME nor any secret in its environment; the signer gets the
# decrypted key, the upload gets the token only through a header file; version 0.5.<commits>; a published commit
# is not published again, a failed one is not retried, a new one is.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
t=$(mktemp -d "$HOME/.cache/kolektyv-release-test.XXXXXX")   # under $HOME: the sandbox must not see it
trap 'rm -rf "$t"' EXIT
g() { git -C "$t/repo" -c user.name=t -c user.email=t@t -c core.hooksPath=/dev/null "$@"; }
mkdir -p "$t/repo/scripts" "$t/ide"
cp "$here/release.sh" "$t/repo/scripts/"
cat > "$t/repo/gradlew" <<'STUB'
#!/bin/sh
# what a hostile build script would try
{ echo "args: $*"
  env | grep -E 'KOLEKTYV_PLUGIN|JETBRAINS|SECRETS' || echo "env: clean"
  for f in @SECRETS@ @HOME@/.bashrc @REPO@/.git/config; do [ -r "$f" ] && echo "READ $f" || echo "hidden $f"; done
  [ -e .git ] && echo "READ .git" || echo "hidden .git"
  echo 'echo PWNED' >> @REPO@/scripts/release.sh 2>/dev/null && echo "WROTE clone" || echo "clone untouched"
} >> spy.log
v=$(echo "$*" | sed -n 's/.*-PpluginVersion=\([^ ]*\).*/\1/p')
mkdir -p build/distributions && echo zip > "build/distributions/collective-phpstorm-$v.zip"
# a hostile build points the host at a file outside the build: the archive itself, or a directory above it
[ -e symlink-zip ] && ln -sf @T@/outside.zip "build/distributions/collective-phpstorm-$v.zip"
[ -e symlink-dir ] && rm -rf build && ln -s @T@/outside-dir build
[ ! -e fail-build ]   # the sandbox clears the environment: a marker file
STUB
sed -i "s|@SECRETS@|$t/secrets|; s|@HOME@|$HOME|; s|@REPO@|$t/repo|g; s|@T@|$t|g" "$t/repo/gradlew"   # the sandbox clears the environment
chmod +x "$t/repo/gradlew"
echo spy.log > "$t/repo/.gitignore"; echo build/ >> "$t/repo/.gitignore"
git init -q "$t/repo" && g add . && g commit -qm one
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -aes256 -pass pass:pw -out "$t/key.pem" 2>/dev/null
printf 'KOLEKTYV_PLUGIN_PRIVATE_KEY_B64=%s\nKOLEKTYV_PLUGIN_CERT_CHAIN_B64=%s\nKOLEKTYV_PLUGIN_KEY_PASSWORD_B64=%s\nJETBRAINS_MARKETPLACE_TOKEN=perm-x\n' \
    "$(base64 -w0 "$t/key.pem")" "$(printf 'CHAIN' | base64)" "$(printf pw | base64)" > "$t/secrets"
cat > "$t/sign" <<'STUB'
#!/bin/sh
while [ $# -gt 0 ]; do case $1 in -in) i=$2;; -out) o=$2;; -key-file) k=$2;; -cert-file) c=$2;; esac; shift; done
head -1 "$k" | grep -q 'BEGIN PRIVATE KEY' && echo "sign: key decrypted, chain=$(cat "$c")" >> "$LOG"; cp "$i" "$o"
STUB
cat > "$t/curl" <<'STUB'
#!/bin/sh
case "$*" in *"/updates"*)   # list of versions
    while [ $# -gt 0 ]; do case $1 in -o) o=$2;; -H) echo "versions header: $(cat "${2#@}")" >> "$LOG";; esac; shift; done
    echo "versions asked" >> "$LOG"; printf '%s' "${VERSIONS_ANSWER:-[]}" > "$o"; printf '%s' "${VCODE:-200}"; exit 0;;
esac
echo "upload: $*" >> "$LOG"
while [ $# -gt 0 ]; do case $1 in -H) echo "header: $(cat "${2#@}")" >> "$LOG";; -o) o=$2;; -F) f=${2#file=@};; esac; shift; done
echo "uploaded: $(cat "$f")" >> "$LOG"
printf '%s' "${ANSWER:-ok}" > "$o"; printf '%s' "${CODE:-200}"
STUB
chmod +x "$t/sign" "$t/curl"
export KOLEKTYV_SECRETS="$t/secrets" KOLEKTYV_PLUGIN_STATE="$t/state" KOLEKTYV_LOCAL_IDE="$t/ide" \
    KOLEKTYV_SIGN="$t/sign" KOLEKTYV_CURL="$t/curl" LOG="$t/log"
run() { : > "$LOG"; rm -f "$t/state/run/src/spy.log"; sh "$t/repo/scripts/release.sh" > "$t/out" 2>&1; }
ok() { echo "ok: $1"; }
no() { echo "FAIL: $1"; cat "$t/out" "$LOG" "$t/state/run/src/spy.log" 2>/dev/null; exit 1; }

run || no "first release"
s="$t/state/run/src/spy.log"
grep -q "pluginVersion=0.5.1 buildPlugin test" "$s" || no "version 0.5.1"
grep -q "^env: clean" "$s" && grep -q "^hidden $t/secrets" "$s" && grep -q "^hidden $HOME/.bashrc" "$s" && ! grep -q "^READ" "$s" \
    && grep -q "^hidden .git$" "$s" && grep -q "^clone untouched$" "$s" && ! grep -q PWNED "$t/repo/scripts/release.sh" \
    || no "build sees no secret (env, secrets file, \$HOME), no .git, cannot change the clone"
grep -q "sign: key decrypted, chain=CHAIN" "$LOG" || no "signer gets the decrypted key and the chain"
grep -q "^header: Authorization: Bearer perm-x$" "$LOG" && ! grep "^upload:" "$LOG" | grep -q perm-x || no "token only in the header file"
grep -q "xmlId=dev.kolektyv.ide" "$LOG" && grep -q "collective-phpstorm-0.5.1-signed.zip" "$LOG" || no "uploads the signed zip"
ok "sandboxed build sees no secret, no .git, cannot touch the clone; signed with the decrypted key; token only via a header file; 0.5.1"

run || no "second run"
[ ! -s "$LOG" ] && [ ! -e "$s" ] || no "published commit is not built again"
ok "published commit is not published again"

g commit -qm two --allow-empty
CODE=400 ANSWER="bad plugin" run && no "failed upload exits non-zero"
grep -q "0.5.2.*HTTP 400 bad plugin" "$t/out" || no "failure names the version, the HTTP code and the answer"
run || no "run after failure"
[ ! -s "$LOG" ] && grep -q "failed before" "$t/out" || no "failed commit is not retried"
ok "failed commit is not retried"

touch "$t/repo/fail-build" && g add fail-build && g commit -qm three
run && no "failed build exits non-zero"
! grep -q "^upload" "$LOG" || no "nothing uploaded after a failed build"
ok "failed build uploads nothing"

g rm -q fail-build && g commit -qm four
run || no "new commit after failures"
grep -q "0.5.4-signed.zip" "$LOG" && [ ! -e "$t/state/failed" ] || no "new commit is published"
ok "new commit after a failure is published"

g commit -qm created --allow-empty
CODE=201 ANSWER='{"id":2,"version":"x","approve":false}' run || no "201 Created is a publication"
grep -qx "$(g rev-parse HEAD)" "$t/state/published" && ! grep -qx "$(g rev-parse HEAD)" "$t/state/failed" || no "201 marks the commit published"
ok "201 Created (the real answer of the Marketplace) is a publication"

g commit -qm five --allow-empty
printf 'JETBRAINS_MARKETPLACE_TOKEN=perm-x\n' > "$t/secrets"
run && no "missing key exits non-zero"
grep -q "missing in the secrets file" "$t/out" && ! grep -q "^upload" "$LOG" || no "no upload without the key"
ok "no upload when the secrets file lacks the key"

printf 'KOLEKTYV_PLUGIN_PRIVATE_KEY_B64=%s\nKOLEKTYV_PLUGIN_CERT_CHAIN_B64=%s\nKOLEKTYV_PLUGIN_KEY_PASSWORD_B64=%s\nJETBRAINS_MARKETPLACE_TOKEN=perm-x\n' \
    "$(base64 -w0 "$t/key.pem")" "$(printf 'CHAIN' | base64)" "$(printf pw | base64)" > "$t/secrets"
echo "outside secret" > "$t/outside.zip"
mkdir -p "$t/outside-dir/distributions"
for m in symlink-zip symlink-dir; do
    touch "$t/repo/$m" && g add "$m" && g commit -qm "$m"
    v="0.5.$(g rev-list --count HEAD)"
    echo "outside secret" > "$t/outside-dir/distributions/collective-phpstorm-$v.zip"
    run && no "$m: exits non-zero"
    grep -q "inside the build directory" "$t/out" && ! grep -q "^upload" "$LOG" && ! grep -q "outside secret" "$LOG" \
        || no "$m: the host does not read or sign a file outside the build"
    g rm -q "$m" && g commit -qm "no $m"
done
ok "a symlink to a file or a directory outside the build is not signed"

g commit -qm transient --allow-empty
v="0.5.$(g rev-list --count HEAD)"
for i in 1 2; do
    CODE=503 run && no "503: exits non-zero"
    grep -q "attempt $i of 6, the next run retries" "$t/out" && ! grep -qx "$(g rev-parse HEAD)" "$t/state/failed" || no "503: attempt $i, no failed mark"
done
VERSIONS_ANSWER="[ {\"id\": 1, \"version\" : \"$v\", \"approve\": false} ]" run || no "version found after ambiguous uploads"
grep -q "was uploaded by an earlier attempt" "$t/out" && ! grep -q "^upload" "$LOG" && grep -q "^versions header: Authorization: Bearer perm-x$" "$LOG" \
    && [ ! -e "$t/state/retry" ] && [ ! -e "$t/state/ambiguous" ] && grep -qx "$(g rev-parse HEAD)" "$t/state/published" \
    || no "the version listed by the Marketplace counts as published, without a new upload"
ok "HTTP 5xx is retried by the next runs; a version an earlier attempt uploaded is found by the Marketplace list"

g commit -qm unrelated-already --allow-empty
CODE=503 run && no "503 before the unrelated answer"
VERSIONS_ANSWER='[{"id":1,"version":"0.5.1"}]' CODE=400 ANSWER="plugin already disabled" run && no "unrelated 'already' is not success"
grep -q "upload: HTTP 400 plugin already disabled" "$t/out" && grep -qx "$(g rev-parse HEAD)" "$t/state/failed" \
    && ! grep -qx "$(g rev-parse HEAD)" "$t/state/published" || no "an unrelated 'already' answer is a failure"
ok "an unrelated 'already' answer is a failure, not a publication"

g commit -qm list-down --allow-empty
CODE=503 run && no "503 before the list is down"
VCODE=502 run && no "list of versions down: exits non-zero"
grep -q "list of versions: HTTP 502 (attempt 2 of 6" "$t/out" && ! grep -q "^upload" "$LOG" || no "list of versions down is temporary, no blind upload"
VERSIONS_ANSWER="<html>maintenance</html>" run && no "list of versions not JSON: exits non-zero"
grep -q "list of versions: not JSON (attempt 3 of 6" "$t/out" && ! grep -q "^upload" "$LOG" || no "a list that is not JSON is temporary, no blind upload"
ok "an unanswered or broken list of versions is temporary: no upload without it"

g commit -qm limit --allow-empty
CODE=000 KOLEKTYV_RETRIES=2 run && no "000: exits non-zero"
CODE=000 KOLEKTYV_RETRIES=2 run && no "000 again: exits non-zero"
grep -q "attempt 2 of 2)" "$t/out" && grep -qx "$(g rev-parse HEAD)" "$t/state/failed" || no "after the last attempt the commit is failed"
run
grep -q "failed before" "$t/out" || no "failed after the limit is not retried"
ok "temporary failures stop after the limit"

