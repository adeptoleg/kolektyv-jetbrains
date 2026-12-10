#!/bin/sh
# Publishes origin/main to JetBrains Marketplace when it changed. Run by the systemd timer of the maintainer's
# machine (scripts/systemd/, README «Автоматичні випуски») from a dedicated clone that only follows origin/main —
# code a human merged. One version per commit: 0.5.<commit count>; a commit is published once, and a failed one is
# not retried (a new commit or removing $STATE/failed retries it).
#
# Secrets never meet the build. 1) Build and tests run in a bwrap sandbox that sees only the clone, its own Gradle
# home and the IDE (read-only) — not $HOME, not the secrets file. 2) Gradle is not used to sign or publish: the
# pinned Marketplace ZIP Signer (sha256 below) signs the built zip, curl uploads it; the key, its password and the
# token go through files in a private directory and fd, never argv or the environment of the build.
set -eu
SECRETS=${KOLEKTYV_SECRETS:?KOLEKTYV_SECRETS: env file with KOLEKTYV_PLUGIN_*_B64 and JETBRAINS_MARKETPLACE_TOKEN}
STATE=${KOLEKTYV_PLUGIN_STATE:-$HOME/.local/state/kolektyv-plugin-release}
LOCAL_IDE=${KOLEKTYV_LOCAL_IDE:-$HOME/.local/share/JetBrains/Toolbox/apps/phpstorm}
PLUGIN_ID=dev.kolektyv.ide
UPLOAD=${KOLEKTYV_UPLOAD_URL:-https://plugins.jetbrains.com/plugin/uploadPlugin}
SIGNER_URL=https://repo1.maven.org/maven2/org/jetbrains/marketplace-zip-signer/0.1.45/marketplace-zip-signer-0.1.45-cli.jar
SIGNER_SHA=fc48b8a4165907e8164fc2a1256ed0d0fe6f7b25acb33ac48660ab13e7f64bb8
SIGN=${KOLEKTYV_SIGN:-}   # tests: a stub instead of `java -jar <signer> sign`
CURL=${KOLEKTYV_CURL:-curl}   # tests: a stub upload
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
zip="$run/src/build/distributions/collective-phpstorm-$version.zip"
[ -f "$zip" ] || fail "no $zip after the build"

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
        || { rm -f "$jar"; fail "Marketplace ZIP Signer: download or sha256 does not match"; }
    SIGN="java -jar $jar sign"
fi
signed="$priv/collective-phpstorm-$version-signed.zip"
$SIGN -in "$zip" -out "$signed" -cert-file "$priv/chain.pem" -key-file "$priv/key.pem" >/dev/null || fail "signing failed"
if [ -n "${jar:-}" ]; then   # verify exits 0 either way: its output is the verdict
    bad=$(java -jar "$jar" verify -in "$signed" -cert "$priv/chain.pem" 2>&1) && [ -z "$bad" ] || fail "signature check: $bad"
fi
printf 'Authorization: Bearer %s\n' "$(v JETBRAINS_MARKETPLACE_TOKEN)" > "$priv/auth"
code=$($CURL -sS -o "$priv/answer" -w '%{http_code}' -H @"$priv/auth" \
    --form-string xmlId="$PLUGIN_ID" -F file=@"$signed" "$UPLOAD") || code=000
[ "$code" = 200 ] || fail "upload: HTTP $code $(head -c 300 "$priv/answer" 2>/dev/null | tr '\n' ' ')"

echo "$head" > "$STATE/published"
rm -f "$STATE/failed"
echo "release: published $version ($head)"
