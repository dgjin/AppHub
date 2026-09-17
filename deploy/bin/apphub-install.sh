#!/bin/sh
# First-time installation on a Linux host. Run as root from a checkout of this repository.
# usage: apphub-install.sh --api-jar PATH --runner-jar PATH [--web-dir PATH]
#        [--db-host HOST] [--provision-db] [--start]
#
# --provision-db runs apphub-provision-db.sh inline after the directory work; the documented
# flow provisions the database explicitly in two phases instead (see docs/deployment.md).
#
# Creates the service accounts and directory tree, stages a frozen release under
# /opt/apphub/releases/<version>, points /opt/apphub/current at it, installs the systemd
# units and materialises the environment templates. It never starts the services unless
# --start is given, and it never writes secrets (that is apphub-provision-db.sh).
set -eu

umask 0077

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
# shellcheck source=apphub-lib.sh
. "$SCRIPT_DIR/apphub-lib.sh"
DEPLOY_DIR=$(CDPATH= cd -- "$SCRIPT_DIR/.." && pwd)

api_jar=
runner_jar=
web_dir=
db_host=127.0.0.1
provision_db=0
start_now=0

while [ "$#" -gt 0 ]; do
    case "$1" in
        --api-jar) api_jar=$2; shift 2 ;;
        --runner-jar) runner_jar=$2; shift 2 ;;
        --web-dir) web_dir=$2; shift 2 ;;
        --db-host) db_host=$2; shift 2 ;;
        --provision-db) provision_db=1; shift ;;
        --start) start_now=1; shift ;;
        *) fail "unknown argument: $1" ;;
    esac
done

[ -n "$api_jar" ] || fail "--api-jar is required"
[ -n "$runner_jar" ] || fail "--runner-jar is required"

require_root
require_cmd install
require_cmd groupadd
require_cmd useradd
require_cmd systemctl
require_cmd unzip
require_cmd sha256sum
require_cmd find
require_cmd xargs
require_cmd cmp
require_cmd mktemp

info "creating service accounts and directories"
if ! getent group "$APPHUB_GROUP" >/dev/null 2>&1; then
    groupadd --system "$APPHUB_GROUP"
fi
for account in "$APPHUB_API_USER" "$APPHUB_RUNNER_USER"; do
    if ! id -u "$account" >/dev/null 2>&1; then
        useradd --system --no-create-home --gid "$APPHUB_GROUP" \
            --home-dir "$APPHUB_PREFIX" --shell /usr/sbin/nologin "$account"
    fi
done

ensure_dir "$APPHUB_PREFIX" 0755 root:root
ensure_dir "$APPHUB_PREFIX/releases" 0755 root:root
ensure_dir "$APPHUB_ETC" 0750 root:root
ensure_dir "$APPHUB_STATE" 0755 root:root
ensure_dir "$APPHUB_STATE/logs" 2750 "$APPHUB_RUNNER_USER:$APPHUB_GROUP"
ensure_dir "$APPHUB_STATE/artifacts" 0750 "$APPHUB_RUNNER_USER:$APPHUB_GROUP"
ensure_dir "$APPHUB_STATE/workspace" 0750 "$APPHUB_RUNNER_USER:$APPHUB_GROUP"
ensure_dir "$APPHUB_STATE/configs" 0750 "$APPHUB_API_USER:$APPHUB_GROUP"
ensure_dir "$APPHUB_STATE/secrets" 0700 "$APPHUB_API_USER:$APPHUB_GROUP"
ensure_dir "$APPHUB_STATE/imports" 0750 "root:$APPHUB_GROUP"
# Filled by the backup procedure (P6-05); the API only reads it for the backup-age signal.
ensure_dir "$APPHUB_STATE/backups" 0750 "root:$APPHUB_GROUP"

stage=$(mktemp -d "$APPHUB_PREFIX/.stage.XXXXXX")
cleanup_stage() { if [ -n "${stage:-}" ] && [ -d "${stage:-}" ]; then rm -rf "$stage"; fi; }
trap cleanup_stage EXIT INT TERM

if [ -n "$web_dir" ]; then
    stage_release "$stage" "$api_jar" "$runner_jar" "$web_dir"
else
    stage_release "$stage" "$api_jar" "$runner_jar"
fi
version=$(cat "$stage/VERSION")
info "staged release version $version"

"$SCRIPT_DIR/apphub-preflight.sh" "$stage"
place_release "$stage" "$version"
release_dir="$APPHUB_PREFIX/releases/$version"

if [ -L "$APPHUB_PREFIX/current" ]; then
    current=$(current_version 2>/dev/null || true)
    if [ "$current" != "$version" ]; then
        fail "current already points at release '$current'; use apphub-upgrade.sh to switch releases"
    fi
else
    symlink_atomic "$release_dir" "$APPHUB_PREFIX/current"
    info "current -> $release_dir"
fi

info "installing systemd units"
install -m 0644 "$DEPLOY_DIR/systemd/apphub-api.service" "$APPHUB_UNIT_DIR/$APPHUB_API_UNIT"
install -m 0644 "$DEPLOY_DIR/systemd/apphub-runner.service" "$APPHUB_UNIT_DIR/$APPHUB_RUNNER_UNIT"
systemctl daemon-reload

info "materialising environment files"
for tmpl in api.env.template api.secrets.env.template runner.env.template runner.secrets.env.template migrate.secrets.env.template; do
    install -m 0600 "$DEPLOY_DIR/env/$tmpl" "$APPHUB_ETC/$tmpl"
done
materialise_env() { # TEMPLATE TARGET
    if [ -e "$APPHUB_ETC/$2" ]; then
        info "$APPHUB_ETC/$2 exists; leaving it untouched"
        return 0
    fi
    sed "s/__DB_CLIENT_HOST__/$db_host/g" "$APPHUB_ETC/$1" > "$APPHUB_ETC/$2"
    chown root:root "$APPHUB_ETC/$2"
    chmod 0600 "$APPHUB_ETC/$2"
    info "wrote $APPHUB_ETC/$2 from $1; fill the __REPLACE...__ values before starting"
}
materialise_env api.env.template api.env
materialise_env runner.env.template runner.env
for f in api.secrets.env runner.secrets.env migrate.secrets.env; do
    if [ ! -e "$APPHUB_ETC/$f" ]; then
        warn "$APPHUB_ETC/$f missing: run apphub-provision-db.sh (or fill $f.template by hand)"
    fi
done

if [ "$provision_db" -eq 1 ]; then
    "$SCRIPT_DIR/apphub-provision-db.sh" --db-client-host "$db_host"
fi

if [ "$start_now" -eq 1 ]; then
    info "enabling and starting services"
    systemctl enable --now "$APPHUB_API_UNIT" "$APPHUB_RUNNER_UNIT"
fi

info "install finished (release $version)"
info "remaining manual steps, see docs/deployment.md:"
info "  1. edit $APPHUB_ETC/api.env (APPHUB_ALLOWED_ROOT_BASES, imports) and $APPHUB_ETC/runner.env (APPHUB_RUNNER_IDENTITY)"
info "  2. provision the database in two phases (apphub-provision-db.sh --bootstrap-only, migrate,"
info "     then --grants-only; see docs/deployment.md) and delete the bootstrap password file after first start"
info "  3. register the runner instance row (sql/runner-registration.sql.template)"
info "  4. place the TLS certificate and enable deploy/nginx/apphub.conf"
info "  5. systemctl enable --now $APPHUB_API_UNIT $APPHUB_RUNNER_UNIT (unless --start already did)"
