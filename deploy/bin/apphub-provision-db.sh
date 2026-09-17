#!/bin/sh
# Provisions the three database accounts and writes the secret files. Run as root.
# usage: apphub-provision-db.sh [--db-client-host HOST] [--db-port PORT]
#                               [--admin-defaults-file PATH] [--bootstrap-admin-username NAME]
#                               [--bootstrap-only | --grants-only] [--force]
#
# Two-phase provisioning (the P6-03 real-machine rehearsal closed the one-shot defect:
# MySQL refuses table-level GRANTs on an empty schema with ERROR 1146):
#
#   bootstrap phase  create the schema, (re)create 'apphub_migrate', 'apphub_api' and
#                    'apphub_runner'@HOST with fresh random passwords, apply the schema-level
#                    migrate grant taken verbatim from sql/grants.sql.template, and write
#                    /etc/apphub/{api,runner,migrate}.secrets.env + the bootstrap admin password.
#   migrate          run dev.apphub.core.SchemaMigrator migrate with migrate.secrets.env
#                    (see docs/deployment.md; nothing is stopped by this script).
#   grants phase     apply the full per-table grants template (idempotent; requires the
#                    migrated schema, refuses an empty one).
#
# Default (no mode flag): bootstrap; when the schema already carries tables the full grants
# are applied in the same run, otherwise the script stops after the secrets and prints the
# exact next commands. Existing secret files are preserved unless --force is given; --force
# rotates every generated password.
#
# Admin credentials: either the local root socket (default) or a MySQL option file passed with
# --admin-defaults-file (recommended when credentials are needed; never pass passwords on the command line).
set -eu

umask 0077

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
# shellcheck source=apphub-lib.sh
. "$SCRIPT_DIR/apphub-lib.sh"
DEPLOY_DIR=$(CDPATH= cd -- "$SCRIPT_DIR/.." && pwd)

db_client_host=127.0.0.1
db_port=3306
admin_defaults_file=
bootstrap_admin_username=admin
force=0
mode=auto # auto | bootstrap | grants

while [ "$#" -gt 0 ]; do
    case "$1" in
        --db-client-host) db_client_host=$2; shift 2 ;;
        --db-port) db_port=$2; shift 2 ;;
        --admin-defaults-file) admin_defaults_file=$2; shift 2 ;;
        --bootstrap-admin-username) bootstrap_admin_username=$2; shift 2 ;;
        --bootstrap-only)
            [ "$mode" = "auto" ] || fail "--bootstrap-only and --grants-only are mutually exclusive"
            mode=bootstrap
            shift
            ;;
        --grants-only)
            [ "$mode" = "auto" ] || fail "--bootstrap-only and --grants-only are mutually exclusive"
            mode=grants
            shift
            ;;
        --force) force=1; shift ;;
        *) fail "unknown argument: $1" ;;
    esac
done

require_root
require_cmd mysql
require_cmd install

grants_template="$DEPLOY_DIR/sql/grants.sql.template"
[ -f "$grants_template" ] || fail "grants template not found: $grants_template"

if [ -n "$admin_defaults_file" ]; then
    [ -f "$admin_defaults_file" ] || fail "admin defaults file not found: $admin_defaults_file"
else
    warn "no --admin-defaults-file: using the local root socket credentials"
fi

# The schema-level migrate grant is extracted from the template so there is exactly one
# source of truth for it; the anchor is the exact line the deploy checker enforces.
migrate_grant_line=$(grep -E "^GRANT ALL PRIVILEGES ON apphub\.\* TO 'apphub_migrate'@'__DB_CLIENT_HOST__';$" \
    "$grants_template" | head -n 1)
[ -n "$migrate_grant_line" ] || fail "grants template carries no schema-level migrate grant; refusing to guess"

mysql_admin() { # extra flags as arguments; SQL on stdin; admin credentials only
    if [ -n "$admin_defaults_file" ]; then
        mysql --defaults-extra-file="$admin_defaults_file" --batch "$@"
    else
        mysql --batch "$@"
    fi
}

apply_full_grants() {
    grants_sql=$(mktemp "$APPHUB_ETC/.grants.XXXXXX.sql")
    cleanup_grants_sql() { rm -f "$grants_sql"; }
    trap cleanup_grants_sql EXIT INT TERM
    sed "s/__DB_CLIENT_HOST__/$db_client_host/g" "$grants_template" > "$grants_sql"
    chmod 600 "$grants_sql"
    info "applying the full per-table grants template against $db_client_host:$db_port"
    mysql_admin < "$grants_sql"
    rm -f "$grants_sql"
    trap - EXIT INT TERM
}

schema_table_count() {
    count=$(mysql_admin --skip-column-names <<'SQL'
SELECT COUNT(*) FROM information_schema.tables
WHERE table_schema = 'apphub' AND table_name <> 'flyway_schema_history';
SQL
    )
    case "$count" in
        '' | *[!0-9]*) fail "could not read the apphub table count from the server: '$count'" ;;
    esac
    printf '%s' "$count"
}

if [ "$mode" = "grants" ]; then
    # Phase two only: idle accounts and secret files stay untouched.
    table_count=$(schema_table_count)
    [ "$table_count" -gt 0 ] || fail "schema 'apphub' has no tables yet: run '--bootstrap-only', then migrate, then '--grants-only' again"
    apply_full_grants
    info "grant phase finished: per-table privileges applied (accounts and secret files untouched)"
    exit 0
