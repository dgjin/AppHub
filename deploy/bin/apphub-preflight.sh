#!/bin/sh
# Validates a staged release directory before activation or migration.
# usage: apphub-preflight.sh RELEASE_DIR
#
# Checks, in order (fail closed):
#   1. required files: VERSION, SHA256SUMS, apphub-api.jar, apphub-runner.jar
#   2. Java 21 on PATH (host JDK 17/25 must not be used to run 21 artifacts)
#   3. SHA256SUMS check of every file in the release directory
#   4. jar manifest Implementation-Version equals VERSION for both jars
#   5. Spring Boot PropertiesLauncher present (the SchemaMigrator upgrade entry point)
set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
# shellcheck source=apphub-lib.sh
. "$SCRIPT_DIR/apphub-lib.sh"

release_dir=${1:-}
[ -n "$release_dir" ] || fail "usage: apphub-preflight.sh RELEASE_DIR"
[ -d "$release_dir" ] || fail "release directory not found: $release_dir"
release_dir=$(CDPATH= cd -- "$release_dir" && pwd)

require_cmd java
require_cmd sha256sum
require_cmd unzip

for f in VERSION SHA256SUMS apphub-api.jar apphub-runner.jar; do
    [ -f "$release_dir/$f" ] || fail "missing $f in $release_dir"
done
if [ ! -d "$release_dir/web" ]; then
    warn "web/ missing in $release_dir: nginx would have no static frontend to serve"
fi

if ! java -version 2>&1 | grep -E 'version "21[."]' >/dev/null; then
    fail "java 21 required on PATH, found: $(java -version 2>&1 | head -n 1)"
fi

if ! ( cd "$release_dir" && sha256sum --check --status SHA256SUMS ); then
    fail "SHA256SUMS mismatch in $release_dir: rebuilt or tampered release"
fi

version=$(cat "$release_dir/VERSION")
api_version=$(jar_manifest_version "$release_dir/apphub-api.jar")
runner_version=$(jar_manifest_version "$release_dir/apphub-runner.jar")
[ "$api_version" = "$version" ] || fail "apphub-api.jar manifest version '$api_version' != VERSION '$version'"
[ "$runner_version" = "$version" ] || fail "apphub-runner.jar manifest version '$runner_version' != VERSION '$version'"

if ! unzip -l "$release_dir/apphub-api.jar" | grep -F 'org/springframework/boot/loader/launch/PropertiesLauncher.class' >/dev/null; then
    fail "apphub-api.jar lacks the Spring Boot PropertiesLauncher used by the migration entry point"
fi

info "preflight OK: $release_dir (version $version)"
