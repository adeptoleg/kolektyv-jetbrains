#!/bin/sh
# Publishes origin/main to JetBrains Marketplace when it changed. Run by the systemd timer of the maintainer's
# machine (scripts/systemd/, README «Автоматичні випуски») from a dedicated clone that only follows origin/main —
# code a human merged. One version per commit: 0.5.<commit count>; a commit is published once. A temporary failure
# (network, HTTP 000 / 429 / 5xx) is retried by the next runs of the timer (hourly), at most $RETRIES times; after an
# upload without an answer the next run first looks for the version on the Marketplace. Any other failure is final for the commit (a new commit or removing $STATE/failed retries it).
#
# Secrets never meet the build. 1) Build and tests run in a bwrap sandbox over a fresh `git archive` of the commit
# with a fresh Gradle home and the IDE read-only — no .git, no $HOME, no secrets file, no environment; the archive
# leaves it through a second sandbox (no symlink out). 2) Gradle is not used to sign or publish: the pinned
# Marketplace ZIP Signer (sha256 below) signs and verifies the zip, curl uploads it; the key, its password and the
# token go through files in a private directory and stdin, never argv or the environment of the build.
set -eu
SECRETS=${KOLEKTYV_SECRETS:?KOLEKTYV_SECRETS: env file with KOLEKTYV_PLUGIN_*_B64 and JETBRAINS_MARKETPLACE_TOKEN}
STATE=${KOLEKTYV_PLUGIN_STATE:-$HOME/.local/state/kolektyv-plugin-release}
LOCAL_IDE=${KOLEKTYV_LOCAL_IDE:-$HOME/.local/share/JetBrains/Toolbox/apps/phpstorm}
PLUGIN_ID=dev.kolektyv.ide
UPLOAD=${KOLEKTYV_UPLOAD_URL:-https://plugins.jetbrains.com/plugin/uploadPlugin}
# versions of the plugin (Marketplace id 37211); with the token the list includes versions not approved yet
VERSIONS=${KOLEKTYV_VERSIONS_URL:-https://plugins.jetbrains.com/api/plugins/37211/updates?page=1&size=100}
SIGNER_URL=https://repo1.maven.org/maven2/org/jetbrains/marketplace-zip-signer/0.1.45/marketplace-zip-signer-0.1.45-cli.jar
SIGNER_SHA=fc48b8a4165907e8164fc2a1256ed0d0fe6f7b25acb33ac48660ab13e7f64bb8
SIGN=${KOLEKTYV_SIGN:-}   # tests: a stub instead of `java -jar <signer> sign`
CURL=${KOLEKTYV_CURL:-curl}   # tests: a stub upload
RETRIES=${KOLEKTYV_RETRIES:-6}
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
# temporary failure: no `failed` mark, the next run tries again; after $RETRIES attempts it is final
transient() {
    n=$(awk -v h="$head" '$1 == h { print $2 }' "$STATE/retry" 2>/dev/null || :)
    n=$(( ${n:-0} + 1 ))
    [ "$n" -ge "$RETRIES" ] && fail "$1 (attempt $n of $RETRIES)"
    echo "$head $n" > "$STATE/retry"
    echo "release: $version ($head): $1 (attempt $n of $RETRIES, the next run retries)" >&2
    exit 1
}
[ -r "$SECRETS" ] || fail "no secrets file"

# 1. Build and tests in the sandbox: network for dependencies; it sees a fresh export of the commit (no .git, nothing
#    the next unsandboxed run executes), a fresh Gradle home (no cache poisoned by an earlier build) and the IDE
#    read-only — not $HOME, not the secrets file, no environment. Gradle itself is pinned by distributionSha256Sum.
run="$STATE/run"
priv=
trap 'rm -rf ${priv:+"$priv"}' EXIT   # the build directory stays until the next run (logs); it is wiped before each build
rm -rf "$run" && mkdir -p "$run/src" "$run/gradle"
git archive --format=tar HEAD | tar -x -C "$run/src" || fail "git archive failed"
bwrap --unshare-all --share-net --die-with-parent --new-session \
    --ro-bind /usr /usr --ro-bind /etc /etc --symlink usr/bin /bin --symlink usr/lib /lib --symlink usr/lib64 /lib64 \
    --symlink usr/sbin /sbin --proc /proc --dev /dev --tmpfs /tmp \
    --ro-bind-try /run/systemd/resolve /run/systemd/resolve \
    --ro-bind "$LOCAL_IDE" "$LOCAL_IDE" --bind "$run" "$run" \
    --clearenv --setenv PATH /usr/bin --setenv HOME /tmp --setenv GRADLE_USER_HOME "$run/gradle" --setenv LANG C.UTF-8 \
    --chdir "$run/src" \
    ./gradlew --no-daemon -q -PlocalIde="$LOCAL_IDE" -PpluginVersion="$version" buildPlugin test \
    || fail "build or tests failed"
# The archive leaves the build through a second sandbox that sees only the build directory: a symlink the build
# left (on the file or on any directory above it) cannot point the host at a file outside — it resolves to nothing.
art="$STATE/artifact"
rm -rf "$art" && mkdir -p "$art"
bwrap --unshare-all --die-with-parent --new-session \
    --ro-bind /usr /usr --symlink usr/bin /bin --symlink usr/lib /lib --symlink usr/lib64 /lib64 --dev /dev \
    --ro-bind "$run/src" /build --bind "$art" /out --clearenv --setenv PATH /usr/bin \
    sh -c 'test -f "$1" && cat "$1" > /out/plugin.zip' _ "/build/build/distributions/collective-phpstorm-$version.zip" \
    || fail "no build/distributions/collective-phpstorm-$version.zip inside the build directory"
zip="$art/plugin.zip"

# 2. Sign and upload outside the sandbox and outside Gradle.
v() { grep -m1 "^$1=" "$SECRETS" | cut -d= -f2-; }
[ -n "$(v KOLEKTYV_PLUGIN_PRIVATE_KEY_B64)" ] && [ -n "$(v KOLEKTYV_PLUGIN_CERT_CHAIN_B64)" ] \
    && [ -n "$(v JETBRAINS_MARKETPLACE_TOKEN)" ] || fail "signing key, certificate or Marketplace token missing in the secrets file"
priv=$(mktemp -d "${XDG_RUNTIME_DIR:-/tmp}/kolektyv-release.XXXXXX")
chmod 700 "$priv"
umask 077
v KOLEKTYV_PLUGIN_CERT_CHAIN_B64 | base64 -d > "$priv/chain.pem"
v KOLEKTYV_PLUGIN_PRIVATE_KEY_B64 | base64 -d > "$priv/key.enc.pem"
# the password goes to openssl through stdin, the signer gets the decrypted key as a file
v KOLEKTYV_PLUGIN_KEY_PASSWORD_B64 | base64 -d | openssl pkey -in "$priv/key.enc.pem" -passin fd:0 -out "$priv/key.pem" 2>/dev/null \
    || fail "private key does not open with its password"
jar=
if [ -z "$SIGN" ]; then
    jar="$STATE/marketplace-zip-signer-0.1.45-cli.jar"
    echo "$SIGNER_SHA  $jar" | sha256sum -c --status 2>/dev/null \
        || { curl -sSfL -o "$jar" "$SIGNER_URL" && echo "$SIGNER_SHA  $jar" | sha256sum -c --status; } \
        || { rm -f "$jar"; transient "Marketplace ZIP Signer: download failed or sha256 does not match"; }
    SIGN="java -jar $jar sign"
fi
signed="$priv/collective-phpstorm-$version-signed.zip"
$SIGN -in "$zip" -out "$signed" -cert-file "$priv/chain.pem" -key-file "$priv/key.pem" >/dev/null || fail "signing failed"
if [ -n "${jar:-}" ]; then   # verify exits 0 either way: its output is the verdict
    bad=$(java -jar "$jar" verify -in "$signed" -cert "$priv/chain.pem" 2>&1) && [ -z "$bad" ] || fail "signature check: $bad"
fi
printf 'Authorization: Bearer %s\n' "$(v JETBRAINS_MARKETPLACE_TOKEN)" > "$priv/auth"
# An earlier upload of this commit ended without an answer (timeout, 429, 5xx) and may have gone through: ask the
# Marketplace for this exact version before uploading again.
if [ "$(cat "$STATE/ambiguous" 2>/dev/null)" = "$head" ]; then
    vcode=$($CURL -sS -o "$priv/versions" -w '%{http_code}' -H @"$priv/auth" "$VERSIONS") || vcode=000
    [ "$vcode" = 200 ] || transient "list of versions: HTTP $vcode"
    # 0 — listed, 1 — not listed, 2 — not a list of versions (temporary: no blind upload)
    listed=0
    python3 -I -c 'import json, sys
try:
    items = json.load(open(sys.argv[2]))
    assert isinstance(items, list)
except Exception:
    sys.exit(2)
sys.exit(0 if any(isinstance(u, dict) and u.get("version") == sys.argv[1] for u in items) else 1)' "$version" "$priv/versions" || listed=$?
    [ "$listed" = 2 ] && transient "list of versions: not JSON"
    if [ "$listed" = 0 ]; then
        echo "$head" > "$STATE/published"
        rm -f "$STATE/failed" "$STATE/retry" "$STATE/ambiguous"
        echo "release: $version ($head) was uploaded by an earlier attempt"
        exit 0
    fi
fi
code=$($CURL -sS -o "$priv/answer" -w '%{http_code}' -H @"$priv/auth" \
    --form-string xmlId="$PLUGIN_ID" -F file=@"$signed" "$UPLOAD") || code=000
answer=$(head -c 300 "$priv/answer" 2>/dev/null | tr '\n' ' ')
case $code in
    2??) ;;   # the Marketplace answers 201 Created with the new version
    000 | 429 | 5??) echo "$head" > "$STATE/ambiguous"; transient "upload: HTTP $code $answer" ;;
    *) fail "upload: HTTP $code $answer" ;;
esac

echo "$head" > "$STATE/published"
rm -f "$STATE/failed" "$STATE/retry" "$STATE/ambiguous"
echo "release: published $version ($head)"
