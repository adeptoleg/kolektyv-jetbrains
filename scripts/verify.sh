#!/bin/sh
# Offline build + tests. Works in the Collective sandbox (no network, HOME=/tmp):
# Gradle from the read-only wrapper dist, dependencies from the read-only cache (GRADLE_RO_DEP_CACHE),
# the IntelliJ Platform from an installed IDE (KOLEKTYV_LOCAL_IDE). Paths default to the maintainer's machine.
set -e
DEV_HOME=${KOLEKTYV_DEV_HOME:-/home/adepto}
GRADLE_BIN=${GRADLE_BIN:-$DEV_HOME/.gradle/wrapper/dists/gradle-9.1.0-bin/9agqghryom9wkf8r80qlhnts3/gradle-9.1.0/bin/gradle}
LOCAL_IDE=${KOLEKTYV_LOCAL_IDE:-$DEV_HOME/.local/share/JetBrains/Toolbox/apps/phpstorm}
export GRADLE_USER_HOME=${GRADLE_USER_HOME_OVERRIDE:-/tmp/collective-gradle-home}
export GRADLE_RO_DEP_CACHE=${GRADLE_RO_DEP_CACHE:-$DEV_HOME/.gradle/caches}
exec "$GRADLE_BIN" --offline --no-daemon -q -PlocalIde="$LOCAL_IDE" "${@:-buildPlugin}" test
