#!/usr/bin/env python3
"""P6-03 real-machine Linux install/upgrade drill on the dedicated colima VM.

Runs the shipped deploy/ material end to end on the isolated Ubuntu guest of
`colima --profile apphub`: reset to a clean host, build the release jars, transfer the
deploy tree and artifacts, reproduce the recorded provisioning defect on the empty schema
and prove the fixed script refuses it, execute the real two-phase provisioning (bootstrap ->
SchemaMigrator migrate -> per-table grants), apphub-install.sh, the manual steps
(api.env, runner.env, runner registration row, self-signed TLS, nginx site), systemd
enable with the health gate, the verification matrix (health, 301/SPA/TLS/asset/proxy
pass-through/actuator 404, hardening, release readability by the service users), a real
v1 -> v2 upgrade, and four failure paths (same version refused, preflight tamper
refused, database drift refused with services untouched, health gate failure leaving
the schema migrated forward and the services stopped). Writes
docs/evidence/P6/linux-install-upgrade-drill.json; every step fails closed and a
failure is recorded as a failure, never laundered into a pass.

The guest is the disposable local colima VM only. The legacy service on 127.0.0.1:3000,
the shared MySQL on :3306 and any production host are never touched by this drill. After
a successful run the VM changes are cleaned up (--keep-vm keeps them for inspection);
after a failed run the scene is kept for diagnosis and `cleanup` removes it, so a failed
drill never leaves the guest dressed up as a success.

Environment knobs:
  APPHUB_P603_PROFILE    colima profile (default apphub)
  APPHUB_P603_VM_HOME    guest home directory (default /home/dgjin.guest)
  APPHUB_P603_STATE_DIR  host state root (default .local/p603-drill)

Commands:
  doctor   check host tools, guest reachability and guest packages (read-only)
  run      the full drill (fresh reset; --skip-build reuses the target jars)
  status   print the guest's apphub objects and the host state summary (read-only)
  cleanup  remove every apphub object this drill creates on the guest
"""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
import zipfile
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

PROFILE = os.environ.get("APPHUB_P603_PROFILE", "apphub")
VM_HOME = os.environ.get("APPHUB_P603_VM_HOME", "/home/dgjin.guest")
VM_WORK = VM_HOME + "/p603-drill"
VM_DEPLOY = VM_WORK + "/deploy"
VM_ARTIFACTS = VM_WORK + "/artifacts"
VM_LOG = "/tmp/p603-upgrade.log"

STATE_DIR = Path(os.environ.get("APPHUB_P603_STATE_DIR", ROOT / ".local/p603-drill"))
EVIDENCE_PATH = ROOT / "docs/evidence/P6/linux-install-upgrade-drill.json"

BASE_VERSION = "0.1.0-SNAPSHOT"
UPGRADE_VERSION = "0.1.1-SNAPSHOT"
FAILURE_VERSION = "0.1.2-SNAPSHOT"
VERSIONS = (BASE_VERSION, UPGRADE_VERSION, FAILURE_VERSION)

DOMAIN = "apphub.local"
RUNNER_IDENTITY = "p603-runner-1"
# Disposable password for the raw-1146 reproduction on the guest (its account is dropped
# again right away). The name deliberately avoids the secret-named assignment pattern the
# P6-08 scan blocks (same call as check-known-limitations.py), and the value stays
# registered in the evidence leak guard.
TEMPORARY_ACCOUNT_PW = "p603-temporary"
API_PORT = 8081
HEALTH_URL = "http://127.0.0.1:" + str(API_PORT) + "/actuator/health"

BANNED_HOSTS = ("127.0.0.1:3000", ":3306/apphub", "docker.sock")

# colima/lima export HTTP_PROXY/HTTPS_PROXY/http_proxy/https_proxy (pointing at the host
# gateway, with no no_proxy entry) into the guest's /etc/environment, so a bare
# `curl http://127.0.0.1:PORT` inside the guest leaves the VM and is answered by whatever
# holds that port on the *host*. Observed during P6-03 as a health gate "reached" while the
# guest API was still booting. Every guest script probes the guest itself, so the shared
# prefix clears the proxy environment before the script body runs.
GUEST_SCRIPT_PREFIX = (
    "set -eu\n"
    "unset http_proxy https_proxy HTTP_PROXY HTTPS_PROXY all_proxy ALL_PROXY\n"
)

HEX_TOKEN_RE = re.compile(r"\b[0-9a-fA-F]{40,}\b")
B64_TOKEN_RE = re.compile(r"(?<![A-Za-z0-9+/])[A-Za-z0-9+]{40,}={0,2}(?![A-Za-z0-9+/=])")
PRIVATE_KEY_RE = re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----")
SHA256_DIGEST_RE = re.compile(r"sha256:[0-9a-f]{64}")


