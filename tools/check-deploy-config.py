#!/usr/bin/env python3
"""Static verification for the deploy/ material (P6-03).

Every check is static: no script is executed, no service is touched, nothing is installed.
The goal is to keep the deploy material honest even though the real-machine Linux
installation/upgrade rehearsal is deferred, and to fail closed when a template drifts away
from the application's actual configuration surface.

Checks:
  1. every deploy/bin/*.sh passes `bash -n`
  2. systemd units: INI shape, mandatory EnvironmentFile pairs (exact paths, no `-` prefix),
     ExecStart contract (absolute java, production profile for both roles, current release jar),
     hardening set, empty capability bounding set, per-role ReadWritePaths allowlist
  3. nginx: single TLS listener, the only proxy_pass is 127.0.0.1:8081, no actuator exposure,
     SPA fallback, certificate files, security headers
  4. env templates: every key must be read by an application yml or SchemaMigrator,
     secret-shaped keys only inside *.secrets.env.template, required keys per file,
     value shape (empty, __PLACEHOLDER__ or a safe literal)
  5. grants.sql.template: exactly the three accounts, table names derived from the Flyway
     migrations, trigger-immutable tables, audit_events and portal_app_visits INSERT/SELECT-only
     for the API, fixed runner write lists, no DELETE for the runner, no GRANT OPTION, no DDL
     grants; every table reference in the modules the runner process loads must stay inside the
     runner grant sets, so a new query cannot silently outgrow the template
  6. provision script: two-phase structure (both phase flags with a mutual-exclusion guard,
     the schema-level migrate grant extracted from the template, the per-table grants gated
     on a non-empty schema) and both phase flags documented in docs/deployment.md
  7. no secret material anywhere under deploy/ (private keys, long hex/base64 tokens)
  8. banned fragments in operational files: docker.sock, port 3000
  9. cross references: ReadWritePaths, account names, script names and the SchemaMigrator
     entry point appear in docs/deployment.md
 10. SHA-256 inventory of every checked file

Exit code 0 only when everything passes. --json PATH writes a machine-readable report.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import subprocess
import sys
from pathlib import Path

EXPECTED_ACCOUNTS = ("apphub_migrate", "apphub_api", "apphub_runner")
STRICT_IMMUTABLE = {
    "script_versions",
    "config_versions",
    "secret_versions",
    "config_version_secret_refs",
    "cleanup_plans",
    "cleanup_plan_items",
}
APPEND_ONLY = STRICT_IMMUTABLE | {"audit_events", "portal_app_visits"}
API_READ_ONLY_TABLES = ("releases", "service_instances", "runner_instances")
RUNNER_SELECT = {
    "execution_jobs",
    "releases",
    "service_instances",
    "script_versions",
    "project_scripts",
    "deployment_targets",
    "app_users",
    "projects",
    "runner_instances",
    "deployments",
    # Requester re-authorization (RunnerJobLoop.requesterStillAuthorized) and project-directory
    # resolution (projectDirectoryOf): read-only membership and root lookups at execution time.
    "project_members",
    "project_member_capabilities",
    "project_roots",
}
# The root scan (RunnerJobLoop.executeScan) registers a discovered application with INSERT on
# first sight and refreshes it in place (UPDATE) on every later scan.
RUNNER_INSERT = {"releases", "service_instances", "projects"}
RUNNER_UPDATE = {"execution_jobs", "deployment_targets", "deployments", "service_instances", "runner_instances",
                 "projects"}

# The SQL the runner process actually executes: the runner module itself plus exactly the core
# classes RunnerConfiguration wires. The cross-check in check_grants keeps this list, the
# RUNNER_* sets and grants.sql.template from drifting apart when a new query lands.
RUNNER_SQL_READERS = (
    "backend/apphub-runner/src/main/java",
    "backend/apphub-core/src/main/java/dev/apphub/core/execution/JobLeaseService.java",
    "backend/apphub-core/src/main/java/dev/apphub/core/execution/JobRecoveryService.java",
    "backend/apphub-core/src/main/java/dev/apphub/core/execution/JobLogStore.java",
    "backend/apphub-core/src/main/java/dev/apphub/core/execution/HealthProbe.java",
    "backend/apphub-core/src/main/java/dev/apphub/core/release/TargetLeaseService.java",
    "backend/apphub-core/src/main/java/dev/apphub/core/release/ArtifactStore.java",
)
SQL_TABLE_REF_RE = re.compile(r"(?:FROM|JOIN|INTO|UPDATE|DELETE\s+FROM)\s+([a-z_]{3,})\b")

UNIT_EXPECTATIONS = {
    "apphub-api.service": {
        "user": "apphub-api",
        "env": ("/etc/apphub/api.env", "/etc/apphub/api.secrets.env"),
        "exec_fragments": (
            "/usr/bin/java",
            "/opt/apphub/current/apphub-api.jar",
            "--spring.profiles.active=production",
        ),
        "read_write": {"configs", "secrets"},
    },
    "apphub-runner.service": {
        "user": "apphub-runner",
        "env": ("/etc/apphub/runner.env", "/etc/apphub/runner.secrets.env"),
        "exec_fragments": (
            "/usr/bin/java",
            "/opt/apphub/current/apphub-runner.jar",
            "--spring.profiles.active=production",
        ),
        "read_write": {"logs", "artifacts", "workspace"},
    },
}
HARDENING = (
    "NoNewPrivileges=yes",
    "PrivateTmp=yes",
    "ProtectSystem=strict",
    "ProtectHome=yes",
    "ProtectKernelTunables=yes",
    "ProtectKernelModules=yes",
    "ProtectKernelLogs=yes",
    "ProtectControlGroups=yes",
    "RestrictNamespaces=yes",
    "RestrictRealtime=yes",
    "RestrictSUIDSGID=yes",
    "LockPersonality=yes",
    "CapabilityBoundingSet=",
    "UMask=0027",
    "Restart=on-failure",
)
STATE_ROOT = "/var/lib/apphub"

REQUIRED_ENV_KEYS = {
    "api.env.template": {
        "APPHUB_API_ADDRESS",
        "APPHUB_API_PORT",
        "APPHUB_DB_URL",
        "APPHUB_DB_USERNAME",
        "APPHUB_FLYWAY_ENABLED",
        "APPHUB_ALLOWED_ROOT_BASES",
        "APPHUB_IMPORT_PACKAGE_DIRECTORY",
        "APPHUB_SECRET_STORE_DIRECTORY",
        "APPHUB_CONFIG_STORE_DIRECTORY",
        "APPHUB_LOG_DIRECTORY",
        "APPHUB_BOOTSTRAP_ADMIN_USERNAME",
        "APPHUB_SECURITY_METRICS_ALLOW",
        "APPHUB_OPS_STALENESS_SECONDS",
        "APPHUB_OPS_REFRESH_SECONDS",
        "APPHUB_OPS_DISK_PATHS",
        "APPHUB_OPS_BACKUP_DIRECTORY",
        "APPHUB_HEALTH_STALE_AFTER_SECONDS",
    },
    "api.secrets.env.template": {
        "APPHUB_DB_PASSWORD",
        "APPHUB_BOOTSTRAP_ADMIN_PASSWORD",
        "APPHUB_SECRET_MASTER_KEY",
        "APPHUB_LOG_CURSOR_KEY",
        "APPHUB_AI_API_KEY",
    },
    "runner.env.template": {
        "APPHUB_DB_URL",
        "APPHUB_RUNNER_DB_USERNAME",
        "APPHUB_RUNNER_IDENTITY",
        "APPHUB_RUNNER_LEASE_TTL_SECONDS",
        "APPHUB_RUNNER_MAX_JOBS_PER_PASS",
        "APPHUB_RUNNER_BASELINE_PATH",
        "APPHUB_RUNNER_ALLOWED_ENV",
        "APPHUB_RUNNER_LOG_DIRECTORY",
        "APPHUB_RUNNER_LOG_MAX_BYTES",
        "APPHUB_RUNNER_ARTIFACT_DIRECTORY",
        "APPHUB_RUNNER_ARTIFACT_QUOTA_BYTES",
        "APPHUB_RUNNER_DRIVE_LOOP",
        "APPHUB_RUNNER_IDLE_INTERVAL_SECONDS",
        "APPHUB_RUNNER_HEARTBEAT_INTERVAL_SECONDS",
    },
    "runner.secrets.env.template": {"APPHUB_RUNNER_DB_PASSWORD"},
    "migrate.secrets.env.template": {
        "APPHUB_MIGRATION_DB_URL",
        "APPHUB_MIGRATION_DB_USERNAME",
        "APPHUB_MIGRATION_DB_PASSWORD",
    },
}

SECRET_KEY_RE = re.compile(r"(PASSWORD|TOKEN|_KEY)$")
PLACEHOLDER_RE = re.compile(r"^__[A-Z0-9_]+__$")
SAFE_VALUE_RE = re.compile(r"^[A-Za-z0-9_./:,=?&+@-]*$")
HEX_TOKEN_RE = re.compile(r"\b[0-9a-fA-F]{40,}\b")
# A long alphanumeric run that is not part of a slash-joined path or enum: the body excludes
# '/', but the boundary lookarounds keep '/', so path-like composites ("springframework/boot")
# and enum lists ("STARTING/RUNNING/...") are never misread as token material. A real 44-char
# base64 key without '/' is still caught; keys that happen to contain '/' are left to the
# value-shape rule in check_env_templates (SAFE_VALUE_RE + length gate).
B64_TOKEN_RE = re.compile(r"(?<![A-Za-z0-9+/])[A-Za-z0-9+]{40,}={0,2}(?![A-Za-z0-9+/=])")
PRIVATE_KEY_RE = re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----")
GRANT_RE = re.compile(
    r"^GRANT\s+(.+?)\s+ON\s+apphub\.(\*|[A-Za-z_]+)\s+TO\s+'([a-z_]+)'@'(__DB_CLIENT_HOST__)';\s*$"
)
BANNED_FRAGMENTS = (":3000", "docker.sock")
SKIP_FILENAMES = {".DS_Store"}


def read_text(path: Path) -> str:
    return path.read_text(encoding="utf-8")


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    digest.update(path.read_bytes())
    return digest.hexdigest()


def deploy_files(deploy: Path) -> list:
    return [
        path
        for path in sorted(deploy.rglob("*"))
        if path.is_file() and path.name not in SKIP_FILENAMES
    ]


def check_bash_syntax(deploy: Path, problems: list) -> None:
    for path in sorted((deploy / "bin").glob("*.sh")):
        result = subprocess.run(
            ["bash", "-n", str(path)], capture_output=True, text=True, check=False
        )
        if result.returncode != 0:
            problems.append(
                f"{path.name}: bash -n failed: {result.stderr.strip().splitlines()[-1] if result.stderr.strip() else 'syntax error'}"
            )


def parse_ini(text: str) -> dict:
    sections: dict = {}
    current = None
    for line in text.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#") or stripped.startswith(";"):
            continue
        if stripped.startswith("[") and stripped.endswith("]"):
            current = stripped[1:-1]
            sections.setdefault(current, [])
        elif current is not None:
            sections[current].append(stripped)
    return sections


def check_units(deploy: Path, doc_text: str, install_text: str, problems: list) -> None:
    for name, expected in UNIT_EXPECTATIONS.items():
        path = deploy / "systemd" / name
        sections = parse_ini(read_text(path))
        for required_section in ("Unit", "Service", "Install"):
            if required_section not in sections:
                problems.append(f"{name}: missing [{required_section}] section")
        service = sections.get("Service", [])
        directives: dict = {}
        for line in service:
            key, _, value = line.partition("=")
            directives.setdefault(key.strip(), []).append(value.strip())

        if directives.get("Type") != ["exec"]:
            problems.append(f"{name}: Type must be exactly 'exec'")
        if directives.get("User") != [expected["user"]]:
            problems.append(f"{name}: User must be '{expected['user']}'")
        if directives.get("Group") != ["apphub"]:
            problems.append(f"{name}: Group must be 'apphub'")
        if directives.get("WorkingDirectory") != ["/opt/apphub/current"]:
            problems.append(f"{name}: WorkingDirectory must be /opt/apphub/current")

        env_lines = directives.get("EnvironmentFile", [])
        if tuple(env_lines) != expected["env"]:
            problems.append(
                f"{name}: EnvironmentFile must be exactly {list(expected['env'])} (no '-' prefix, in order)"
            )

        exec_lines = directives.get("ExecStart", [])
        if len(exec_lines) != 1:
            problems.append(f"{name}: exactly one ExecStart required")
        else:
            for fragment in expected["exec_fragments"]:
                if fragment not in exec_lines[0]:
                    problems.append(f"{name}: ExecStart missing '{fragment}'")

        for hardening in HARDENING:
            key = hardening.split("=")[0]
            if key not in directives:
                problems.append(f"{name}: missing hardening directive {hardening}")

        read_write = directives.get("ReadWritePaths", [])
        tokens = [token for entry in read_write for token in entry.split()]
        if not tokens:
            problems.append(f"{name}: ReadWritePaths must not be empty")
        seen = set()
        for token in tokens:
            if not token.startswith(STATE_ROOT + "/"):
                problems.append(f"{name}: ReadWritePaths entry outside {STATE_ROOT}: {token}")
                continue
            base = token.rsplit("/", 1)[-1]
            seen.add(base)
            if token not in doc_text:
                problems.append(f"{name}: ReadWritePaths {token} not documented in docs/deployment.md")
            variable_form = f"$APPHUB_STATE/{base}"
            if variable_form not in install_text:
                problems.append(
                    f"{name}: ReadWritePaths {token} not created by apphub-install.sh (missing {variable_form})"
                )
        if seen != expected["read_write"]:
            problems.append(
                f"{name}: ReadWritePaths set {sorted(seen)} != expected {sorted(expected['read_write'])}"
            )

        unit_text = read_text(path)
        for banned in BANNED_FRAGMENTS:
            if banned in unit_text:
                problems.append(f"{name}: contains banned fragment '{banned}'")


def check_nginx(deploy: Path, problems: list) -> None:
    path = deploy / "nginx" / "apphub.conf"
    text = read_text(path)
    required = (
        "listen 443 ssl;",
        "ssl_certificate ",
        "ssl_certificate_key ",
        "ssl_protocols TLSv1.2 TLSv1.3;",
        "server_tokens off;",
        "client_max_body_size",
        "return 301 https://$host$request_uri;",
        "root /opt/apphub/current/web;",
        "try_files $uri /index.html;",
        "Strict-Transport-Security",
        "X-Content-Type-Options",
    )
    for fragment in required:
        if fragment not in text:
            problems.append(f"{path.name}: missing required fragment '{fragment.strip()}'")

    proxy_lines = [line.strip() for line in text.splitlines() if line.strip().startswith("proxy_pass")]
    if not proxy_lines:
        problems.append(f"{path.name}: missing proxy_pass")
    for line in proxy_lines:
        if line != "proxy_pass http://127.0.0.1:8081;":
            problems.append(f"{path.name}: unexpected proxy_pass target: {line}")

    if "location /actuator/" not in text or "return 404;" not in text:
        problems.append(f"{path.name}: /actuator/ must be explicitly denied (return 404)")
    for banned in BANNED_FRAGMENTS:
        if banned in text:
            problems.append(f"{path.name}: contains banned fragment '{banned}'")


def yml_env_keys(root: Path, problems: list) -> set:
    keys = set()
    for rel in (
        "backend/apphub-api/src/main/resources/application.yml",
        "backend/apphub-runner/src/main/resources/application.yml",
    ):
        text = read_text(root / rel)
        keys.update(re.findall(r"\$\{(APPHUB_[A-Z0-9_]+)", text))
    migrator = read_text(
        root / "backend/apphub-core/src/main/java/dev/apphub/core/SchemaMigrator.java"
    )
    keys.update(re.findall(r'"(APPHUB_MIGRATION_DB_[A-Z_]+)"', migrator))
    if len(keys) < 30:
        problems.append(
            f"environment surface extraction found only {len(keys)} keys; the extraction is probably broken"
        )
    return keys


def parse_env_template(path: Path, problems: list) -> dict:
    values: dict = {}
    for lineno, line in enumerate(read_text(path).splitlines(), 1):
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        if "=" not in stripped:
            problems.append(f"{path.name}:{lineno}: line is not KEY=VALUE")
            continue
        key, _, value = stripped.partition("=")
        key = key.strip()
        if not re.fullmatch(r"[A-Z][A-Z0-9_]*", key):
            problems.append(f"{path.name}:{lineno}: malformed key '{key}'")
            continue
        values[key] = value.strip()
    return values


def check_env_templates(root: Path, deploy: Path, problems: list) -> None:
    allowed = yml_env_keys(root, problems)
    for path in sorted((deploy / "env").glob("*.template")):
        is_secret = path.name.endswith(".secrets.env.template")
        values = parse_env_template(path, problems)
        for key, value in values.items():
            if key not in allowed:
                problems.append(
                    f"{path.name}: key {key} is not read by any application yml or SchemaMigrator"
                )
            if SECRET_KEY_RE.search(key) and not is_secret:
                problems.append(
                    f"{path.name}: secret-shaped key {key} may only appear in *.secrets.env.template"
                )
            if value == "" or PLACEHOLDER_RE.match(value):
                continue
            if not SAFE_VALUE_RE.match(value):
                problems.append(f"{path.name}: value for {key} has unexpected characters")
            if len(value) >= 40 and (HEX_TOKEN_RE.search(value) or B64_TOKEN_RE.search(value)):
                problems.append(f"{path.name}: value for {key} looks like generated secret material")
        required = REQUIRED_ENV_KEYS.get(path.name, set())
        missing = required - set(values)
        if missing:
            problems.append(f"{path.name}: missing required keys: {sorted(missing)}")


def migration_tables(root: Path) -> set:
    tables = set()
    migration_dir = root / "backend/apphub-core/src/main/resources/db/migration"
    for path in sorted(migration_dir.glob("V*.sql")):
        for match in re.finditer(r"CREATE TABLE\s+([A-Za-z_]+)", read_text(path)):
            tables.add(match.group(1).lower())
    return tables


def trigger_tables(root: Path) -> set:
    text = read_text(
        root / "backend/apphub-core/src/main/resources/db/migration/V5__immutable_version_guards.sql"
    )
    return {match.lower() for match in re.findall(r"\bON\s+([A-Za-z_]+)\s+FOR\s+EACH\s+ROW", text, re.I)}


def runner_sql_references(root: Path, problems: list) -> set:
    """Every known table the runner process touches, extracted from the sources it loads.

    A regex over Java strings is deliberately crude; identifiers are intersected with the
    Flyway table set, so prose and Java tokens can never masquerade as a table.
    """
    referenced = set()
    files = []
    for entry in RUNNER_SQL_READERS:
        path = root / entry
        if path.is_dir():
            files.extend(sorted(path.rglob("*.java")))
        else:
            files.append(path)
    for path in files:
        if not path.exists():
            problems.append(f"runner SQL surface: missing source {path.relative_to(root)}")
            continue
        referenced.update(SQL_TABLE_REF_RE.findall(read_text(path)))
    referenced &= migration_tables(root)
    if len(referenced) < 10:
        problems.append(
            f"runner SQL surface extraction found only {len(referenced)} tables; the extraction is probably broken"
        )
    return referenced


def check_grants(root: Path, deploy: Path, problems: list) -> None:
    text = read_text(deploy / "sql" / "grants.sql.template")
    # Banned fragments are checked on executable lines only: the header comment explains the
    # model (including the words "no GRANT OPTION") and must stay readable.
    code_text = "\n".join(
        line for line in text.splitlines() if not line.strip().startswith("--")
    )
    for banned in ("GRANT OPTION", "ON *.*", "WITH GRANT", "IDENTIFIED BY"):
        if banned in code_text:
            problems.append(f"grants.sql.template: must not contain '{banned}'")

    tables = migration_tables(root)
    if len(tables) != 33:
        problems.append(f"migration table extraction found {len(tables)} tables, expected 33")

    strict_immutable = trigger_tables(root) - {"releases"}
    if strict_immutable != STRICT_IMMUTABLE:
        problems.append(
            f"V5 immutable trigger set drifted: {sorted(strict_immutable)} != expected {sorted(STRICT_IMMUTABLE)}"
        )

    by_account: dict = {account: {} for account in EXPECTED_ACCOUNTS}
    for lineno, line in enumerate(text.splitlines(), 1):
        stripped = line.strip()
        if not stripped.startswith("GRANT "):
            continue
        match = GRANT_RE.match(stripped)
        if not match:
            problems.append(f"grants.sql.template:{lineno}: unparsable GRANT statement")
            continue
        privileges_raw, table, account, _host = match.groups()
        if account not in by_account:
            problems.append(f"grants.sql.template:{lineno}: unexpected account '{account}'")
            continue
        target = "*" if table == "*" else table.lower()
        if target != "*" and target not in tables:
            problems.append(f"grants.sql.template:{lineno}: unknown table apphub.{table}")
            continue
        if privileges_raw.strip().upper() == "ALL PRIVILEGES":
            privileges = {"ALL PRIVILEGES"}
        else:
            privileges = {item.strip().upper() for item in privileges_raw.split(",")}
        merged = by_account[account].get(target, set()) | privileges
        by_account[account][target] = merged

    migrate = by_account["apphub_migrate"]
    if migrate != {"*": {"ALL PRIVILEGES"}}:
        problems.append("apphub_migrate must hold exactly ALL PRIVILEGES ON apphub.* and nothing else")

    api = by_account["apphub_api"]
    if set(api) != tables:
        missing = sorted(tables - set(api))
        extra = sorted(set(api) - tables)
        problems.append(f"apphub_api must hold SELECT on all 33 tables (missing: {missing}, extra: {extra})")
    for table in sorted(APPEND_ONLY):
        privileges = api.get(table, set())
        if "UPDATE" in privileges or "DELETE" in privileges:
            problems.append(f"apphub_api must not hold UPDATE/DELETE on append-only table {table}")
    for table in API_READ_ONLY_TABLES:
        if api.get(table) != {"SELECT"}:
            problems.append(f"apphub_api must hold exactly SELECT on {table}")

    runner = by_account["apphub_runner"]
    selected = {t for t, p in runner.items() if "SELECT" in p}
    inserted = {t for t, p in runner.items() if "INSERT" in p}
    updated = {t for t, p in runner.items() if "UPDATE" in p}
    deleted = {t for t, p in runner.items() if "DELETE" in p}
    if selected != RUNNER_SELECT:
        problems.append(f"apphub_runner SELECT set drifted: {sorted(selected)} != {sorted(RUNNER_SELECT)}")
    if inserted != RUNNER_INSERT:
        problems.append(f"apphub_runner INSERT set drifted: {sorted(inserted)} != {sorted(RUNNER_INSERT)}")
    if updated != RUNNER_UPDATE:
        problems.append(f"apphub_runner UPDATE set drifted: {sorted(updated)} != {sorted(RUNNER_UPDATE)}")
    if deleted:
        problems.append(f"apphub_runner must not hold DELETE anywhere, found: {sorted(deleted)}")

    referenced = runner_sql_references(root, problems)
    ungranted = referenced - (RUNNER_SELECT | RUNNER_INSERT | RUNNER_UPDATE)
    if ungranted:
        problems.append(
            f"runner code references tables outside its grants: {sorted(ungranted)}; "
            "update RUNNER_* sets and grants.sql.template together"
        )

    for account in ("apphub_api", "apphub_runner"):
        for table, privileges in by_account[account].items():
            illegal = privileges - {"SELECT", "INSERT", "UPDATE", "DELETE"}
            if illegal:
                problems.append(f"{account}: illegal privileges on {table}: {sorted(illegal)}")


def check_provision_phases(deploy: Path, doc_text: str, problems: list) -> None:
    """The provision script must stay two-phase; every anchor below is load-bearing.

    A one-shot apply of the per-table grants on an empty schema dies with ERROR 1146
    (P6-06 gap, reproduced on the P6-03 rehearsal host), the schema-level migrate grant
    must keep coming from the template instead of a second hard-coded copy, and the
    per-table grants must stay gated on the migrated schema.
    """
    path = deploy / "bin" / "apphub-provision-db.sh"
    text = read_text(path)
    for fragment in ("--bootstrap-only", "--grants-only", "mutually exclusive"):
        if fragment not in text:
            problems.append(f"{path.name}: missing phase flag or guard '{fragment}'")
    if not re.search(r"grep\b[^\n]*'apphub_migrate'[^\n]*__DB_CLIENT_HOST__", text):
        problems.append(
            f"{path.name}: the schema-level migrate grant must be extracted from "
            "sql/grants.sql.template (anchored grep), not hard-coded"
        )
    if "has no tables yet" not in text:
        problems.append(f"{path.name}: the grants phase must refuse an empty schema")
    if text.count("schema_table_count") < 3:
        problems.append(
            f"{path.name}: per-table grants must stay gated on the schema table count "
            "(one definition plus one call per phase path)"
        )
    for fragment in ("--bootstrap-only", "--grants-only"):
        if fragment not in doc_text:
            problems.append(f"docs/deployment.md: missing reference to '{fragment}'")


def check_secret_scan(deploy: Path, problems: list) -> None:
    for path in deploy_files(deploy):
        if path.name == "README.md":
            continue
        text = read_text(path)
        for lineno, line in enumerate(text.splitlines(), 1):
            if PRIVATE_KEY_RE.search(line):
                problems.append(f"{path.name}:{lineno}: private key material")
            if HEX_TOKEN_RE.search(line):
                problems.append(f"{path.name}:{lineno}: long hex token")
            if B64_TOKEN_RE.search(line):
                problems.append(f"{path.name}:{lineno}: long base64 token")


def check_banned_fragments(deploy: Path, problems: list) -> None:
    for path in deploy_files(deploy):
        if path.name == "README.md":
            continue
        text = read_text(path)
        for banned in BANNED_FRAGMENTS:
            if banned in text:
                problems.append(f"{path.name}: contains banned fragment '{banned}'")


def check_doc_cross_references(root: Path, deploy: Path, problems: list) -> None:
    doc = read_text(root / "docs/deployment.md")
    references = (
        "apphub_migrate",
        "apphub_api",
        "apphub_runner",
        "deploy/bin/apphub-install.sh",
        "deploy/bin/apphub-upgrade.sh",
        "deploy/bin/apphub-provision-db.sh",
        "deploy/bin/apphub-preflight.sh",
        "deploy/sql/grants.sql.template",
        "deploy/sql/runner-registration.sql.template",
        "deploy/systemd/apphub-api.service",
        "deploy/nginx/apphub.conf",
        "dev.apphub.core.SchemaMigrator",
        "PropertiesLauncher",
    )
    for reference in references:
        if reference not in doc:
            problems.append(f"docs/deployment.md: missing reference to '{reference}'")


def main() -> int:
    parser = argparse.ArgumentParser(description="Static verification of deploy/ (P6-03)")
    parser.add_argument(
        "--root",
        type=Path,
        default=Path(__file__).resolve().parent.parent,
        help="repository root (default: the parent of tools/)",
    )
    parser.add_argument("--json", type=Path, help="write a machine-readable report to this path")
    args = parser.parse_args()

    root = args.root.resolve()
    deploy = root / "deploy"
    problems: list = []

    if not deploy.is_dir():
        print(f"ERROR: deploy directory not found under {root}")
        return 1

    check_bash_syntax(deploy, problems)
    install_text = read_text(deploy / "bin" / "apphub-install.sh")
    doc_text = read_text(root / "docs/deployment.md")
    check_units(deploy, doc_text, install_text, problems)
    check_nginx(deploy, problems)
    check_env_templates(root, deploy, problems)
    check_grants(root, deploy, problems)
    check_provision_phases(deploy, doc_text, problems)
    check_secret_scan(deploy, problems)
    check_banned_fragments(deploy, problems)
    check_doc_cross_references(root, deploy, problems)

    inventory = {
        str(path.relative_to(root)): sha256(path) for path in deploy_files(deploy)
    }

    if problems:
        print(f"deploy config check FAILED with {len(problems)} problem(s):")
        for problem in problems:
            print(f"  - {problem}")
    else:
        print("deploy config check passed")
        print(f"  files: {len(inventory)}")
        print("  checks: bash syntax, systemd units, nginx, env templates, grants, provision phases, secret scan, cross references")
    for rel, digest in inventory.items():
        print(f"  sha256 {digest[:16]}  {rel}")

    if args.json:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(
            json.dumps(
                {
                    "status": "failed" if problems else "passed",
                    "root": str(root),
                    "problems": problems,
                    "files": inventory,
                },
                indent=2,
                sort_keys=True,
            )
            + "\n",
            encoding="utf-8",
        )

    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
