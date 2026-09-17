#!/bin/sh
# In-place upgrade: validate, migrate, atomically switch, gate on health. Run as root.
# usage: apphub-upgrade.sh --api-jar PATH --runner-jar PATH [--web-dir PATH] [--no-start] [--skip-migrate]
#
# Ordering (each step fails closed):
#   1. stage + preflight the new release (checksums, versions, Java 21, migration entry point)
#   2. BEFORE stopping anything, validate the database with the currently running jar;
#      that jar cannot see the new migrations, so a failure means real drift (the schema was
#      already moved by a newer release or by hand) and the upgrade refuses to stop services
#   3. stop runner, then api (runner first: no new work is leased while the API goes down)
#   4. migrate with the new jar (Flyway is forward-only; there is no automatic rollback)
#   5. place the release, atomically move /opt/apphub/current
#   6. start api, wait for /actuator/health UP (60s), then start runner
#
# If the API fails its health gate the services stay stopped on purpose: the schema has
# already moved forward, so rolling the jar back without an explicit compatibility review
# is forbidden by docs/deployment.md.
set -eu

umask 0077

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
# shellcheck source=apphub-lib.sh
. "$SCRIPT_DIR/apphub-lib.sh"

api_jar=
runner_jar=
web_dir=
no_start=0
skip_migrate=0

while [ "$#" -gt 0 ]; do
    case "$1" in
        --api-jar) api_jar=$2; shift 2 ;;
        --runner-jar) runner_jar=$2; shift 2 ;;
        --web-dir) web_dir=$2; shift 2 ;;
        --no-start) no_start=1; shift ;;
        --skip-migrate) skip_migrate=1; shift ;;
        *) fail "unknown argument: $1" ;;
    esac
done

[ -n "$api_jar" ] || fail "--api-jar is required"
[ -n "$runner_jar" ] || fail "--runner-jar is required"

require_root
require_cmd java
require_cmd curl
require_cmd systemctl
require_cmd unzip
require_cmd sha256sum
require_cmd cmp
require_cmd mktemp

[ -L "$APPHUB_PREFIX/current" ] || fail "no current release under $APPHUB_PREFIX; run apphub-install.sh first"
current=$(current_version)
migrate_env="$APPHUB_ETC/migrate.secrets.env"
[ -f "$migrate_env" ] || fail "missing $migrate_env; run apphub-provision-db.sh first (or from a trusted backup)"

stage=$(mktemp -d "$APPHUB_PREFIX/.stage.XXXXXX")
cleanup_stage() { if [ -n "${stage:-}" ] && [ -d "${stage:-}" ]; then rm -rf "$stage"; fi; }
trap cleanup_stage EXIT INT TERM

if [ -n "$web_dir" ]; then
    stage_release "$stage" "$api_jar" "$runner_jar" "$web_dir"
else
    stage_release "$stage" "$api_jar" "$runner_jar"
fi
new_version=$(cat "$stage/VERSION")
[ "$new_version" != "$current" ] || fail "the current release is already $current; nothing to upgrade"
info "upgrade $current -> $new_version"

"$SCRIPT_DIR/apphub-preflight.sh" "$stage"

load_env_file "$migrate_env"

info "validating the database against the running release ($current) before stopping anything"
if ! java -Dloader.main=dev.apphub.core.SchemaMigrator -cp "$APPHUB_PREFIX/current/apphub-api.jar" \
        org.springframework.boot.loader.launch.PropertiesLauncher validate; then
    fail "database does not match the running release (drift or out-of-band migration); refusing to stop services"
fi

systemctl_stop_if_running "$APPHUB_RUNNER_UNIT"
systemctl_stop_if_running "$APPHUB_API_UNIT"

if [ "$skip_migrate" -eq 1 ]; then
    warn "skipping migrate (--skip-migrate): the schema stays at the current revision"
else
    info "applying migrations with the new release"
    if ! java -Dloader.main=dev.apphub.core.SchemaMigrator -cp "$stage/apphub-api.jar" \
            org.springframework.boot.loader.launch.PropertiesLauncher migrate; then
        fail "migration failed; services remain stopped (do not guess: inspect migrate/validate output first)"
    fi
fi

place_release "$stage" "$new_version"
symlink_atomic "$APPHUB_PREFIX/releases/$new_version" "$APPHUB_PREFIX/current"
info "current -> releases/$new_version"

if [ "$no_start" -eq 1 ]; then
    info "services stay stopped (--no-start); start them with: systemctl start $APPHUB_API_UNIT $APPHUB_RUNNER_UNIT"
    exit 0
fi

load_env_file "$APPHUB_ETC/api.env"
port=${APPHUB_API_PORT:-$APPHUB_API_PORT_DEFAULT}
info "starting $APPHUB_API_UNIT"
systemctl start "$APPHUB_API_UNIT"
if ! wait_for_api_health "$port" 60; then
    fail "apphub-api did not report UP on 127.0.0.1:$port within 60s; services remain stopped - check 'journalctl -u $APPHUB_API_UNIT'. The schema was already migrated forward: review compatibility before rolling the jar back"
fi

info "starting $APPHUB_RUNNER_UNIT"
systemctl start "$APPHUB_RUNNER_UNIT"
systemctl is-active --quiet "$APPHUB_RUNNER_UNIT" || fail "apphub-runner is not active; check 'journalctl -u $APPHUB_RUNNER_UNIT'"

info "upgrade complete: $current -> $new_version"