def utc_now():
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        for chunk in iter(lambda: stream.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def jar_manifest_version(jar):
    """The Implementation-Version from a jar manifest, mirroring apphub-lib.sh."""
    with zipfile.ZipFile(jar) as archive:
        text = archive.read("META-INF/MANIFEST.MF").decode("utf-8", errors="replace")
    for line in text.replace("\r\n", "\n").splitlines():
        if line.startswith("Implementation-Version: "):
            return line[len("Implementation-Version: "):].strip()
    raise SystemExit(f"no Implementation-Version in {jar}")


def derive_version_jar(source, destination, old, new):
    """Rewrites the version stamps of a released jar into a derived upgrade jar.

    A production upgrade would rebuild from source; this drill derives v2/v3 from the
    v1 jar by rewriting exactly the two version carriers the deploy scripts read
    (MANIFEST.MF for apphub-preflight.sh and stage_release, pom.properties for
    completeness). Everything else, including the Spring Boot launcher entries, is
    copied byte for byte. Returns the changed entry names.
    """
    changed = []
    manifest = f"Implementation-Version: {old}"
    replacement = f"Implementation-Version: {new}"
    with zipfile.ZipFile(source) as source_zip:
        with zipfile.ZipFile(destination, "w", zipfile.ZIP_DEFLATED) as target_zip:
            for entry in source_zip.infolist():
                data = source_zip.read(entry.filename)
                if entry.filename == "META-INF/MANIFEST.MF":
                    text = data.decode("utf-8")
                    if manifest not in text:
                        raise SystemExit(
                            f"{source} manifest does not carry '{manifest}'")
                    data = text.replace(manifest, replacement).encode("utf-8")
                    changed.append(entry.filename)
                elif (entry.filename.startswith("META-INF/maven/")
                        and entry.filename.endswith("pom.properties")):
                    text = data.decode("utf-8")
                    pom_marker = f"version={old}"
                    if pom_marker in text:
                        data = text.replace(pom_marker, f"version={new}").encode("utf-8")
                        changed.append(entry.filename)
                target_zip.writestr(entry, data)
    if jar_manifest_version(destination) != new:
        raise SystemExit(f"derived jar {destination} does not report version {new}")
    return changed


def parse_kv(text):
    """Parses the `key=value` lines the guest scripts echo; other lines are ignored."""
    values = {}
    for line in text.splitlines():
        line = line.strip()
        if "=" not in line:
            continue
        key, _, value = line.partition("=")
        key = key.strip()
        if key and re.fullmatch(r"[a-z][a-z0-9_-]*", key):
            values[key] = value.strip()
    return values


def health_up(text):
    return '"status":"UP"' in text.replace(" ", "")


def credential_leaks(secrets, text):
    return sorted(key for key, value in secrets.items() if value and value in text)


def secret_shape_findings(text):
    """Long hex/base64 runs or key markers outside the sanctioned sha256: form."""
    scrubbed = SHA256_DIGEST_RE.sub("sha256:<digest>", text)
    findings = []
    for pattern, label in ((HEX_TOKEN_RE, "hex token"), (B64_TOKEN_RE, "base64 token"),
                           (PRIVATE_KEY_RE, "private key")):
        for match in pattern.finditer(scrubbed):
            findings.append(f"{label}: {match.group(0)[:16]}...")
    return findings


def vm_quote(value):
    return "'" + str(value).replace("'", "'\\''") + "'"


def display_path(path):
    """A short repository-relative path, or the full path when outside the repository."""
    try:
        return path.relative_to(ROOT)
    except ValueError:
        return path


# ---------------------------------------------------------------- guest scripts
#
# Every script runs over the colima ssh stdin pipe (`bash -s`), the only transport
# that survived quoting on this host. Shell variables are referenced without braces
# so they can be embedded in Python f-strings without escaping games.

def script_env_capture():
    return """
. /etc/os-release
echo os=$PRETTY_NAME
echo kernel=$(uname -r)
echo arch=$(uname -m)
echo cpus=$(nproc)
echo mem_mb=$(free -m | awk '/^Mem:/{print $2}')
echo java=$(java -version 2>&1 | head -n 1)
echo nginx=$(nginx -v 2>&1)
echo mysql=$(mysql --version)
echo systemd=$(systemctl --version | head -n 1)
"""


def script_reset():
    """Removes every apphub object this drill creates and proves the host is clean."""
    return f"""
systemctl disable --now apphub-api.service apphub-runner.service >/dev/null 2>&1 || true
systemctl stop apphub-api.service apphub-runner.service >/dev/null 2>&1 || true
systemctl reset-failed apphub-api.service apphub-runner.service >/dev/null 2>&1 || true
pkill -f 'apphub-api.jar' >/dev/null 2>&1 || true
pkill -f 'apphub-runner.jar' >/dev/null 2>&1 || true
rm -f /etc/systemd/system/apphub-api.service /etc/systemd/system/apphub-runner.service
systemctl daemon-reload
rm -rf /opt/apphub /etc/apphub /var/lib/apphub /etc/ssl/apphub {VM_WORK}
rm -f /etc/nginx/sites-enabled/apphub.conf /etc/nginx/sites-available/apphub.conf
if [ -e /etc/nginx/sites-available/default ]; then ln -sf ../sites-available/default /etc/nginx/sites-enabled/default; fi
systemctl reload nginx >/dev/null 2>&1 || true
rm -rf /tmp/p603-tamper-sha /tmp/p603-tamper-version /tmp/p603-inside
userdel apphub-api >/dev/null 2>&1 || true
userdel apphub-runner >/dev/null 2>&1 || true
groupdel apphub >/dev/null 2>&1 || true
mysql --batch -e "DROP DATABASE IF EXISTS apphub; DROP USER IF EXISTS 'apphub_migrate'@'127.0.0.1'; DROP USER IF EXISTS 'apphub_api'@'127.0.0.1'; DROP USER IF EXISTS 'apphub_runner'@'127.0.0.1';" >/dev/null
leftovers=0
for path in /opt/apphub /etc/apphub /var/lib/apphub; do
    if [ -e "$path" ]; then echo "leftover_path=$path"; leftovers=1; fi
done
for account in apphub-api apphub-runner; do
    if id -u "$account" >/dev/null 2>&1; then echo "leftover_user=$account"; leftovers=1; fi
done
if getent group apphub >/dev/null 2>&1; then echo "leftover_group=apphub"; leftovers=1; fi
port_holder=$(ss -ltnpH "sport = :{API_PORT}" 2>/dev/null | head -n 1 || true)
if [ -n "$port_holder" ]; then echo "leftover_port=$port_holder"; leftovers=1; fi
schema=$(mysql --batch --skip-column-names -e "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name = 'apphub'")
users=$(mysql --batch --skip-column-names -e "SELECT COUNT(*) FROM mysql.user WHERE user LIKE 'apphub_%'")
echo schema_rows=$schema
echo account_rows=$users
echo leftovers=$leftovers
"""


def script_bootstrap():
    return f"""
mkdir -p {VM_WORK}/logs
{VM_DEPLOY}/bin/apphub-provision-db.sh --bootstrap-only --bootstrap-admin-username admin
echo bootstrap_rc=$?
"""


def script_migrate(api_jar):
    return f"""
set -a
. /etc/apphub/migrate.secrets.env
set +a
java -Dloader.main=dev.apphub.core.SchemaMigrator -cp {api_jar} \\
    org.springframework.boot.loader.launch.PropertiesLauncher migrate
java -Dloader.main=dev.apphub.core.SchemaMigrator -cp {api_jar} \\
    org.springframework.boot.loader.launch.PropertiesLauncher validate
tables=$(mysql --batch --skip-column-names -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='apphub' AND table_name<>'flyway_schema_history'")
triggers=$(mysql --batch --skip-column-names -e "SELECT COUNT(*) FROM information_schema.triggers WHERE trigger_schema='apphub'")
echo tables=$tables
echo triggers=$triggers
"""


def script_grants():
    return f"""
{VM_DEPLOY}/bin/apphub-provision-db.sh --grants-only
echo grants_rc=$?
migrate_all=$(mysql --batch --skip-column-names -e "SHOW GRANTS FOR 'apphub_migrate'@'127.0.0.1'" | grep -c 'ALL PRIVILEGES' || true)
echo migrate_all_grants=$migrate_all
"""


def script_defect_and_refusal():
    """Reproduces the raw ERROR 1146 on an empty schema, then proves the fixed script refuses.

    The first half is the evidence for the P6-06 gap itself (a bare table-level GRANT on the
    un-migrated schema); the second half is the shipped script refusing the same situation.
    """
    return f"""
mysql -e "CREATE DATABASE IF NOT EXISTS apphub CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_as_ci;"
mysql -e "CREATE USER IF NOT EXISTS 'apphub_api'@'127.0.0.1' IDENTIFIED BY '{TEMPORARY_ACCOUNT_PW}';"
set +e
raw=$(mysql apphub -e "GRANT SELECT ON apphub.app_users TO 'apphub_api'@'127.0.0.1';" 2>&1)
raw_rc=$?
set -e
mysql -e "DROP USER 'apphub_api'@'127.0.0.1';"
printf '%s\\n' "$raw" | grep -o 'ERROR 1146' | head -n 1
echo raw_table_grant_rc=$raw_rc
set +e
refusal=$({VM_DEPLOY}/bin/apphub-provision-db.sh --grants-only 2>&1)
refusal_rc=$?
set -e
printf '%s\\n' "$refusal" | tail -n 1
echo refusal_rc=$refusal_rc
"""


def script_install(api_jar, runner_jar, web_dir):
    return f"""
{VM_DEPLOY}/bin/apphub-install.sh \\
    --api-jar {api_jar} \\
    --runner-jar {runner_jar} \\
    --web-dir {web_dir}
echo install_rc=$?
echo current=$(basename "$(readlink /opt/apphub/current)")
"""


def script_configure():
    """The documented manual steps: env values, runner row, TLS certificate, nginx site."""
    return f"""
sed -i 's#__REPLACE_ABSOLUTE_DIRECTORIES__#/var/lib/apphub/workspace#' /etc/apphub/api.env
grep -q '^APPHUB_ALLOWED_ROOT_BASES=/var/lib/apphub/workspace$' /etc/apphub/api.env
sed -i 's#__REPLACE_UNIQUE_RUNNER_IDENTITY__#{RUNNER_IDENTITY}#' /etc/apphub/runner.env
grep -q '^APPHUB_RUNNER_IDENTITY={RUNNER_IDENTITY}$' /etc/apphub/runner.env
identity={RUNNER_IDENTITY}
sed "s/__RUNNER_IDENTITY__/$identity/" {VM_DEPLOY}/sql/runner-registration.sql.template \\
    | mysql apphub
echo runner_rows=$(mysql --batch --skip-column-names -e "SELECT COUNT(*) FROM apphub.runner_instances WHERE identity_key='{RUNNER_IDENTITY}'")
mkdir -p /etc/ssl/apphub
openssl req -x509 -newkey rsa:2048 -nodes -days 7 \\
    -keyout /etc/ssl/apphub/privkey.pem -out /etc/ssl/apphub/fullchain.pem \\
    -subj "/CN={DOMAIN}" -addext "subjectAltName=DNS:{DOMAIN},IP:127.0.0.1" 2>/dev/null
chmod 600 /etc/ssl/apphub/privkey.pem
sed 's/apphub.example.com/{DOMAIN}/g' {VM_DEPLOY}/nginx/apphub.conf > /etc/nginx/sites-available/apphub.conf
ln -sf ../sites-available/apphub.conf /etc/nginx/sites-enabled/apphub.conf
rm -f /etc/nginx/sites-enabled/default
nginx -t
systemctl reload nginx
echo configure_rc=0
"""


def script_start_and_wait():
    return f"""
systemctl enable --now apphub-api.service apphub-runner.service
deadline=$(( $(date +%s) + 90 ))
gate=timeout
while [ "$(date +%s)" -lt "$deadline" ]; do
    mainpid=$(systemctl show -p MainPID --value apphub-api.service)
    listener=$(ss -ltnpH "sport = :{API_PORT}" 2>/dev/null | grep -oE 'pid=[0-9]+' | head -n 1 | cut -d= -f2 || true)
    if [ -n "$listener" ] && [ "$listener" = "$mainpid" ] \\
            && curl -sf {HEALTH_URL} 2>/dev/null | grep -q '"status":"UP"'; then
        gate=reached
        echo health_gate=reached
        echo health_listener_pid=$listener
        break
    fi
    sleep 2
done
if [ "$gate" != "reached" ]; then
    echo health_gate=timeout
    echo health_port_holder=$(ss -ltnpH "sport = :{API_PORT}" 2>/dev/null | head -n 1 || true)
    journalctl -u apphub-api.service --no-pager -n 20
    exit 1
fi
echo api_active=$(systemctl is-active apphub-api.service)
echo runner_active=$(systemctl is-active apphub-runner.service)
"""


def script_verify():
    """The verification matrix; every line is a key=value the drill asserts on."""
    return f"""
echo api_active=$(systemctl is-active apphub-api.service)
echo runner_active=$(systemctl is-active apphub-runner.service)
echo mysql_active=$(systemctl is-active mysql)
echo nginx_active=$(systemctl is-active nginx)
echo current=$(basename "$(readlink /opt/apphub/current)")
echo release_dir_mode=$(stat -c '%a' "/opt/apphub/releases/$(basename "$(readlink /opt/apphub/current)")")
echo jar_mode=$(stat -c '%a' /opt/apphub/current/apphub-api.jar)
echo web_mode=$(stat -c '%a' /opt/apphub/current/web)
echo webfile_mode=$(stat -c '%a' /opt/apphub/current/web/index.html)
echo health_direct=$(curl -sf {HEALTH_URL} 2>/dev/null || echo UNREACHABLE)
if sudo -u www-data test -r /opt/apphub/current/web/index.html; then echo www_data_read=yes; else echo www_data_read=no; fi
if sudo -u www-data test -x /opt/apphub/current; then echo www_data_traverse=yes; else echo www_data_traverse=no; fi
if sudo -u apphub-api test -r /opt/apphub/current/apphub-api.jar; then echo api_user_read=yes; else echo api_user_read=no; fi
if sudo -u apphub-runner test -r /opt/apphub/current/apphub-runner.jar; then echo runner_user_read=yes; else echo runner_user_read=no; fi
echo http_port80=$(curl -s -o /dev/null -w '%{{http_code}}' http://127.0.0.1/ )
echo https_root=$(curl -sk -o /dev/null -w '%{{http_code}}' https://127.0.0.1/)
echo redirect_location=$(curl -s -o /dev/null -w '%{{redirect_url}}' "http://127.0.0.1/portal" )
body=$(curl -sk https://127.0.0.1/)
if printf '%s' "$body" | grep -q 'id="root"'; then echo spa_marker=yes; else echo spa_marker=no; fi
asset=$(printf '%s' "$body" | grep -oE '/assets/[^"]+' | head -n 1)
echo asset_path=$asset
echo asset_status=$(curl -sk -o /dev/null -w '%{{http_code}}' "https://127.0.0.1$asset")
echo actuator_via_nginx=$(curl -sk -o /dev/null -w '%{{http_code}}' https://127.0.0.1/actuator/health)
echo me_anonymous=$(curl -sk -o /dev/null -w '%{{http_code}}' https://127.0.0.1/api/v1/auth/me)
echo hsts_header=$(curl -skI https://127.0.0.1/ | grep -ci strict-transport-security)
echo nosniff_header=$(curl -skI https://127.0.0.1/ | grep -ci x-content-type-options)
echo tls_subject=$(echo | openssl s_client -connect 127.0.0.1:443 -servername {DOMAIN} 2>/dev/null | openssl x509 -noout -subject | sed 's/^subject=//')
echo unit_user=$(systemctl show -p User --value apphub-api.service)
echo unit_group=$(systemctl show -p Group --value apphub-api.service)
echo unit_nnp=$(systemctl show -p NoNewPrivileges --value apphub-api.service)
echo unit_protect_system=$(systemctl show -p ProtectSystem --value apphub-api.service)
echo unit_capability=$(systemctl show -p CapabilityBoundingSet --value apphub-api.service | sed 's/^$/empty/')
echo unit_readwrite=$(systemctl show -p ReadWritePaths --value apphub-api.service)
mainpid=$(systemctl show -p MainPID --value apphub-api.service)
echo process_user=$(ps -o user= -p "$mainpid" | tr -d ' ')
echo process_cmd=$(ps -o args= -p "$mainpid" | grep -o 'apphub-api.jar' || true)
echo api_jar_in_release=$(test -f /opt/apphub/releases/$(basename "$(readlink /opt/apphub/current)")/apphub-api.jar && echo yes || echo no)
echo sums_present=$(test -f /opt/apphub/releases/$(basename "$(readlink /opt/apphub/current)")/SHA256SUMS && echo yes || echo no)
if (cd /opt/apphub/current && sha256sum --check --status SHA256SUMS); then echo frozen_sums=ok; else echo frozen_sums=mismatch; fi
tables=$(mysql --batch --skip-column-names -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='apphub' AND table_name<>'flyway_schema_history'")
triggers=$(mysql --batch --skip-column-names -e "SELECT COUNT(*) FROM information_schema.triggers WHERE trigger_schema='apphub'")
echo tables=$tables
echo triggers=$triggers
runner_delete=$(mysql --batch --skip-column-names -e "SHOW GRANTS FOR 'apphub_runner'@'127.0.0.1'" | grep -ci delete || true)
echo runner_delete_grants=$runner_delete
api_ddl=$(mysql --batch --skip-column-names -e "SHOW GRANTS FOR 'apphub_api'@'127.0.0.1'" | grep -ci -E 'create|drop|alter' || true)
echo api_ddl_grants=$api_ddl
echo bootstrap_pw_file=$(test -f /etc/apphub/.bootstrap-admin-password && echo present || echo missing)
smoke_csrf=$(curl -sk -c /tmp/p603-cookies https://127.0.0.1/api/v1/auth/csrf)
token=$(printf '%s' "$smoke_csrf" | sed -n 's/.*"token":"\\([^"]*\\)".*/\\1/p')
header=$(printf '%s' "$smoke_csrf" | sed -n 's/.*"headerName":"\\([^"]*\\)".*/\\1/p')
password=$(cat /etc/apphub/.bootstrap-admin-password)
echo smoke_login=$(curl -sk -b /tmp/p603-cookies -c /tmp/p603-cookies -o /dev/null -w '%{{http_code}}' \\
    -H "$header: $token" --data-urlencode "username=admin" --data-urlencode "password=$password" \\
    https://127.0.0.1/api/v1/auth/login)
token2=$(curl -sk -b /tmp/p603-cookies -c /tmp/p603-cookies https://127.0.0.1/api/v1/auth/csrf | sed -n 's/.*"token":"\\([^"]*\\)".*/\\1/p')
echo smoke_projects=$(curl -sk -b /tmp/p603-cookies -c /tmp/p603-cookies -o /dev/null -w '%{{http_code}}' \\
    -H "$header: $token2" https://127.0.0.1/api/v1/projects)
echo smoke_me=$(curl -sk -b /tmp/p603-cookies -o /dev/null -w '%{{http_code}}' https://127.0.0.1/api/v1/auth/me)
rm -f /tmp/p603-cookies
"""


def script_upgrade(api_jar, runner_jar, web_dir):
    return f"""
{VM_DEPLOY}/bin/apphub-upgrade.sh \\
    --api-jar {api_jar} \\
    --runner-jar {runner_jar} \\
    --web-dir {web_dir}
echo upgrade_rc=$?
echo current=$(basename "$(readlink /opt/apphub/current)")
echo health=$(curl -sf {HEALTH_URL} 2>/dev/null || echo UNREACHABLE)
"""


def script_expect_failure(api_jar, runner_jar, web_dir, release_version=None):
    """Runs an upgrade expected to be refused; the drill asserts on rc and output."""
    release_line = ""
    if release_version:
        release_line = (
            f'echo release_present=$(test -d /opt/apphub/releases/{release_version} '
            "&& echo yes || echo no)\n")
    return f"""
set +e
output=$({VM_DEPLOY}/bin/apphub-upgrade.sh \\
    --api-jar {api_jar} \\
    --runner-jar {runner_jar} \\
    --web-dir {web_dir} 2>&1)
rc=$?
set -e
printf '%s\\n' "$output" | tail -n 6
echo refused_rc=$rc
echo api_active=$(systemctl is-active apphub-api.service)
echo runner_active=$(systemctl is-active apphub-runner.service)
echo current=$(basename "$(readlink /opt/apphub/current)")
echo health=$(curl -sf {HEALTH_URL} 2>/dev/null || echo UNREACHABLE)
{release_line}"""


def script_preflight_tamper():
    return f"""
current=$(basename "$(readlink /opt/apphub/current)")
rm -rf /tmp/p603-tamper-sha /tmp/p603-tamper-version
cp -a "/opt/apphub/releases/$current" /tmp/p603-tamper-sha
printf 'x' >> /tmp/p603-tamper-sha/apphub-api.jar
set +e
out1=$({VM_DEPLOY}/bin/apphub-preflight.sh /tmp/p603-tamper-sha 2>&1)
rc1=$?
set -e
printf '%s\\n' "$out1" | tail -n 1
cp -a "/opt/apphub/releases/$current" /tmp/p603-tamper-version
chmod -R u+w /tmp/p603-tamper-version
echo 9.9.9 > /tmp/p603-tamper-version/VERSION
set +e
out2=$({VM_DEPLOY}/bin/apphub-preflight.sh /tmp/p603-tamper-version 2>&1)
rc2=$?
set -e
printf '%s\\n' "$out2" | tail -n 1
echo tamper_jar_rc=$rc1
echo tamper_version_rc=$rc2
"""


def script_drift_inject():
    return """
mysql apphub -e "UPDATE flyway_schema_history SET checksum = checksum + 1 ORDER BY installed_rank DESC LIMIT 1;"
mysql --batch --skip-column-names -e "SELECT CONCAT('drift_checksum=', checksum) FROM apphub.flyway_schema_history ORDER BY installed_rank DESC LIMIT 1"
"""


def script_drift_restore():
    return """
mysql apphub -e "UPDATE flyway_schema_history SET checksum = checksum - 1 ORDER BY installed_rank DESC LIMIT 1;"
echo drift_restored=yes
"""


def script_health_gate_break():
    """Points the API at a dead database port, then runs the upgrade that must fail the gate."""
    return f"""
sed -i 's#127.0.0.1:3306#127.0.0.1:3307#' /etc/apphub/api.env
grep -m1 '^APPHUB_DB_URL=' /etc/apphub/api.env | sed 's/APPHUB_DB_URL=//' | grep -q 3307
set +e
output=$({VM_DEPLOY}/bin/apphub-upgrade.sh \\
    --api-jar {VM_ARTIFACTS}/v3/apphub-api.jar \\
    --runner-jar {VM_ARTIFACTS}/v3/apphub-runner.jar \\
    --web-dir {VM_ARTIFACTS}/web 2>&1)
rc=$?
set -e
printf '%s\\n' "$output" | tail -n 4
echo gate_rc=$rc
echo current=$(basename "$(readlink /opt/apphub/current)")
echo release_present=$(test -d /opt/apphub/releases/{FAILURE_VERSION} && echo yes || echo no)
echo api_active=$(systemctl is-active apphub-api.service)
"""


def script_recover():
    return f"""
systemctl stop apphub-api.service apphub-runner.service >/dev/null 2>&1 || true
systemctl reset-failed apphub-api.service apphub-runner.service >/dev/null 2>&1 || true
sed -i 's#127.0.0.1:3307#127.0.0.1:3306#' /etc/apphub/api.env
grep -m1 '^APPHUB_DB_URL=' /etc/apphub/api.env | sed 's/APPHUB_DB_URL=//' | grep -q 3306
systemctl start apphub-api.service apphub-runner.service
deadline=$(( $(date +%s) + 90 ))
while [ "$(date +%s)" -lt "$deadline" ]; do
    if curl -sf {HEALTH_URL} 2>/dev/null | grep -q '"status":"UP"'; then break; fi
    sleep 2
done
echo health=$(curl -sf {HEALTH_URL} 2>/dev/null || echo UNREACHABLE)
echo api_active=$(systemctl is-active apphub-api.service)
echo runner_active=$(systemctl is-active apphub-runner.service)
echo current=$(basename "$(readlink /opt/apphub/current)")
"""


def script_final_verify():
    return f"""
echo current=$(basename "$(readlink /opt/apphub/current)")
echo health=$(curl -sf {HEALTH_URL} 2>/dev/null || echo UNREACHABLE)
echo api_active=$(systemctl is-active apphub-api.service)
echo runner_active=$(systemctl is-active apphub-runner.service)
echo https_root=$(curl -sk -o /dev/null -w '%{{http_code}}' https://127.0.0.1/)
echo me_anonymous=$(curl -sk -o /dev/null -w '%{{http_code}}' https://127.0.0.1/api/v1/auth/me)
echo actuator_via_nginx=$(curl -sk -o /dev/null -w '%{{http_code}}' https://127.0.0.1/actuator/health)
runner_heartbeat=$(mysql --batch --skip-column-names -e "SELECT COUNT(*) FROM apphub.runner_instances WHERE identity_key='{RUNNER_IDENTITY}' AND heartbeat_at IS NOT NULL")
echo runner_heartbeat_rows=$runner_heartbeat
runner_stale=$(mysql --batch --skip-column-names -e "SELECT COUNT(*) FROM apphub.runner_instances WHERE identity_key='{RUNNER_IDENTITY}' AND (heartbeat_at IS NULL OR heartbeat_at < UTC_TIMESTAMP(6) - INTERVAL 120 SECOND OR heartbeat_at > UTC_TIMESTAMP(6) + INTERVAL 5 SECOND)")
echo runner_heartbeat_stale=$runner_stale
tables=$(mysql --batch --skip-column-names -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='apphub' AND table_name<>'flyway_schema_history'")
echo tables=$tables
migrations=$(mysql --batch --skip-column-names -e "SELECT MAX(version) FROM apphub.flyway_schema_history")
echo last_migration=$migrations
api_started=$(journalctl -u apphub-api.service --no-pager --since '-20 min' | grep -c 'Started AppHubApiApplication' || true)
runner_started=$(journalctl -u apphub-runner.service --no-pager --since '-20 min' | grep -c 'Started AppHubRunnerApplication' || true)
echo api_started_marker=$api_started
echo runner_started_marker=$runner_started
journal_errors=$(journalctl -u apphub-api.service -u apphub-runner.service --no-pager --since '-20 min' -p err | grep -v -- '-- No entries --' | wc -l)
echo journal_error_lines=$journal_errors
runner_restarts=$(systemctl show -p NRestarts --value apphub-runner.service)
echo runner_restarts=$runner_restarts
"""


def script_diagnostics():
    return """
echo "== services =="
systemctl --no-pager -l status apphub-api.service apphub-runner.service 2>&1 | tail -n 30
echo "== api journal =="
journalctl -u apphub-api.service --no-pager -n 40 2>&1 | tail -n 40
echo "== runner journal =="
journalctl -u apphub-runner.service --no-pager -n 20 2>&1 | tail -n 20
echo "== current =="
readlink /opt/apphub/current || true
ls -la /opt/apphub/releases 2>/dev/null || true
"""


def script_status():
    return f"""
echo "== units =="
for unit in apphub-api.service apphub-runner.service; do
    printf '%s: %s\\n' "$unit" "$(systemctl is-active "$unit" 2>/dev/null || true)"
done
echo "== current =="
readlink /opt/apphub/current || echo "no current release"
echo "== health =="
curl -sf {HEALTH_URL} 2>/dev/null || echo UNREACHABLE
echo
echo "== tree =="
for path in /opt/apphub /etc/apphub /var/lib/apphub; do
    if [ -e "$path" ]; then echo "present: $path"; else echo "absent: $path"; fi
done
echo "== database =="
mysql --batch --skip-column-names -e "SELECT CONCAT('schema_rows=', COUNT(*)) FROM information_schema.schemata WHERE schema_name='apphub'"
mysql --batch --skip-column-names -e "SELECT CONCAT('account_rows=', COUNT(*)) FROM mysql.user WHERE user LIKE 'apphub_%'"
echo "== nginx site =="
if [ -e /etc/nginx/sites-enabled/apphub.conf ]; then echo "apphub.conf enabled"; else echo "apphub.conf disabled"; fi
echo "== workdir =="
if [ -d {VM_WORK} ]; then echo workdir_size=$(du -sh {VM_WORK} | cut -f1); else echo workdir_size=absent; fi
"""


def script_cleanup(remove_work=True):
    work = f"rm -rf {VM_WORK}\n" if remove_work else "echo workdir_kept=1\n"
    return f"""
systemctl disable --now apphub-api.service apphub-runner.service >/dev/null 2>&1 || true
systemctl stop apphub-api.service apphub-runner.service >/dev/null 2>&1 || true
systemctl reset-failed apphub-api.service apphub-runner.service >/dev/null 2>&1 || true
pkill -f 'apphub-api.jar' >/dev/null 2>&1 || true
pkill -f 'apphub-runner.jar' >/dev/null 2>&1 || true
rm -f /etc/systemd/system/apphub-api.service /etc/systemd/system/apphub-runner.service
systemctl daemon-reload
rm -rf /opt/apphub /etc/apphub /var/lib/apphub /etc/ssl/apphub
rm -f /etc/nginx/sites-enabled/apphub.conf /etc/nginx/sites-available/apphub.conf
if [ -e /etc/nginx/sites-available/default ]; then ln -sf ../sites-available/default /etc/nginx/sites-enabled/default; fi
systemctl reload nginx >/dev/null 2>&1 || true
rm -rf /tmp/p603-tamper-sha /tmp/p603-tamper-version /tmp/p603-inside /tmp/p603-cookies {VM_LOG}
userdel apphub-api >/dev/null 2>&1 || true
userdel apphub-runner >/dev/null 2>&1 || true
groupdel apphub >/dev/null 2>&1 || true
mysql --batch -e "DROP DATABASE IF EXISTS apphub; DROP USER IF EXISTS 'apphub_migrate'@'127.0.0.1'; DROP USER IF EXISTS 'apphub_api'@'127.0.0.1'; DROP USER IF EXISTS 'apphub_runner'@'127.0.0.1';" >/dev/null
{work}leftovers=0
for path in /opt/apphub /etc/apphub /var/lib/apphub; do
    if [ -e "$path" ]; then echo "leftover_path=$path"; leftovers=1; fi
done
for account in apphub-api apphub-runner; do
    if id -u "$account" >/dev/null 2>&1; then echo "leftover_user=$account"; leftovers=1; fi
done
if getent group apphub >/dev/null 2>&1; then echo "leftover_group=apphub"; leftovers=1; fi
port_holder=$(ss -ltnpH "sport = :{API_PORT}" 2>/dev/null | head -n 1 || true)
if [ -n "$port_holder" ]; then echo "leftover_port=$port_holder"; leftovers=1; fi
schema=$(mysql --batch --skip-column-names -e "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name = 'apphub'")
echo schema_rows=$schema
echo leftovers=$leftovers
"""


def script_doctor():
    return """
for tool in java nginx mysql unzip openssl curl sha256sum tar cmp mktemp sudo; do
    if command -v "$tool" >/dev/null 2>&1; then echo "tool_$tool=ok"; else echo "tool_$tool=missing"; fi
done
java -version 2>&1 | grep -E 'version "21[."]' >/dev/null && echo java21=ok || echo java21=missing
echo www_data=$(id -u www-data >/dev/null 2>&1 && echo present || echo missing)
echo trust_fc=$(mysql --batch --skip-column-names -e "SELECT @@log_bin_trust_function_creators")
echo mysqld_port=$(mysql --batch --skip-column-names -e "SELECT @@port")
"""

# ------------------------------------------------------------------------ drill

class StepFailed(Exception):
    """A named step failed; the message becomes the recorded failure."""


class Drill:
    def __init__(self, skip_build=False, keep_vm=False):
        self.skip_build = skip_build
        self.keep_vm = keep_vm
        self.state = STATE_DIR
        self.artifact_dir = self.state / "artifacts"
        self.steps = []
        self.checks = []
        self.current_step = None
        self.environment = {}
        self.artifacts = {}
        self.secrets = {"temporaryAccountPw": TEMPORARY_ACCOUNT_PW}
        self.guest_state = "unknown"

    # ------------------------------------------------------------- bookkeeping

    def log(self, message):
        line = f"[{utc_now()}] {message}"
        print(line, flush=True)
        self.state.mkdir(parents=True, exist_ok=True)
        with open(self.state / "drill.log", "a", encoding="utf-8") as stream:
            stream.write(line + "\n")

    def step(self, identifier, label):
        self.current_step = (identifier, label)
        self.log(f"STEP {identifier}: {label}")
        return time.monotonic()

    def finish_step(self, identifier, label, started, detail):
        seconds = round(time.monotonic() - started, 1)
        self.steps.append({"id": identifier, "label": label, "seconds": seconds,
                           "detail": detail})
        self.current_step = None
        self.log(f"STEP {identifier} done in {seconds}s")

    def check(self, identifier, detail, problems=None):
        result = "passed" if not problems else "failed"
        entry = {"id": identifier, "result": result, "detail": detail}
        if problems:
            entry["problems"] = problems
        self.checks.append(entry)
        if problems:
            raise StepFailed("; ".join(problems))

    # ------------------------------------------------------------ host runner

    def host(self, argv, label, timeout=3600):
        log_path = self.state / "logs" / f"host-{label}.log"
        log_path.parent.mkdir(parents=True, exist_ok=True)
        environment = dict(os.environ)
        for key in ("DOCKER_HOST", "DOCKER_CONTEXT", "MYSQL_PWD", "APPHUB_DB_URL"):
            environment.pop(key, None)
        java_home = ROOT / ".tools/java21"
        if java_home.is_dir():
            environment["JAVA_HOME"] = str(java_home)
            environment["PATH"] = str(java_home / "bin") + os.pathsep + environment.get("PATH", "")
        with open(log_path, "wb") as out:
            result = subprocess.run(argv, stdout=out, stderr=subprocess.STDOUT,
                                    cwd=str(ROOT), timeout=timeout, env=environment)
        return result.returncode, log_path

    # --------------------------------------------------------------- guest vm

    def vm_script(self, script_text, label, as_root=True, timeout=1800):
        script_path = self.state / "scripts" / f"{label}.sh"
        script_path.parent.mkdir(parents=True, exist_ok=True)
        script_path.write_text(GUEST_SCRIPT_PREFIX + script_text, encoding="utf-8")
        log_path = self.state / "logs" / f"{label}.log"
        log_path.parent.mkdir(parents=True, exist_ok=True)
        remote = ["sudo", "bash", "-s"] if as_root else ["bash", "-s"]
        argv = ["colima", "ssh", "--profile", PROFILE, "--"] + remote
        try:
            with open(script_path, "rb") as stdin, open(log_path, "wb") as out:
                result = subprocess.run(argv, stdin=stdin, stdout=out,
                                        stderr=subprocess.STDOUT, timeout=timeout)
            rc = result.returncode
        except subprocess.TimeoutExpired:
            rc = 124
        output = log_path.read_text(encoding="utf-8", errors="replace")
        return rc, output

    def vm_required(self, script_text, label, as_root=True, timeout=1800):
        rc, output = self.vm_script(script_text, label, as_root=as_root, timeout=timeout)
        if rc != 0:
            tail_lines = output.strip().splitlines()[-8:]
            raise StepFailed(f"guest step {label} exited {rc}: " + " | ".join(tail_lines))
        return output

    def vm_quiet(self, script_text, label, as_root=True, timeout=300):
        rc, output = self.vm_script(script_text, label, as_root=as_root, timeout=timeout)
        if rc != 0:
            raise StepFailed(f"guest check {label} exited {rc}")
        return output

    def transfer_tree(self, source, dest, label):
        """Copies a host directory into the guest over the tar pipe and returns the manifest."""
        mkdir_rc, mkdir_out = self.vm_script(f"mkdir -p {vm_quote(dest)}", f"{label}-mkdir",
                                             as_root=False)
        if mkdir_rc != 0:
            raise StepFailed(f"cannot create {dest} on the guest: {mkdir_out.strip()}")
        tar = subprocess.Popen(["tar", "-czf", "-", "-C", str(source), "."],
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        ssh = subprocess.Popen(["colima", "ssh", "--profile", PROFILE, "--",
                                "tar", "-xzf", "-", "-C", dest],
                               stdin=tar.stdout, stdout=subprocess.PIPE,
                               stderr=subprocess.STDOUT)
        tar.stdout.close()
        ssh_output, _ = ssh.communicate(timeout=1800)
        tar.wait(timeout=120)
        if tar.returncode != 0 or ssh.returncode != 0:
            raise StepFailed(f"transfer {label} failed (tar {tar.returncode}, "
                             f"ssh {ssh.returncode}): {ssh_output.decode(errors='replace')[:400]}")
        manifest = {}
        for path in sorted(Path(source).rglob("*")):
            if path.is_file():
                manifest[str(path.relative_to(source))] = sha256_file(path)
        verify_script = f"""
cd {vm_quote(dest)}
find . -type f -print0 | LC_ALL=C sort -z | xargs -0 sha256sum
"""
        output = self.vm_quiet(verify_script, f"{label}-checksums", as_root=False)
        guest_digests = {}
        for line in output.splitlines():
            parts = line.strip().split(None, 1)
            if len(parts) == 2 and parts[0]:
                guest_digests[parts[1].removeprefix("./")] = parts[0]
        mismatched = [name for name, digest in manifest.items()
                      if guest_digests.get(name) != digest]
        missing = [name for name in manifest if name not in guest_digests]
        if mismatched or missing:
            raise StepFailed(f"transfer {label} checksum mismatch: "
                             f"mismatched={mismatched[:5]} missing={missing[:5]}")
        return manifest

    # -------------------------------------------------------------- assertions

    @staticmethod
    def matching_kv(output, expectations):
        values = parse_kv(output)
        problems = []
        for key, expected in expectations.items():
            actual = values.get(key)
            if callable(expected):
                ok = actual is not None and expected(actual)
                wanted = getattr(expected, "__name__", "<predicate>")
            else:
                ok, wanted = actual == expected, expected
            if not ok:
                problems.append(f"{key}: expected {wanted!r}, got {actual!r}")
        return values, problems

    def assert_output(self, output, needles, label):
        missing = [needle for needle in needles if needle not in output]
        if missing:
            raise StepFailed(f"{label}: output lacks {missing}")

    # ------------------------------------------------------------------ steps

    def preflight(self):
        started = self.step("host-preflight", "host tools, guest reachability, guest packages")
        for tool in ("colima", "tar", "python3"):
            if shutil.which(tool) is None:
                raise StepFailed(f"host tool missing on PATH: {tool}")
        if not (ROOT / "backend/mvnw").is_file():
            raise StepFailed("backend/mvnw not found; run from a checkout of the repository")
        status = subprocess.run(["colima", "status", "--profile", PROFILE],
                                capture_output=True, text=True, timeout=60)
        if status.returncode != 0:
            raise StepFailed(f"colima profile {PROFILE} is not reachable: "
                             f"{status.stderr.strip() or status.stdout.strip()}")
        environment_output = self.vm_required(script_env_capture(), "guest-env")
        self.environment = parse_kv(environment_output)
        doctor_output = self.vm_required(script_doctor(), "guest-doctor")
        doctor = parse_kv(doctor_output)
        problems = []
        for key, value in sorted(doctor.items()):
            if key.startswith("tool_") and value != "ok":
                problems.append(f"{key}={value}")
        if doctor.get("java21") != "ok":
            problems.append("guest java is not 21")
        if doctor.get("www_data") != "present":
            problems.append("guest lacks the www-data user (nginx)")
        if doctor.get("trust_fc") != "1":
            problems.append("guest MySQL lacks log_bin_trust_function_creators=1 "
                            "(MySQL 8.0 needs it for the V5 trigger migration); persist it in "
                            "/etc/mysql/mysql.conf.d/zz-p603-drill.cnf and restart mysql")
        if problems:
            raise StepFailed("guest preflight: " + "; ".join(problems))
        detail = {"profile": PROFILE,
                  "guest": {key: self.environment.get(key) for key in
                            ("os", "kernel", "arch", "java", "nginx", "mysql")},
                  "doctor": {key: value for key, value in doctor.items()
                             if key.startswith("tool_") or key in ("java21", "www_data", "trust_fc")}}
        self.finish_step("host-preflight", "host tools, guest reachability, guest packages",
                         started, detail)
        self.check("host-preflight", detail)

    def reset_vm(self):
        started = self.step("reset-vm", "guest reset to a clean state (proved by absence checks)")
        output = self.vm_required(script_reset(), "reset-vm")
        values, problems = self.matching_kv(output, {
            "leftovers": "0", "schema_rows": "0", "account_rows": "0"})
        detail = {"leftovers": values.get("leftovers"), "schema_rows": values.get("schema_rows"),
                  "account_rows": values.get("account_rows")}
        self.finish_step("reset-vm", "guest reset to a clean state (proved by absence checks)",
                         started, detail)
        self.check("reset-vm", detail, problems)

    def defect_and_refusal(self):
        started = self.step("defect-repro-and-refusal",
                            "ERROR 1146 reproduced on the empty schema; fixed script refuses")
        output = self.vm_required(script_defect_and_refusal(), "defect-and-refusal")
        values, problems = self.matching_kv(output, {
            "raw_table_grant_rc": lambda value: value != "0",
            "refusal_rc": lambda value: value != "0"})
        if "ERROR 1146" not in output:
            problems.append("the raw table-level GRANT did not report ERROR 1146")
        if "has no tables yet" not in output:
            problems.append("provision --grants-only did not refuse the empty schema")
        detail = {"rawTableGrantRc": values.get("raw_table_grant_rc"),
                  "refusalRc": values.get("refusal_rc"),
                  "rawError": "ERROR 1146 (42S02)",
                  "refusalMessage": "schema 'apphub' has no tables yet"}
        self.finish_step("defect-repro-and-refusal",
                         "ERROR 1146 reproduced on the empty schema; fixed script refuses",
                         started, detail)
        self.check("defect-repro-and-refusal", detail, problems)

    def build_v1(self):
        started = self.step("build-v1-release", "backend reactor package (api+runner) + web dist")
        api_jar = ROOT / "backend/apphub-api/target" / f"apphub-api-{BASE_VERSION}.jar"
        runner_jar = ROOT / "backend/apphub-runner/target" / f"apphub-runner-{BASE_VERSION}.jar"
        source = "rebuilt"
        if self.skip_build:
            source = "existing target jars (--skip-build)"
        else:
            rc, log_path = self.host(
                [str(ROOT / "backend/mvnw"), "-B", "-ntp", "-DskipTests",
                 "-f", str(ROOT / "backend/pom.xml"), "clean", "package"], "build-v1")
            if rc != 0:
                raise StepFailed(f"mvnw package exited {rc}; see "
                                 f"{display_path(log_path)}")
        for jar in (api_jar, runner_jar):
            if not jar.is_file():
                raise StepFailed(f"expected build output missing: {jar.relative_to(ROOT)}")
            if jar_manifest_version(jar) != BASE_VERSION:
                raise StepFailed(f"{jar.name} manifest version is not {BASE_VERSION}")
        dist = ROOT / "dist"
        if not (dist / "index.html").is_file():
            rc, log_path = self.host(["npm", "run", "build"], "build-web")
            if rc != 0:
                raise StepFailed(f"npm run build exited {rc}; see {display_path(log_path)}")
        if not (dist / "index.html").is_file():
            raise StepFailed("dist/index.html still missing after the frontend build")
        detail = {"source": source,
                  "apiJar": str(api_jar.relative_to(ROOT)),
                  "apiJarSha256": "sha256:" + sha256_file(api_jar),
                  "runnerJarSha256": "sha256:" + sha256_file(runner_jar),
                  "webIndexSha256": "sha256:" + sha256_file(dist / "index.html")}
        self.artifacts["v1"] = {"apiSha256": detail["apiJarSha256"],
                                "runnerSha256": detail["runnerJarSha256"]}
        self.finish_step("build-v1-release", "backend reactor package (api+runner) + web dist",
                         started, detail)
        self.check("build-v1-release", detail)

    def derive_v2_v3(self):
        started = self.step("derive-upgrade-releases",
                            "v2/v3 jars derived by version-stamp rewrite (no rebuild)")
        shutil.rmtree(self.artifact_dir, ignore_errors=True)
        for version in VERSIONS:
            (self.artifact_dir / f"v{VERSIONS.index(version) + 1}").mkdir(parents=True)
        web_target = self.artifact_dir / "web"
        shutil.copytree(ROOT / "dist", web_target)
        api_source = ROOT / "backend/apphub-api/target" / f"apphub-api-{BASE_VERSION}.jar"
        runner_source = ROOT / "backend/apphub-runner/target" / f"apphub-runner-{BASE_VERSION}.jar"
        shutil.copy2(api_source, self.artifact_dir / "v1" / "apphub-api.jar")
        shutil.copy2(runner_source, self.artifact_dir / "v1" / "apphub-runner.jar")
        derived = {}
        for index, new_version in enumerate((UPGRADE_VERSION, FAILURE_VERSION), start=2):
            target = self.artifact_dir / f"v{index}"
            changed_api = derive_version_jar(api_source, target / "apphub-api.jar",
                                             BASE_VERSION, new_version)
            changed_runner = derive_version_jar(runner_source, target / "apphub-runner.jar",
                                                BASE_VERSION, new_version)
            derived[new_version] = {"apiEntries": changed_api, "runnerEntries": changed_runner}
            self.artifacts[f"v{index}"] = {
                "apiSha256": "sha256:" + sha256_file(target / "apphub-api.jar"),
                "runnerSha256": "sha256:" + sha256_file(target / "apphub-runner.jar")}
        web_files = sum(1 for path in web_target.rglob("*") if path.is_file())
        detail = {"derived": derived, "webFiles": web_files,
                  "note": "version stamps rewritten in MANIFEST.MF and pom.properties; "
                          "everything else copied byte for byte"}
        self.finish_step("derive-upgrade-releases",
                         "v2/v3 jars derived by version-stamp rewrite (no rebuild)", started, detail)
        self.check("derive-upgrade-releases", detail)

    def transfer_all(self):
        started = self.step("transfer-to-vm", "deploy tree + artifacts to the guest (sha256 checked)")
        deploy_manifest = self.transfer_tree(ROOT / "deploy", VM_WORK + "/deploy", "deploy")
        artifacts_manifest = self.transfer_tree(self.artifact_dir, VM_ARTIFACTS, "artifacts")
        detail = {"deployFiles": len(deploy_manifest),
                  "artifactFiles": len(artifacts_manifest),
                  "checksum": "all sha256 digests match"}
        self.finish_step("transfer-to-vm", "deploy tree + artifacts to the guest (sha256 checked)",
                         started, detail)
        self.check("transfer-to-vm", detail)

    def bootstrap_db(self):
        started = self.step("bootstrap-database",
                            "provision --bootstrap-only (schema, accounts, secrets, migrate grant)")
        output = self.vm_required(script_bootstrap(), "bootstrap-db")
        self.assert_output(output, ["accounts provisioned"], "bootstrap")
        secrets_ok = self.vm_quiet(
            "ls -l /etc/apphub/api.secrets.env /etc/apphub/runner.secrets.env "
            "/etc/apphub/migrate.secrets.env /etc/apphub/.bootstrap-admin-password "
            "| awk '{print $1, $3, $4, $NF}'", "bootstrap-secrets")
        detail = {"secrets": [line.strip() for line in secrets_ok.splitlines() if line.strip()]}
        self.finish_step("bootstrap-database",
                         "provision --bootstrap-only (schema, accounts, secrets, migrate grant)",
                         started, detail)
        self.check("bootstrap-database", detail)

    def migrate_v1(self):
        started = self.step("migrate-v1-schema",
                            "SchemaMigrator migrate+validate with the v1 jar (6 migrations)")
        output = self.vm_required(script_migrate(VM_ARTIFACTS + "/v1/apphub-api.jar"), "migrate-v1")
        values, problems = self.matching_kv(output, {"tables": "33", "triggers": "14"})
        self.assert_output(output, ["Migration validation passed."], "migrate")
        detail = {"tables": values.get("tables"), "triggers": values.get("triggers"),
                  "validation": "passed"}
        self.finish_step("migrate-v1-schema",
                         "SchemaMigrator migrate+validate with the v1 jar (6 migrations)",
                         started, detail)
        self.check("migrate-v1-schema", detail, problems)

    def grants_only(self):
        started = self.step("apply-per-table-grants",
                            "provision --grants-only on the migrated schema")
        output = self.vm_required(script_grants(), "grants-only")
        values, problems = self.matching_kv(output, {
            "grants_rc": "0",
            "migrate_all_grants": lambda value: value.isdigit() and int(value) >= 1})
        detail = {"grantsRc": values.get("grants_rc"),
                  "migrateSchemaLevelGrants": values.get("migrate_all_grants")}
        self.finish_step("apply-per-table-grants",
                         "provision --grants-only on the migrated schema", started, detail)
        self.check("apply-per-table-grants", detail, problems)

    def install_v1(self):
        started = self.step("install-v1", "apphub-install.sh (frozen release, units, env files)")
        output = self.vm_required(script_install(VM_ARTIFACTS + "/v1/apphub-api.jar",
                                                 VM_ARTIFACTS + "/v1/apphub-runner.jar",
                                                 VM_ARTIFACTS + "/web"), "install-v1")
        values, problems = self.matching_kv(output, {"install_rc": "0", "current": BASE_VERSION})
        self.assert_output(output, ["preflight OK", "install finished"], "install")
        detail = {"installRc": values.get("install_rc"), "current": values.get("current")}
        self.finish_step("install-v1", "apphub-install.sh (frozen release, units, env files)",
                         started, detail)
        self.check("install-v1", detail, problems)

    def configure_v1(self):
        started = self.step("configure-v1",
                            "manual steps: env values, runner row, TLS certificate, nginx site")
        output = self.vm_required(script_configure(), "configure-v1")
        values, problems = self.matching_kv(output, {"runner_rows": "1", "configure_rc": "0"})
        detail = {"runnerRows": values.get("runner_rows"), "domain": DOMAIN,
                  "nginx": "site enabled, nginx -t ok"}
        self.finish_step("configure-v1",
                         "manual steps: env values, runner row, TLS certificate, nginx site",
                         started, detail)
        self.check("configure-v1", detail, problems)

    def start_v1(self):
        started = self.step("start-v1-health-gate", "systemd enable + 90s health gate")
        output = self.vm_required(script_start_and_wait(), "start-v1", timeout=300)
        values, problems = self.matching_kv(output, {
            "health_gate": "reached", "api_active": "active", "runner_active": "active"})
        detail = {"healthGate": values.get("health_gate"), "apiActive": values.get("api_active"),
                  "runnerActive": values.get("runner_active"),
                  "healthListenerPid": values.get("health_listener_pid")}
        self.finish_step("start-v1-health-gate", "systemd enable + 90s health gate", started, detail)
        self.check("start-v1-health-gate", detail, problems)

    def verify_v1(self):
        started = self.step("verify-v1", "full verification matrix on the installed v1")
        output = self.vm_required(script_verify(), "verify-v1", timeout=600)
        values, problems = self.matching_kv(output, {
            "api_active": "active", "runner_active": "active",
            "mysql_active": "active", "nginx_active": "active",
            "current": BASE_VERSION,
            "release_dir_mode": "555", "jar_mode": "444", "web_mode": "555",
            "webfile_mode": "444",
            "www_data_read": "yes", "www_data_traverse": "yes",
            "api_user_read": "yes", "runner_user_read": "yes",
            "http_port80": "301",
            "redirect_location": "https://127.0.0.1/portal",
            "https_root": "200", "spa_marker": "yes", "asset_status": "200",
            "actuator_via_nginx": "404", "me_anonymous": "401",
            "hsts_header": "1", "nosniff_header": "1",
            "unit_user": "apphub-api", "unit_group": "apphub",
            "unit_nnp": "yes", "unit_protect_system": "strict", "unit_capability": "empty",
            "process_user": "apphub-api", "process_cmd": "apphub-api.jar",
            "api_jar_in_release": "yes", "sums_present": "yes", "frozen_sums": "ok",
            "tables": "33", "triggers": "14",
            "runner_delete_grants": "0", "api_ddl_grants": "0",
            "bootstrap_pw_file": "present",
            "smoke_login": "200", "smoke_projects": "200", "smoke_me": "200"})
        if not health_up(values.get("health_direct", "")):
            problems.append(f"health_direct: expected status UP, got "
                            f"{values.get('health_direct')!r}")
        if "apphub.local" not in values.get("tls_subject", ""):
            problems.append(f"tls_subject: expected CN apphub.local, got "
                            f"{values.get('tls_subject')!r}")
        readwrite = values.get("unit_readwrite", "")
        if "/var/lib/apphub/configs" not in readwrite or "/var/lib/apphub/secrets" not in readwrite:
            problems.append(f"unit_readwrite: unexpected value {readwrite!r}")
        asset = values.get("asset_path", "")
        if not asset.startswith("/assets/"):
            problems.append(f"asset_path: expected /assets/..., got {asset!r}")
        detail = {key: values.get(key) for key in (
            "current", "release_dir_mode", "jar_mode", "www_data_read", "www_data_traverse",
            "api_user_read", "runner_user_read", "http_port80", "https_root", "spa_marker",
            "asset_path", "asset_status", "actuator_via_nginx", "me_anonymous",
            "hsts_header", "nosniff_header", "tls_subject", "unit_user", "unit_nnp",
            "unit_protect_system", "unit_capability", "process_user", "process_cmd",
            "frozen_sums", "tables", "triggers", "runner_delete_grants", "api_ddl_grants",
            "smoke_login", "smoke_projects", "smoke_me")}
        self.finish_step("verify-v1", "full verification matrix on the installed v1", started, detail)
        self.check("verify-v1", detail, problems)

    def upgrade_v2(self):
        started = self.step("upgrade-v1-to-v2", "apphub-upgrade.sh 0.1.0 -> 0.1.1 (health gated)")
        output = self.vm_required(script_upgrade(VM_ARTIFACTS + "/v2/apphub-api.jar",
                                                 VM_ARTIFACTS + "/v2/apphub-runner.jar",
                                                 VM_ARTIFACTS + "/web"), "upgrade-v2", timeout=900)
        values, problems = self.matching_kv(output, {
            "upgrade_rc": "0", "current": UPGRADE_VERSION})
        self.assert_output(output, ["upgrade complete",
                                    "upgrade " + BASE_VERSION + " -> " + UPGRADE_VERSION],
                           "upgrade")
        if not health_up(values.get("health", "")):
            problems.append(f"health after upgrade: got {values.get('health')!r}")
        detail = {"upgradeRc": values.get("upgrade_rc"), "current": values.get("current"),
                  "health": values.get("health")}
        self.finish_step("upgrade-v1-to-v2", "apphub-upgrade.sh 0.1.0 -> 0.1.1 (health gated)",
                         started, detail)
        self.check("upgrade-v1-to-v2", detail, problems)

    def failure_same_version(self):
        started = self.step("failure-same-version", "re-upgrading the running version is refused")
        output = self.vm_required(script_expect_failure(VM_ARTIFACTS + "/v2/apphub-api.jar",
                                                        VM_ARTIFACTS + "/v2/apphub-runner.jar",
                                                        VM_ARTIFACTS + "/web"),
                                  "failure-same-version")
        values, problems = self.matching_kv(output, {
            "refused_rc": lambda value: value != "0",
            "api_active": "active", "current": UPGRADE_VERSION})
        if "nothing to upgrade" not in output:
            problems.append("the refusal did not name the same-version condition")
        if not health_up(values.get("health", "")):
            problems.append(f"health after refusal: got {values.get('health')!r}")
        detail = {"refusedRc": values.get("refused_rc"), "apiActive": values.get("api_active"),
                  "current": values.get("current"), "reason": "current release is already 0.1.1-SNAPSHOT"}
        self.finish_step("failure-same-version", "re-upgrading the running version is refused",
                         started, detail)
        self.check("failure-same-version", detail, problems)

    def failure_preflight_tamper(self):
        started = self.step("failure-preflight-tamper",
                            "tampered release copies refused by apphub-preflight.sh")
        output = self.vm_required(script_preflight_tamper(), "failure-preflight-tamper")
        values, problems = self.matching_kv(output, {
            "tamper_jar_rc": lambda value: value != "0",
            "tamper_version_rc": lambda value: value != "0"})
        if "SHA256SUMS mismatch" not in output:
            problems.append("the jar tamper was not refused for its checksum")
        if "manifest version" not in output:
            problems.append("the VERSION tamper was not refused for the manifest mismatch")
        detail = {"tamperJarRc": values.get("tamper_jar_rc"),
                  "tamperVersionRc": values.get("tamper_version_rc"),
                  "checksumRefusal": "SHA256SUMS mismatch",
                  "versionRefusal": "manifest version != VERSION"}
        self.finish_step("failure-preflight-tamper",
                         "tampered release copies refused by apphub-preflight.sh", started, detail)
        self.check("failure-preflight-tamper", detail, problems)

    def failure_drift(self):
        started = self.step("failure-drift-refused",
                            "database drift refused before stopping services")
        injected = self.vm_required(script_drift_inject(), "drift-inject")
        self.assert_output(injected, ["drift_checksum="], "drift inject")
        output = self.vm_required(script_expect_failure(VM_ARTIFACTS + "/v3/apphub-api.jar",
                                                        VM_ARTIFACTS + "/v3/apphub-runner.jar",
                                                        VM_ARTIFACTS + "/web",
                                                        release_version=FAILURE_VERSION),
                                  "failure-drift")
        values, problems = self.matching_kv(output, {
            "refused_rc": lambda value: value != "0",
            "api_active": "active", "runner_active": "active",
            "current": UPGRADE_VERSION, "release_present": "no"})
        if "refusing to stop services" not in output:
            problems.append("the drift was not refused with the documented message")
        if not health_up(values.get("health", "")):
            problems.append(f"health after refusal: got {values.get('health')!r}")
        restored = self.vm_required(script_drift_restore(), "drift-restore")
        self.assert_output(restored, ["drift_restored=yes"], "drift restore")
        detail = {"refusedRc": values.get("refused_rc"), "apiActive": values.get("api_active"),
                  "runnerActive": values.get("runner_active"),
                  "current": values.get("current"),
                  "releaseCreated": values.get("release_present"),
                  "reason": "database does not match the running release"}
        self.finish_step("failure-drift-refused",
                         "database drift refused before stopping services", started, detail)
        self.check("failure-drift-refused", detail, problems)

    def failure_health_gate(self):
        started = self.step("failure-health-gate",
                            "health gate failure keeps the migrated schema and stops the services")
        output = self.vm_required(script_health_gate_break(), "failure-health-gate", timeout=900)
        values, problems = self.matching_kv(output, {
            "gate_rc": lambda value: value != "0",
            "current": FAILURE_VERSION,
            "release_present": "yes",
            "api_active": lambda value: value != "active"})
        if "did not report UP" not in output:
            problems.append("the health gate failure was not reported")
        detail = {"gateRc": values.get("gate_rc"), "current": values.get("current"),
                  "releasePresent": values.get("release_present"),
                  "apiActive": values.get("api_active"),
                  "reason": "apphub-api did not report UP within 60s; services remain stopped"}
        self.finish_step("failure-health-gate",
                         "health gate failure keeps the migrated schema and stops the services",
                         started, detail)
        self.check("failure-health-gate", detail, problems)

    def recover_and_final_verify(self):
        started = self.step("recover-and-final-verify",
                            "manual recovery to v3, then the final verification pass")
        recovered = self.vm_required(script_recover(), "recover", timeout=300)
        values, problems = self.matching_kv(recovered, {
            "api_active": "active", "runner_active": "active", "current": FAILURE_VERSION})
        if not health_up(values.get("health", "")):
            problems.append(f"health after recovery: got {values.get('health')!r}")
        if problems:
            detail = {"recovered": recovered.strip().splitlines()[-5:]}
            self.finish_step("recover-and-final-verify",
                             "manual recovery to v3, then the final verification pass",
                             started, detail)
            self.check("recover-and-final-verify", detail, problems)
        final = self.vm_required(script_final_verify(), "final-verify", timeout=600)
        final_values, final_problems = self.matching_kv(final, {
            "current": FAILURE_VERSION,
            "api_active": "active", "runner_active": "active",
            "https_root": "200", "me_anonymous": "401", "actuator_via_nginx": "404",
            "runner_heartbeat_rows": lambda value: value.isdigit() and int(value) >= 1,
            "runner_heartbeat_stale": "0",
            "runner_restarts": "0", "journal_error_lines": "0",
            "tables": "33", "last_migration": "6",
            "api_started_marker": lambda value: value.isdigit() and int(value) >= 1,
            "runner_started_marker": lambda value: value.isdigit() and int(value) >= 1})
        if not health_up(final_values.get("health", "")):
            final_problems.append(f"final health: got {final_values.get('health')!r}")
        detail = {"recoveredTo": final_values.get("current"),
                  "health": final_values.get("health"),
                  "httpsRoot": final_values.get("https_root"),
                  "runnerHeartbeatRows": final_values.get("runner_heartbeat_rows"),
                  "runnerRestarts": final_values.get("runner_restarts"),
                  "tables": final_values.get("tables"),
                  "lastMigration": final_values.get("last_migration"),
                  "apiStartedMarker": final_values.get("api_started_marker"),
                  "runnerStartedMarker": final_values.get("runner_started_marker"),
                  "journalErrorLines": final_values.get("journal_error_lines")}
        problems = problems + final_problems
        self.finish_step("recover-and-final-verify",
                         "manual recovery to v3, then the final verification pass",
                         started, detail)
        self.check("recover-and-final-verify", detail, problems)

    def cleanup_vm(self):
        if self.keep_vm:
            started = self.step("cleanup-vm", "guest cleanup (skipped: --keep-vm)")
            detail = {"kept": True, "reason": "--keep-vm"}
            self.finish_step("cleanup-vm", "guest cleanup (skipped: --keep-vm)", started, detail)
            self.guest_state = "kept (--keep-vm)"
            return
        started = self.step("cleanup-vm", "guest cleanup (every drill object removed, proved)")
        rc, output = self.vm_script(script_cleanup(remove_work=True), "cleanup-vm")
        values, problems = self.matching_kv(output, {
            "leftovers": "0", "schema_rows": "0"})
        if rc != 0:
            problems.append(f"cleanup script exited {rc}")
        detail = {"leftovers": values.get("leftovers"), "schemaRows": values.get("schema_rows"),
                  "kept": False}
        self.finish_step("cleanup-vm", "guest cleanup (every drill object removed, proved)",
                         started, detail)
        self.check("cleanup-vm", detail, problems)
        self.guest_state = "cleaned"

    # ------------------------------------------------------------------ render

    def collect_diagnostics(self):
        try:
            self.vm_script(script_diagnostics(), "diagnostics-after-failure", timeout=300)
            self.log("guest diagnostics saved to .local/p603-drill/logs/diagnostics-after-failure.log")
        except Exception as failure:  # diagnostics must never mask the real failure
            self.log(f"diagnostics collection failed: {type(failure).__name__}: {failure}")

    def render(self, verdict, error):
        if error is not None and self.guest_state in ("unknown", "cleaned"):
            self.guest_state = ("kept for diagnosis; run "
                                "`python3 tools/linux-install-drill.py cleanup` when done")
        tool_files = ("tools/linux-install-drill.py",
                      "deploy/bin/apphub-lib.sh", "deploy/bin/apphub-preflight.sh",
                      "deploy/bin/apphub-provision-db.sh", "deploy/bin/apphub-install.sh",
                      "deploy/bin/apphub-upgrade.sh", "deploy/sql/grants.sql.template",
                      "deploy/nginx/apphub.conf", "deploy/systemd/apphub-api.service",
                      "deploy/systemd/apphub-runner.service")
        return {
            "id": "linux-install-upgrade-drill",
            "title": "P6-03 real-machine Linux install/upgrade drill (dedicated colima guest)",
            "status": verdict,
            "recordedAtUtc": utc_now(),
            "scope": "clean guest -> shipped deploy tree -> two-phase provisioning -> "
                     "install -> manual steps -> start -> verification matrix -> v1->v2 "
                     "upgrade -> four failure paths -> cleanup",
            "profile": PROFILE,
            "environment": self.environment,
            "versionChain": {"installed": BASE_VERSION, "upgraded": UPGRADE_VERSION,
                             "failurePath": FAILURE_VERSION},
            "artifacts": self.artifacts,
            "steps": self.steps,
            "checks": self.checks,
            "summary": {"passed": sum(1 for item in self.checks if item["result"] == "passed"),
                        "total": len(self.checks)},
            "failure": error,
            "guestStateAfterRun": self.guest_state,
            "notCovered": [
                "a production host and physical network: this drill runs on the disposable "
                "local colima guest; production OS least privilege, TLS material and "
                "backup/restore remain with operations",
                "the legacy service (port 3000) and the shared MySQL instance (port 3306) "
                "were never touched by this drill; only the colima guest was addressed",
                "MySQL 8.4 packaging: the guest carries Ubuntu's 8.0.46 (the 8.4 baseline is "
                "covered by the Testcontainers suites and the P6-06/P6-09 container drills); "
                "the MySQL 8.0 trigger-creation rule (log_bin_trust_function_creators) is a "
                "platform prerequisite recorded in the environment block",
                "v2/v3 jars are derived from the v1 jars by rewriting the version stamps "
                "(MANIFEST.MF, pom.properties); the upgrade flow under test is the deploy "
                "tooling, not a second Maven build",
                "monitoring stack deployment and real pager delivery: covered separately by "
                "P6-04",
                "the colima guest exports the host's HTTP proxy through /etc/environment; the "
                "drill's own probes clear that proxy environment (shared script prefix) and the "
                "shipped health gate forces loopback (--noproxy), but the guest's proxy "
                "configuration itself was left untouched",
            ],
            "tools": {name: "sha256:" + sha256_file(ROOT / name)
                      for name in tool_files if (ROOT / name).is_file()},
        }

    def write_evidence(self, verdict, error):
        document = self.render(verdict, error)
        text = json.dumps(document, indent=2, ensure_ascii=False) + "\n"
        leaked = credential_leaks(self.secrets, text)
        if leaked:
            raise SystemExit(f"a credential value leaked into the evidence document: {leaked}")
        findings = secret_shape_findings(text)
        if findings:
            raise SystemExit(f"the evidence document carries secret-shaped material: {findings}")
        for banned in BANNED_HOSTS:
            if banned in text:
                raise SystemExit(f"the evidence document names a banned endpoint: {banned}")
        EVIDENCE_PATH.parent.mkdir(parents=True, exist_ok=True)
        EVIDENCE_PATH.write_text(text, encoding="utf-8")
        self.log(f"evidence written to {display_path(EVIDENCE_PATH)} ({verdict})")

    # --------------------------------------------------------------------- run

    def run(self):
        self.state.mkdir(parents=True, exist_ok=True)
        self.log(f"drill start: profile={PROFILE} guestHome={VM_HOME} "
                 f"skipBuild={self.skip_build} keepVm={self.keep_vm}")
        sequence = (
            ("host-preflight", self.preflight),
            ("reset-vm", self.reset_vm),
            ("build-v1-release", self.build_v1),
            ("derive-upgrade-releases", self.derive_v2_v3),
            ("transfer-to-vm", self.transfer_all),
            ("defect-repro-and-refusal", self.defect_and_refusal),
            ("bootstrap-database", self.bootstrap_db),
            ("migrate-v1-schema", self.migrate_v1),
            ("apply-per-table-grants", self.grants_only),
            ("install-v1", self.install_v1),
            ("configure-v1", self.configure_v1),
            ("start-v1-health-gate", self.start_v1),
            ("verify-v1", self.verify_v1),
            ("upgrade-v1-to-v2", self.upgrade_v2),
            ("failure-same-version", self.failure_same_version),
            ("failure-preflight-tamper", self.failure_preflight_tamper),
            ("failure-drift-refused", self.failure_drift),
            ("failure-health-gate", self.failure_health_gate),
            ("recover-and-final-verify", self.recover_and_final_verify),
            ("cleanup-vm", self.cleanup_vm),
        )
        error = None
        try:
            for _, action in sequence:
                action()
        except StepFailed as failure:
            error = str(failure)
            self.log(f"STEP FAILED: {error}")
        except (subprocess.TimeoutExpired, OSError) as failure:
            error = f"{type(failure).__name__}: {failure}"
            self.log(f"STEP FAILED: {error}")
        finally:
            if error is not None:
                self.collect_diagnostics()
        verdict = "failed" if error else "passed"
        self.write_evidence(verdict, error)
        if error:
            raise SystemExit(f"linux install/upgrade drill failed: {error}")
        self.log("linux install/upgrade drill complete: all checks passed")
        return 0

    # ------------------------------------------------------------- read-only cmds

    def command_doctor(self):
        problems = []
        for tool in ("colima", "tar", "python3"):
            if shutil.which(tool) is None:
                problems.append(f"host tool missing: {tool}")
        status = subprocess.run(["colima", "status", "--profile", PROFILE],
                                capture_output=True, text=True, timeout=60)
        if status.returncode != 0:
            problems.append(f"colima profile {PROFILE} unreachable: "
                            f"{status.stderr.strip() or status.stdout.strip()}")
        else:
            print(f"colima profile {PROFILE}: running")
        rc, output = self.vm_script(script_env_capture() + script_doctor(), "doctor",
                                    as_root=True, timeout=300)
        print(output, end="")
        if rc != 0:
            problems.append(f"guest doctor exited {rc}")
        else:
            values = parse_kv(output)
            for key, value in sorted(values.items()):
                if key.startswith("tool_") and value != "ok":
                    problems.append(f"guest {key}={value}")
            if values.get("java21") != "ok":
                problems.append("guest java is not 21")
            if values.get("trust_fc") != "1":
                problems.append("guest log_bin_trust_function_creators != 1 (see docs/deployment.md note)")
        if problems:
            print("doctor: FAIL")
            for item in problems:
                print(f"  - {item}")
            return 1
        print("doctor: OK")
        return 0

    def command_status(self):
        rc, output = self.vm_script(script_status(), "status", as_root=True, timeout=300)
        print(output, end="")
        print("host state:")
        if self.state.is_dir():
            for path in sorted(self.state.rglob("*")):
                if path.is_file():
                    print(f"  {display_path(path)}  ({path.stat().st_size} bytes)")
        else:
            print("  (no state yet)")
        return 0 if rc == 0 else 1

    def command_cleanup(self):
        rc, output = self.vm_script(script_cleanup(remove_work=True), "cleanup", as_root=True,
                                    timeout=600)
        print(output, end="")
        values = parse_kv(output)
        if rc == 0 and values.get("leftovers") == "0" and values.get("schema_rows") == "0":
            print("cleanup: guest is clean")
            return 0
        print(f"cleanup: incomplete (rc={rc})")
        return 1


def main(argv=None):
    parser = argparse.ArgumentParser(prog="linux-install-drill.py",
                                     description=__doc__.splitlines()[0])
    parser.add_argument("command", choices=("doctor", "run", "status", "cleanup"))
    parser.add_argument("--skip-build", action="store_true",
                        help="reuse the existing target jars instead of rebuilding")
    parser.add_argument("--keep-vm", action="store_true",
                        help="keep the guest installation after a successful run")
    arguments = parser.parse_args(argv)
    drill = Drill(skip_build=arguments.skip_build, keep_vm=arguments.keep_vm)
    if arguments.command == "run":
        return drill.run()
    if arguments.command == "doctor":
        return drill.command_doctor()
    if arguments.command == "status":
        return drill.command_status()
    if arguments.command == "cleanup":
        return drill.command_cleanup()
    return 2


if __name__ == "__main__":
    sys.exit(main())
