#!/bin/sh
# Shared helpers for the apphub deploy scripts. Source this file; never execute it.
# Kept POSIX sh / bash 3.2 compatible on purpose: the repo's checker runs `bash -n`,
# and the target systems are minimal Linux hosts. No arrays, no [[ ]], no local -r.

APPHUB_GROUP=apphub
APPHUB_API_USER=apphub-api
APPHUB_RUNNER_USER=apphub-runner
APPHUB_PREFIX=/opt/apphub
APPHUB_ETC=/etc/apphub
APPHUB_STATE=/var/lib/apphub
APPHUB_UNIT_DIR=/etc/systemd/system
APPHUB_API_UNIT=apphub-api.service
APPHUB_RUNNER_UNIT=apphub-runner.service
APPHUB_API_PORT_DEFAULT=8081

fail() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
info() { printf '==> %s\n' "$*"; }
warn() { printf 'WARNING: %s\n' "$*" >&2; }

require_root() {
    [ "$(id -u)" -eq 0 ] || fail "run as root (try sudo)"
}

require_cmd() {
    command -v "$1" >/dev/null 2>&1 || fail "required command not found: $1"
}

# random_hex BYTES -> lowercase hex string from the kernel CSPRNG.
random_hex() {
    [ "$#" -eq 1 ] || fail "random_hex BYTES"
    if command -v openssl >/dev/null 2>&1; then
        openssl rand -hex "$1"
    else
        od -An -N "$1" -tx1 /dev/urandom | tr -d ' \n'
    fi
}

# random_base64 BYTES -> base64 string from the kernel CSPRNG (for 32-byte keys).
random_base64() {
    [ "$#" -eq 1 ] || fail "random_base64 BYTES"
    if command -v openssl >/dev/null 2>&1; then
        openssl rand -base64 "$1" | tr -d '\n'
    else
        dd if=/dev/urandom bs="$1" count=1 2>/dev/null | base64 | tr -d '\n'
    fi
}

# ensure_dir PATH MODE OWNER:GROUP
ensure_dir() {
    [ "$#" -eq 3 ] || fail "ensure_dir PATH MODE OWNER:GROUP"
    if [ -e "$1" ] && [ ! -d "$1" ]; then
        fail "$1 exists and is not a directory"
    fi
    install -d -m "$2" -o "${3%%:*}" -g "${3##*:}" "$1"
}

# symlink_atomic TARGET LINKPATH: replace LINKPATH atomically (GNU mv -T).
symlink_atomic() {
    [ "$#" -eq 2 ] || fail "symlink_atomic TARGET LINKPATH"
    tmp="$2.tmp.$$"
    rm -f "$tmp"
    ln -s "$1" "$tmp"
    mv -T "$tmp" "$2"
}

# current_version -> version label of the active release, non-zero if absent.
current_version() {
    [ -L "$APPHUB_PREFIX/current" ] || return 1
    basename "$(readlink "$APPHUB_PREFIX/current")"
}

# jar_manifest_version JAR -> Implementation-Version from the jar manifest.
jar_manifest_version() {
    [ -f "$1" ] || fail "jar not found: $1"
    unzip -p "$1" META-INF/MANIFEST.MF 2>/dev/null | tr -d '\r' \
        | sed -n 's/^Implementation-Version: *//p' | head -n 1
}

# load_env_file PATH: export every KEY=VALUE from a root-owned env file.
load_env_file() {
    [ -f "$1" ] || fail "missing environment file: $1 (run apphub-provision-db.sh first)"
    set -a
    . "$1"
    set +a
}

# systemctl_stop_if_running UNIT
systemctl_stop_if_running() {
    if systemctl is-active --quiet "$1" 2>/dev/null; then
        info "stopping $1"
        systemctl stop "$1"
    fi
}

# wait_for_api_health PORT TIMEOUT_SECONDS: poll the anonymous health endpoint.
# --noproxy '*' keeps the probe on the loopback interface: when http_proxy is set (lima/colima
# guests export one to the guest), curl would hand the request to the proxy, which resolves
# 127.0.0.1 from its own host and can answer while the local API is still down (observed in the
# P6-03 drill). The gate must prove the local unit, never a proxy's idea of it.
wait_for_api_health() {
    port="$1"
    deadline=$(( $(date +%s) + $2 ))
    while [ "$(date +%s)" -lt "$deadline" ]; do
        if curl --noproxy '*' --silent --show-error --fail --max-time 2 \
                "http://127.0.0.1:${port}/actuator/health" 2>/dev/null | grep -F '"status":"UP"' >/dev/null; then
            return 0
        fi
        sleep 2
    done
    return 1
}

# stage_release STAGE API_JAR RUNNER_JAR [WEB_DIR]
# Populates STAGE with the fixed release layout, derives VERSION from the api jar manifest
# and writes SHA256SUMS covering every staged file. Fails if the two jars disagree.
stage_release() {
    { [ "$#" -ge 3 ] && [ "$#" -le 4 ]; } || fail "stage_release STAGE API_JAR RUNNER_JAR [WEB_DIR]"
    stage=$1
    [ -f "$2" ] || fail "api jar not found: $2"
    [ -f "$3" ] || fail "runner jar not found: $3"
    cp "$2" "$stage/apphub-api.jar"
    cp "$3" "$stage/apphub-runner.jar"
    if [ "$#" -eq 4 ]; then
        [ -d "$4" ] || fail "web directory not found: $4"
        cp -R "$4" "$stage/web"
    fi
    version=$(jar_manifest_version "$stage/apphub-api.jar")
    [ -n "$version" ] || fail "cannot read Implementation-Version from the api jar"
    runner_version=$(jar_manifest_version "$stage/apphub-runner.jar")
    [ "$runner_version" = "$version" ] || fail "api/runner jar versions differ: '$version' vs '$runner_version'"
    printf '%s\n' "$version" > "$stage/VERSION"
    ( cd "$stage" && {
        sha256sum apphub-api.jar apphub-runner.jar
        if [ -d web ]; then
            find web -type f -print0 | LC_ALL=C sort -z | xargs -0 -r sha256sum
        fi
    } > SHA256SUMS )
}

# place_release STAGE VERSION: move STAGE to releases/VERSION (reuse when byte-identical)
# and freeze it read-only. The caller then refers to the fixed path releases/VERSION.
#
# The staged tree is created by `mktemp -d` under umask 0077 (directory 0700, copied files
# possibly 0600), which the service users and nginx cannot traverse or read. Both the
# service accounts (apphub-api, apphub-runner) and the nginx worker (www-data) must be able
# to read the frozen release, so read/traverse bits are granted explicitly (`a+rX`: r on
# every file, x on every directory) before every write bit is stripped (`a-w`). The result
# is directory 0555 and file 0444/0555 - frozen for everyone, readable by the services.
# (Defect reproduced during the P6-03 real-machine install rehearsal; see
# docs/evidence/P6/linux-install-upgrade-drill.json.)
place_release() {
    [ "$#" -eq 2 ] || fail "place_release STAGE VERSION"
    dest="$APPHUB_PREFIX/releases/$2"
    if [ -d "$dest" ]; then
        if cmp -s "$1/SHA256SUMS" "$dest/SHA256SUMS"; then
            info "release $2 already present with identical checksums; reusing it"
            rm -rf "$1"
            return 0
        fi
        fail "release $2 already exists with different checksums; refusing to overwrite"
    fi
    mv "$1" "$dest"
    chmod -R a+rX "$dest"
    chmod -R a-w "$dest"
}