fi

for target in "$APPHUB_ETC/api.secrets.env" "$APPHUB_ETC/runner.secrets.env" "$APPHUB_ETC/migrate.secrets.env"; do
    if [ -e "$target" ] && [ "$force" -ne 1 ]; then
        fail "$target already exists; rerun with --force to rotate the generated passwords"
    fi
done

ensure_dir "$APPHUB_ETC" 0750 root:root

migrate_password=$(random_hex 24)
api_password=$(random_hex 24)
runner_password=$(random_hex 24)
bootstrap_password=$(random_hex 12)
master_key=$(random_base64 32)
cursor_key=$(random_base64 32)

sql_file=$(mktemp "$APPHUB_ETC/.provision.XXXXXX.sql")
trap 'rm -f "$sql_file"' EXIT INT TERM

{
    printf 'CREATE DATABASE IF NOT EXISTS apphub CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_as_ci;\n'
    printf "DROP USER IF EXISTS 'apphub_migrate'@'%s';\n" "$db_client_host"
    printf "DROP USER IF EXISTS 'apphub_api'@'%s';\n" "$db_client_host"
    printf "DROP USER IF EXISTS 'apphub_runner'@'%s';\n" "$db_client_host"
    printf "CREATE USER 'apphub_migrate'@'%s' IDENTIFIED BY '%s';\n" "$db_client_host" "$migrate_password"
    printf "CREATE USER 'apphub_api'@'%s' IDENTIFIED BY '%s';\n" "$db_client_host" "$api_password"
    printf "CREATE USER 'apphub_runner'@'%s' IDENTIFIED BY '%s';\n" "$db_client_host" "$runner_password"
    printf '%s\n' "$(printf '%s\n' "$migrate_grant_line" | sed "s/__DB_CLIENT_HOST__/$db_client_host/g")"
} > "$sql_file"
chmod 600 "$sql_file"

info "applying accounts and the schema-level migrate grant against $db_client_host:$db_port"
mysql_admin < "$sql_file"
rm -f "$sql_file"
trap - EXIT INT TERM

write_env_file() { # PATH, key=value lines on stdin
    cat > "$1"
    chown root:root "$1"
    chmod 600 "$1"
}

write_env_file "$APPHUB_ETC/api.secrets.env" <<EOF
# apphub API secrets. Read by systemd (root) and injected into apphub-api only.
# Generated by apphub-provision-db.sh; never commit a filled copy.
APPHUB_DB_PASSWORD=$api_password
APPHUB_BOOTSTRAP_ADMIN_PASSWORD=$bootstrap_password
# Remove the bootstrap line once the admin account exists (after the first start).
APPHUB_SECRET_MASTER_KEY=$master_key
APPHUB_LOG_CURSOR_KEY=$cursor_key
# Optional: fill in to enable AI explanations; an empty value keeps the feature fail closed.
APPHUB_AI_API_KEY=
EOF

write_env_file "$APPHUB_ETC/runner.secrets.env" <<EOF
# apphub Runner secrets. Read by systemd (root) and injected into apphub-runner only.
APPHUB_RUNNER_DB_PASSWORD=$runner_password
EOF

write_env_file "$APPHUB_ETC/migrate.secrets.env" <<EOF
# Migration credentials. Only SchemaMigrator reads these; API and Runner never inherit them.
APPHUB_MIGRATION_DB_URL=jdbc:mysql://$db_client_host:$db_port/apphub?connectionTimeZone=UTC
APPHUB_MIGRATION_DB_USERNAME=apphub_migrate
APPHUB_MIGRATION_DB_PASSWORD=$migrate_password
EOF

printf '%s\n' "$bootstrap_password" > "$APPHUB_ETC/.bootstrap-admin-password"
chown root:root "$APPHUB_ETC/.bootstrap-admin-password"
chmod 600 "$APPHUB_ETC/.bootstrap-admin-password"

info "accounts provisioned on $db_client_host (migrate/api/runner), schema apphub ensured"
info "secret files written: api.secrets.env, runner.secrets.env, migrate.secrets.env (0600 root:root)"
info "bootstrap admin '$bootstrap_admin_username' password (shown once): $bootstrap_password"
info "stored in $APPHUB_ETC/.bootstrap-admin-password; delete that file after recording the password"

table_count=$(schema_table_count)
if [ "$table_count" -gt 0 ]; then
    apply_full_grants
    info "schema already migrated ($table_count tables): per-table grants applied in this run"
    info "next: run apphub-install.sh, edit /etc/apphub/api.env, then start the services"
else
    info "schema apphub is still empty: per-table grants are NOT applied yet"
    info "next steps:"
    info "  1. migrate with the released jar:"
    info "     set -a; . $APPHUB_ETC/migrate.secrets.env; set +a"
    info "     java -Dloader.main=dev.apphub.core.SchemaMigrator -cp <release>/apphub-api.jar \\"
    info "       org.springframework.boot.loader.launch.PropertiesLauncher migrate"
    info "  2. apply the per-table grants: apphub-provision-db.sh --grants-only"
    info "  3. continue with apphub-install.sh, edit /etc/apphub/api.env, then start the services"
fi
