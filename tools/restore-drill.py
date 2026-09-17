#!/usr/bin/env python3
"""P6-06 isolated Linux restore drill: disaster, restore, reconciliation and resumption.

The drill runs a real apphub deployment (API + Runner + MySQL 8.4) on an isolated Linux
container engine, takes a consistent backup with tools/apphub-backup.py, destroys the
database and every state directory, restores both from the backup set, provisions the
escrowed keys, validates the schema with the production SchemaMigrator entry point, proves
the fail-closed paths (missing and wrong master key), reconciles in-flight work, resumes
service and records RPO/RTO.

Ownership boundaries (mirrors docs/backup-restore.md section 9):
  - the backup set holds the database dump and the file archives; the master key never
    enters it, so the drill provisions the escrowed key separately and proves that a
    missing or wrong key is refused (503 SECRET_STORE_UNAVAILABLE on reveal, 409
    SECRET_VERSION_UNAVAILABLE on rollback), never silently downgraded;
  - the state volume holds secrets/configs/logs/artifacts (restored from the backup);
  - the projects volume holds operator source code, which is re-provisioned after the
    disaster (source control is the operator's restore path), not carried by the backup.

Transport note: the drill's engine (Colima/Lima VM on macOS) shares no host directories
with the engine, so the file sides of create/restore bridge through a host staging
directory with docker cp (member and archive digests still come from the backup tool), and
the database sides use the tool's own --dump-via/--restore-via docker:<container> support.
Every command stays inside the engine or the host: the development MySQL (:33306), the
legacy service (:3000) and the shared MySQL (:3306) are never contacted.

Container environment deltas from deploy/env templates, both recorded in the evidence:
  - APPHUB_API_ADDRESS=0.0.0.0 so the published 127.0.0.1 port reaches the container
    (the template binds loopback for the nginx upstream, which the drill does not run);
  - no --spring.profiles.active=production: TLS termination is nginx's job and the drill
    speaks plain HTTP; ddl-auto=validate and Flyway-off apply in the base configuration,
    and migrations still run through SchemaMigrator only;
  - APPHUB_RUNNER_BASELINE_PATH includes the JDK bin because the container JDK lives in
    /opt/java/openjdk/bin, not /usr/bin.

Subcommands (each resumable; steps read the JSON of the steps they require, so a failed
phase can be fixed and re-run without repeating the whole drill):
  preflight  fail closed unless the engine, images and host ports are ready
  up         clean slate: network, volumes, MySQL + three accounts/grants, SchemaMigrator
             migrate, API, runner registration row, Runner
  workload   real API writes only: root, project row, secret version, config version with
             a secret reference, build/start/sleeper/check scripts, target, deploy v1,
             a long-running command job that stays RUNNING
  backup     docker cp the state kinds out, run apphub-backup.py create + verify, then
             write an RPO marker through the API (a write the backup provably lacks)
  disaster   kill API/Runner/MySQL, remove every container and both volumes
  restore    verify, restore files into a staging root, import the dump into a fresh empty
             instance, re-provision accounts, place restored state into a fresh volume,
             SchemaMigrator validate, prove missing/wrong key refusals, start the keyed
             API and reveal the restored secret version through the real endpoint
  reconcile  start the Runner; the killed job freezes UNKNOWN/LEASE_EXPIRED and never
             re-runs (its log file stays byte-identical to the backed-up copy)
  resume     deploy v2 (real build + switchover), roll back to v1 (the restored artifact
             and the restored secret versions are re-verified by the real pipeline), run
             one plain command job to SUCCEEDED
  evidence   assemble docs/evidence/P6/restore-drill.json with checks, RPO/RTO and a
             credential leak scan
  run        up -> workload -> backup -> disaster -> restore -> reconcile -> resume ->
             evidence
  down       remove containers, network and volumes (host state and evidence stay)
  status     print container/volume state

Environment knobs:
  APPHUB_P606_STATE_DIR   host state root (default .local/p606-drill)
  APPHUB_P606_API_PORT    published API port (default 8084)
  APPHUB_P606_VERIFY_PORT port of the key-less / wrong-key API variants (default 8085)
  APPHUB_P606_SKIP_BUILD  reuse the existing jars instead of running mvnw package
  JAVA_HOME               honoured for the mvnw build, exactly like tools/ci-e2e-stack.py
"""

import argparse
import base64
import hashlib
import json
import os
import re
import secrets
import shutil
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timezone
from http.cookiejar import CookieJar
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

MYSQL_IMAGE = "mysql:8.4"
JAVA_IMAGE = "eclipse-temurin:21-jdk"

NETWORK = "apphub-p606-net"
MYSQL = "apphub-p606-mysql"
API = "apphub-p606-api"
RUNNER = "apphub-p606-runner"
MIGRATE_HELPER = "apphub-p606-migrate"
INIT_HELPER = "apphub-p606-volume-init"
VERIFY_API = "apphub-p606-api-verify"
STATE_VOLUME = "apphub-p606-state"
PROJECTS_VOLUME = "apphub-p606-projects"

# The schema inside the isolated drill container keeps the production name: the provisioning
# path bakes "apphub" into every GRANT of grants.sql.template, and the drill applies that
# template verbatim. The container has no host port and sits on its own network, so the
# production name cannot collide with anything on this host.
DB_NAME = "apphub"
DB_ACCOUNTS = ("apphub_migrate", "apphub_api", "apphub_runner")
RUNNER_IDENTITY = "drill-runner-1"
STATE_ROOT_IN_CONTAINER = "/var/lib/apphub"
PROJECTS_ROOT_IN_CONTAINER = "/srv/apphub-projects"
PROJECT_DIR = "drill-service"
HEALTH_SERVER_PATH = f"{PROJECTS_ROOT_IN_CONTAINER}/{PROJECT_DIR}/HealthServer.java"
STATE_KINDS = ("secrets", "configs", "artifacts", "logs")
JOB_TERMINAL = ("SUCCEEDED", "FAILED", "CANCELLED", "TIMED_OUT", "UNKNOWN")

CRED_KEYS = ("MYSQL_ROOT_PASSWORD", "APPHUB_MIGRATE_DB_PASSWORD", "APPHUB_DB_PASSWORD",
             "APPHUB_RUNNER_DB_PASSWORD", "APPHUB_BOOTSTRAP_ADMIN_PASSWORD",
             "APPHUB_SECRET_MASTER_KEY", "APPHUB_LOG_CURSOR_KEY", "DRILL_SECRET_VALUE")

HEALTH_SERVER_HELPER = ROOT / "backend/apphub-runner/src/test/java/dev/apphub/runner/execution/TestHealthServer.java"
GRANTS_TEMPLATE = ROOT / "deploy/sql/grants.sql.template"
BACKUP_TOOL = ROOT / "tools/apphub-backup.py"
REGISTRATION_TEMPLATE = ROOT / "deploy/sql/runner-registration.sql.template"

# The one deterministic drill fixture: a compiled artifact, a real HTTP service, a running job.
TARGET_PORT = 8090
TARGET_HEALTH_PATH = "/health"
ARTIFACT_NAME = "HealthServer.class"
SECRET_NAME = "DRILL_SECRET"


def utc_now():
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def utc_stamp():
    return datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")


def parse_utc(text):
    return datetime.strptime(text, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=timezone.utc)


def seconds_between(earlier, later):
    return max(0, int((parse_utc(later) - parse_utc(earlier)).total_seconds()))


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        for chunk in iter(lambda: stream.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


# ---------------------------------------------------------------------------------------
# Pure helpers (imported by tools/test_restore_drill.py; no Docker, no network).

def generate_creds():
    """Throwaway credentials for one drill; only ever written to the 0600 creds.env."""
    creds = {
        "MYSQL_ROOT_PASSWORD": secrets.token_hex(24),
        "APPHUB_MIGRATE_DB_PASSWORD": secrets.token_hex(24),
        "APPHUB_DB_PASSWORD": secrets.token_hex(24),
        "APPHUB_RUNNER_DB_PASSWORD": secrets.token_hex(24),
        "APPHUB_BOOTSTRAP_ADMIN_PASSWORD": secrets.token_hex(12),
        "APPHUB_SECRET_MASTER_KEY": base64.b64encode(secrets.token_bytes(32)).decode(),
        "APPHUB_LOG_CURSOR_KEY": base64.b64encode(secrets.token_bytes(32)).decode(),
        "DRILL_SECRET_VALUE": secrets.token_hex(16),
    }
    return creds


def write_creds(path, creds):
    """Create the creds file exactly once, 0600, never overwriting an existing one."""
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(descriptor, "w") as out:
        for key in CRED_KEYS:
            out.write(f"{key}={creds[key]}\n")


def read_creds(path):
    creds = {}
    for line in Path(path).read_text().splitlines():
        if "=" in line and not line.startswith("#"):
            key, value = line.split("=", 1)
            creds[key] = value
    missing = [key for key in CRED_KEYS if not creds.get(key)]
    if missing:
        raise SystemExit(f"creds file {path} is missing {missing}")
    return creds


def extract_health_server_source(helper_path):
    """The HealthServer.java text straight out of the runner test helper (no drift).

    Java text blocks strip the incidental indentation defined by the closing delimiter's
    indentation, so the extracted block is de-indented by its common leading whitespace.
    """
    text = Path(helper_path).read_text()
    match = re.search(r'private static final String SOURCE = """\n(.*?)""";', text, re.S)
    if not match:
        raise SystemExit(f"cannot locate the SOURCE text block in {helper_path}")
    lines = match.group(1).splitlines()
    indent = min((len(line) - len(line.lstrip()) for line in lines if line.strip()), default=0)
    # Java also strips trailing whitespace from every line and contributes nothing for the
    # line that only carried the closing delimiter's indentation; reproduce both so the file
    # written into the volume is the same text the helper emits.
    lines = [(line[indent:] if line.strip() else "").rstrip() for line in lines]
    while lines and not lines[-1]:
        lines.pop()
    source = "\n".join(lines) + "\n"
    if "class HealthServer" not in source or "main(String[] args)" not in source:
        raise SystemExit("the extracted HealthServer source does not look like the launcher")
    return source


def render_accounts_sql(creds, grants_template, db_name, scope="full"):
    """The exact provisioning statements apphub-provision-db.sh runs, against % clients.

    Mirrors deploy/bin/apphub-provision-db.sh: schema with utf8mb4_0900_as_ci, fresh
    accounts, then grants.sql.template with __DB_CLIENT_HOST__ substituted. scope="bootstrap"
    keeps only the schema-level migrate grant, because MySQL refuses a table-level GRANT
    while the table does not exist (ERROR 1146): the accounts must exist before the first
    migration, and the full template can only land after it.
    """
    statements = [
        f"CREATE DATABASE IF NOT EXISTS {db_name} CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_as_ci;",
    ]
    password_keys = {"apphub_migrate": "APPHUB_MIGRATE_DB_PASSWORD",
                     "apphub_api": "APPHUB_DB_PASSWORD",
                     "apphub_runner": "APPHUB_RUNNER_DB_PASSWORD"}
    pairs = tuple((account, creds[password_keys[account]]) for account in DB_ACCOUNTS)
    for account, _ in pairs:
        statements.append(f"DROP USER IF EXISTS '{account}'@'%';")
    for account, password in pairs:
        statements.append(f"CREATE USER '{account}'@'%' IDENTIFIED BY '{password}';")
    grants = grants_template.replace("__DB_CLIENT_HOST__", "%")
    if "__DB_CLIENT_HOST__" in grants:
        raise SystemExit("the grants template still contains a placeholder after substitution")
    if f"ON {db_name}." not in grants:
        raise SystemExit(f"the grants template does not grant on schema {db_name}: it bakes the "
                         "production schema name in, so the drill schema must match it")
    if scope == "bootstrap":
        schema_level = [line for line in grants.splitlines()
                        if line.startswith(f"GRANT ALL PRIVILEGES ON {db_name}.* TO 'apphub_migrate'@")]
        if len(schema_level) != 1:
            raise SystemExit(f"expected exactly one schema-level migrate grant for {db_name}, "
                             f"found {len(schema_level)}")
        grants = "\n".join(schema_level) + "\n"
    elif scope != "full":
        raise SystemExit(f"unknown provisioning scope: {scope}")
    statements.append(grants)
    return "\n".join(statements) + "\n"


def rpo_rto(marks):
    """RPO/RTO arithmetic over recorded UTC marks; the only inputs are observed times."""
    backup_point = marks["backupPointUtc"]
    result = {
        "backupPointUtc": backup_point,
        "markerWrittenUtc": marks["markerWrittenUtc"],
        "disasterUtc": marks["disasterUtc"],
        "apiServingUtc": marks["apiServingUtc"],
        "reconciledUtc": marks["reconciledUtc"],
        "serviceResumedUtc": marks["serviceResumedUtc"],
        # The marker was written after the backup point and is provably absent after the
        # restore: that is the data actually lost when the disaster hit.
        "achievedRpoSeconds": seconds_between(backup_point, marks["markerWrittenUtc"]),
        # Upper bound of the loss window if the disaster had struck at its worst moment.
        "writesAfterBackupLostWindowSeconds": seconds_between(backup_point, marks["disasterUtc"]),
        "rtoReadServingSeconds": seconds_between(marks["disasterUtc"], marks["apiServingUtc"]),
        "rtoReconciledSeconds": seconds_between(marks["disasterUtc"], marks["reconciledUtc"]),
        "rtoServiceResumedSeconds": seconds_between(marks["disasterUtc"], marks["serviceResumedUtc"]),
    }
    return result


def credential_leaks(creds, text):
    """Names of credential values found verbatim in text; empty means the scan is clean."""
    return [key for key in CRED_KEYS if creds.get(key) and creds[key] in text]


def port_is_free(port):
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        probe.settimeout(0.5)
        return probe.connect_ex(("127.0.0.1", port)) != 0


# ---------------------------------------------------------------------------------------


class ApiSession:
    """Small cookie-jar client for the real /api/v1 contract (mirrors ci-e2e-seed.py)."""

    def __init__(self, origin):
        self.origin = origin
        self.jar = CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}),
                                                  urllib.request.HTTPCookieProcessor(self.jar))

    def csrf_header(self):
        status, payload, _ = self.call("GET", "/api/v1/auth/csrf")
        if status != 200:
            raise SystemExit(f"GET /api/v1/auth/csrf -> {status}")
        return {payload["headerName"]: payload["token"]}

    def call(self, method, path, body=None, headers=None, expect=None):
        data = json.dumps(body).encode() if body is not None else None
        request_headers = {"Content-Type": "application/json"} if data is not None else {}
        request_headers.update(headers or {})
        if method != "GET":
            request_headers.update(self.csrf_header())
        request = urllib.request.Request(self.origin + path, data=data, method=method,
                                         headers=request_headers)
        try:
            with self.opener.open(request) as response:
                status, content, etag = response.status, response.read(), response.headers.get("ETag")
        except urllib.error.HTTPError as error:
            status, content, etag = error.code, error.read(), None
        payload = json.loads(content) if content else None
        if expect is not None and status != expect:
            raise SystemExit(f"{method} {path}: expected {expect}, got {status}: {str(payload)[:400]}")
        return status, payload, etag

    def login(self, username, password):
        token = self.csrf_header()
        form = urllib.parse.urlencode({"username": username, "password": password}).encode()
        request = urllib.request.Request(
            self.origin + "/api/v1/auth/login", data=form, method="POST",
            headers={"Content-Type": "application/x-www-form-urlencoded",
                     **token})
        try:
            with self.opener.open(request) as response:
                if response.status != 200:
                    raise SystemExit(f"login {username}: {response.status}")
        except urllib.error.HTTPError as error:
            raise SystemExit(f"login {username}: {error.code}")


class Drill:
    def __init__(self):
        self.state = Path(os.environ.get("APPHUB_P606_STATE_DIR", ".local/p606-drill"))
        if not self.state.is_absolute():
            self.state = ROOT / self.state
        self.steps_dir = self.state / "steps"
        self.backups = self.state / "backups"
        self.staging_out = self.state / "staging-out"
        self.staging_in = self.state / "staging-in"
        self.source_dir = self.state / "operator-source"
        self.creds_path = self.state / "creds.env"
        self.log_path = self.state / "drill.log"
        self.evidence_path = ROOT / "docs/evidence/P6/restore-drill.json"
        self.api_port = int(os.environ.get("APPHUB_P606_API_PORT", "8084"))
        self.verify_port = int(os.environ.get("APPHUB_P606_VERIFY_PORT", "8085"))
        self.state.mkdir(parents=True, exist_ok=True)
        self.steps_dir.mkdir(parents=True, exist_ok=True)

    # ------------------------------------------------------------------ plumbing

    def log(self, message):
        line = f"[{utc_now()}] {message}"
        print(line, flush=True)
        with open(self.log_path, "a", encoding="utf-8") as sink:
            sink.write(line + "\n")

    def environment(self):
        environment = dict(os.environ)
        java_home = environment.get("JAVA_HOME") or str(ROOT / ".tools/java21")
        if Path(java_home).is_dir():
            environment["PATH"] = str(Path(java_home) / "bin") + os.pathsep + environment.get("PATH", "")
        return environment

    def docker(self, *arguments, check=True, input_text=None, env_extra=None, timeout=900):
        environment = self.environment()
        environment.update(env_extra or {})
        result = subprocess.run(["docker", *arguments], check=False, capture_output=True, text=True,
                                input=input_text, timeout=timeout, env=environment)
        if check and result.returncode != 0:
            raise SystemExit(f"docker {' '.join(arguments[:3])} ... exited {result.returncode}: "
                             f"{(result.stderr or result.stdout).strip()[:400]}")
        return result

    def sql(self, statement, user="root", password=None, database=None, check=True):
        """One statement through the MySQL container; MYSQL_PWD travels via env only."""
        password = password or self.creds["MYSQL_ROOT_PASSWORD"]
        argv = ["exec", "-i", "-e", "MYSQL_PWD", MYSQL, "mysql", "-u", user,
                "--batch", "--skip-column-names", "--default-character-set=utf8mb4"]
        if database:
            argv += ["-D", database]
        argv += ["-e", statement]
        result = self.docker(*argv, check=check, env_extra={"MYSQL_PWD": password})
        return result.stdout.strip()

    def sql_scalar(self, statement, database=DB_NAME):
        """Scalar reads default to the drill schema; schema-qualified reads are unaffected."""
        lines = [line for line in self.sql(statement, database=database).splitlines() if line.strip() != ""]
        return lines[0] if lines else ""

    def exec_in(self, container, script, check=True):
        result = self.docker("exec", container, "sh", "-c", script, check=check)
        return result.stdout.strip()

    # ------------------------------------------------------------------ step store

    def save_step(self, name, payload):
        path = self.steps_dir / f"{name}.json"
        payload["stepCompletedUtc"] = utc_now()
        path.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n")
        shown = path.relative_to(ROOT) if path.is_relative_to(ROOT) else path
        self.log(f"step '{name}' recorded -> {shown}")

    def load_step(self, name):
        path = self.steps_dir / f"{name}.json"
        if not path.is_file():
            raise SystemExit(f"step '{name}' has no record; run it first")
        return json.loads(path.read_text())

    def require(self, name):
        if not (self.steps_dir / f"{name}.json").is_file():
            raise SystemExit(f"this step requires step '{name}'; run it first")

    # ------------------------------------------------------------------ waits

    def wait_http(self, url, label, timeout_seconds):
        deadline = time.monotonic() + timeout_seconds
        last_error = None
        while time.monotonic() < deadline:
            try:
                with urllib.request.urlopen(urllib.request.Request(url), timeout=3) as response:
                    if response.status < 500:
                        return
            except (urllib.error.URLError, urllib.error.HTTPError, TimeoutError, ConnectionError) as error:
                last_error = error
            time.sleep(1)
        logs = self.docker("logs", "--tail", "30", label, check=False)
        raise SystemExit(f"{label} did not answer {url} within {timeout_seconds}s "
                         f"(last error: {last_error})\n{logs.stdout}{logs.stderr}")

    def wait_mysql(self, timeout_seconds=240):
        deadline = time.monotonic() + timeout_seconds
        while time.monotonic() < deadline:
            state = self.docker("inspect", "-f", "{{.State.Running}}", MYSQL, check=False)
            if state.stdout.strip() != "true":
                logs = self.docker("logs", "--tail", "40", MYSQL, check=False)
                raise SystemExit("MySQL container exited before becoming ready:\n"
                                 + logs.stdout + logs.stderr)
            ping = self.docker("exec", "-e", "MYSQL_PWD", MYSQL, "mysqladmin", "ping", "--silent",
                               check=False, env_extra={"MYSQL_PWD": self.creds["MYSQL_ROOT_PASSWORD"]})
            if ping.returncode == 0:
                return
            time.sleep(2)
        raise SystemExit("MySQL container did not become ready within the deadline")

    def wait_job(self, session, job_id, terminal, timeout_seconds, label):
        deadline = time.monotonic() + timeout_seconds
        status = None
        while time.monotonic() < deadline:
            code, view, _ = session.call("GET", f"/api/v1/jobs/{job_id}")
            if code != 200:
                raise SystemExit(f"GET /jobs/{job_id} -> {code}")
            status = view["status"]
            if status in terminal:
                return view
            time.sleep(2)
        raise SystemExit(f"{label}: job {job_id} still {status} after {timeout_seconds}s")

    def wait_sql(self, statement, wanted, timeout_seconds, label):
        deadline = time.monotonic() + timeout_seconds
        value = None
        while time.monotonic() < deadline:
            value = self.sql_scalar(statement)
            if value in wanted:
                return value
            time.sleep(2)
        raise SystemExit(f"{label}: value {value!r} never became one of {wanted}")

    def assert_running(self, container, settle_seconds=5):
        time.sleep(settle_seconds)
        state = self.docker("inspect", "-f", "{{.State.Running}}", container, check=False)
        if state.stdout.strip() != "true":
            logs = self.docker("logs", "--tail", "40", container, check=False)
            raise SystemExit(f"container {container} is not running:\n{logs.stdout}{logs.stderr}")
        return True

    # ------------------------------------------------------------------ stack

    def clean(self):
        for container in (API, RUNNER, MYSQL, MIGRATE_HELPER, INIT_HELPER, VERIFY_API):
            self.docker("rm", "-f", container, check=False)
        for volume in (STATE_VOLUME, PROJECTS_VOLUME):
            self.docker("volume", "rm", "-f", volume, check=False)
        self.docker("network", "rm", NETWORK, check=False)

    def mysql_up(self):
        self.docker("rm", "-f", MYSQL, check=False)
        # No host port: every SQL statement and file transfer in the drill goes through
        # docker exec / docker cp, so MySQL is reachable only from the drill network.
        # V5 trigger DDL needs log_bin_trust_function_creators=1 under the mysql:8.4
        # default binary logging, exactly as the CI stack and Testcontainers do.
        self.docker("run", "-d", "--name", MYSQL, "--network", NETWORK,
                    "-e", "MYSQL_ROOT_PASSWORD",
                    MYSQL_IMAGE, "--log-bin-trust-function-creators=1",
                    env_extra={"MYSQL_ROOT_PASSWORD": self.creds["MYSQL_ROOT_PASSWORD"]})
        self.wait_mysql()

    def apply_accounts(self, scope="full"):
        sql_text = render_accounts_sql(self.creds, GRANTS_TEMPLATE.read_text(), DB_NAME, scope=scope)
        self.docker("exec", "-i", "-e", "MYSQL_PWD", MYSQL, "mysql", "-uroot", "--batch",
                    input_text=sql_text, env_extra={"MYSQL_PWD": self.creds["MYSQL_ROOT_PASSWORD"]})
        accounts = self.sql_scalar("SELECT COUNT(*) FROM mysql.user WHERE user LIKE 'apphub%';")
        self.log(f"accounts present ({accounts}); {scope} grants applied")

    def build_jars(self):
        api_jars = sorted((ROOT / "backend/apphub-api/target").glob("apphub-api-*.jar"),
                          key=lambda path: path.stat().st_mtime)
        runner_jars = sorted((ROOT / "backend/apphub-runner/target").glob("apphub-runner-*.jar"),
                             key=lambda path: path.stat().st_mtime)
        if os.environ.get("APPHUB_P606_SKIP_BUILD") != "1":
            log_path = self.state / "maven-build.log"
            self.log("building apphub-api and apphub-runner (skipping tests)")
            with open(log_path, "w") as out:
                result = subprocess.run(
                    [str(ROOT / "backend/mvnw"), "-B", "-ntp", "-f", str(ROOT / "backend/pom.xml"),
                     "-pl", "apphub-api,apphub-runner", "-am", "package", "-DskipTests"],
                    cwd=ROOT, stdout=out, stderr=subprocess.STDOUT, env=self.environment())
            if result.returncode != 0:
                raise SystemExit(f"the maven build failed; see {log_path}")
            api_jars = sorted((ROOT / "backend/apphub-api/target").glob("apphub-api-*.jar"),
                              key=lambda path: path.stat().st_mtime)
            runner_jars = sorted((ROOT / "backend/apphub-runner/target").glob("apphub-runner-*.jar"),
                                 key=lambda path: path.stat().st_mtime)
        if not api_jars or not runner_jars:
            raise SystemExit("no apphub-api / apphub-runner jar found under backend/*/target")
        return api_jars[-1], runner_jars[-1]

    def copy_jar(self, container, jar_path, name):
        """docker cp cannot create missing parents inside a created-but-stopped container:
        stage an apphub/current tree locally and copy it onto /opt, which materialises
        /opt/apphub/current/<name> in one step (verified against the engine's cp semantics).
        The staged name mirrors the frozen release layout (/opt/apphub/current/apphub-api.jar).
        """
        stage = self.state / "release-stage" / container
        shutil.rmtree(stage, ignore_errors=True)
        (stage / "apphub" / "current").mkdir(parents=True)
        shutil.copy2(jar_path, stage / "apphub" / "current" / name)
        self.docker("cp", str(stage / "apphub"), f"{container}:/opt")

    def run_migrator(self, action):
        assert action in ("migrate", "validate")
        environment = {
            "APPHUB_MIGRATION_DB_URL": f"jdbc:mysql://{MYSQL}:3306/{DB_NAME}?connectionTimeZone=UTC",
            "APPHUB_MIGRATION_DB_USERNAME": "apphub_migrate",
            "APPHUB_MIGRATION_DB_PASSWORD": self.creds["APPHUB_MIGRATE_DB_PASSWORD"],
        }
        self.docker("rm", "-f", MIGRATE_HELPER, check=False)
        self.docker("create", "--name", MIGRATE_HELPER, "--network", NETWORK,
                    "-e", "APPHUB_MIGRATION_DB_URL", "-e", "APPHUB_MIGRATION_DB_USERNAME",
                    "-e", "APPHUB_MIGRATION_DB_PASSWORD",
                    JAVA_IMAGE, "/opt/java/openjdk/bin/java",
                    "-Dloader.main=dev.apphub.core.SchemaMigrator",
                    "-cp", "/opt/apphub/current/apphub-api.jar",
                    "org.springframework.boot.loader.launch.PropertiesLauncher", action,
                    env_extra=environment)
        self.copy_jar(MIGRATE_HELPER, self.api_jar, "apphub-api.jar")
        self.docker("start", MIGRATE_HELPER)
        code = self.docker("wait", MIGRATE_HELPER).stdout.strip()
        logs = self.docker("logs", MIGRATE_HELPER, check=False)
        self.docker("rm", "-f", MIGRATE_HELPER, check=False)
        combined = (logs.stdout + logs.stderr).strip()
        if code != "0":
            raise SystemExit(f"SchemaMigrator {action} exited {code}:\n{combined[-600:]}")
        return {"action": action, "exitCode": int(code), "outputTail": combined.splitlines()[-5:]}

    def api_environment(self, port, master_key):
        environment = {
            "APPHUB_DB_URL": f"jdbc:mysql://{MYSQL}:3306/{DB_NAME}?connectionTimeZone=UTC",
            "APPHUB_DB_USERNAME": "apphub_api",
            "APPHUB_DB_PASSWORD": self.creds["APPHUB_DB_PASSWORD"],
            "APPHUB_FLYWAY_ENABLED": "false",
            "APPHUB_API_ADDRESS": "0.0.0.0",
            "APPHUB_API_PORT": str(port),
            "APPHUB_ALLOWED_ROOT_BASES": PROJECTS_ROOT_IN_CONTAINER,
            "APPHUB_IMPORT_PACKAGE_DIRECTORY": f"{STATE_ROOT_IN_CONTAINER}/imports",
            "APPHUB_IMPORT_MAX_RECORDS": "5000",
            "APPHUB_SECRET_STORE_DIRECTORY": f"{STATE_ROOT_IN_CONTAINER}/secrets",
            "APPHUB_CONFIG_STORE_DIRECTORY": f"{STATE_ROOT_IN_CONTAINER}/configs",
            "APPHUB_LOG_DIRECTORY": f"{STATE_ROOT_IN_CONTAINER}/logs",
            "APPHUB_LOG_CURSOR_KEY": self.creds["APPHUB_LOG_CURSOR_KEY"],
            "APPHUB_BOOTSTRAP_ADMIN_USERNAME": "admin",
            "APPHUB_BOOTSTRAP_ADMIN_PASSWORD": self.creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"],
            "APPHUB_SECURITY_METRICS_ALLOW": "127.0.0.1",
            "APPHUB_OPS_STALENESS_SECONDS": "60",
            "APPHUB_OPS_REFRESH_SECONDS": "5",
            "APPHUB_OPS_REFRESH_WAIT_SECONDS": "5",
            "APPHUB_OPS_DISK_PATHS": STATE_ROOT_IN_CONTAINER,
            "APPHUB_OPS_BACKUP_DIRECTORY": f"{STATE_ROOT_IN_CONTAINER}/backups",
        }
        if master_key is not None:
            environment["APPHUB_SECRET_MASTER_KEY"] = master_key
        return environment

    def runner_environment(self):
        return {
            "APPHUB_DB_URL": f"jdbc:mysql://{MYSQL}:3306/{DB_NAME}"
                             "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true",
            "APPHUB_RUNNER_DB_USERNAME": "apphub_runner",
            "APPHUB_RUNNER_DB_PASSWORD": self.creds["APPHUB_RUNNER_DB_PASSWORD"],
            "APPHUB_RUNNER_IDENTITY": RUNNER_IDENTITY,
            "APPHUB_RUNNER_LEASE_TTL_SECONDS": "30",
            "APPHUB_RUNNER_MAX_JOBS_PER_PASS": "4",
            "APPHUB_RUNNER_BASELINE_PATH": "/opt/java/openjdk/bin:/usr/bin:/bin",
            "APPHUB_RUNNER_DRIVE_LOOP": "true",
            "APPHUB_RUNNER_IDLE_INTERVAL_SECONDS": "2",
            "APPHUB_RUNNER_HEARTBEAT_INTERVAL_SECONDS": "10",
            "APPHUB_RUNNER_ALLOWED_ENV": "",
            "APPHUB_RUNNER_LOG_DIRECTORY": f"{STATE_ROOT_IN_CONTAINER}/logs",
            "APPHUB_RUNNER_ARTIFACT_DIRECTORY": f"{STATE_ROOT_IN_CONTAINER}/artifacts",
            "TMPDIR": f"{STATE_ROOT_IN_CONTAINER}/workspace",
        }

    @staticmethod
    def _env_args(environment):
        return [item for name in environment for item in ("-e", name)]

    def start_api(self, name, port, master_key, wait=True):
        """Create, fill and start one API container; wait for the csrf endpoint."""
        environment = self.api_environment(port, master_key)
        self.docker("rm", "-f", name, check=False)
        self.docker("create", "--name", name, "--network", NETWORK,
                    "-p", f"127.0.0.1:{port}:{port}",
                    "-v", f"{STATE_VOLUME}:{STATE_ROOT_IN_CONTAINER}",
                    "-v", f"{PROJECTS_VOLUME}:{PROJECTS_ROOT_IN_CONTAINER}",
                    *self._env_args(environment),
                    JAVA_IMAGE, "/opt/java/openjdk/bin/java", "-XX:MaxRAMPercentage=75",
                    "-jar", "/opt/apphub/current/apphub-api.jar",
                    env_extra=environment)
        self.copy_jar(name, self.api_jar, "apphub-api.jar")
        self.docker("start", name)
        if wait:
            self.wait_http(f"http://127.0.0.1:{port}/api/v1/auth/csrf", name, 180)
            self.assert_running(name, settle_seconds=0)
        return environment

    def start_runner(self):
        environment = self.runner_environment()
        self.docker("rm", "-f", RUNNER, check=False)
        self.docker("create", "--name", RUNNER, "--network", NETWORK,
                    "-v", f"{STATE_VOLUME}:{STATE_ROOT_IN_CONTAINER}",
                    "-v", f"{PROJECTS_VOLUME}:{PROJECTS_ROOT_IN_CONTAINER}",
                    *self._env_args(environment),
                    JAVA_IMAGE, "/opt/java/openjdk/bin/java", "-XX:MaxRAMPercentage=50",
                    "-jar", "/opt/apphub/current/apphub-runner.jar",
                    env_extra=environment)
        self.copy_jar(RUNNER, self.runner_jar, "apphub-runner.jar")
        self.docker("start", RUNNER)

    def volume_init(self, restored=None):
        """Fill the volumes: the state tree, the operator source file, the directory modes."""
        environment = {}
        self.docker("rm", "-f", INIT_HELPER, check=False)
        self.docker("create", "--name", INIT_HELPER,
                    "-v", f"{STATE_VOLUME}:{STATE_ROOT_IN_CONTAINER}",
                    "-v", f"{PROJECTS_VOLUME}:{PROJECTS_ROOT_IN_CONTAINER}",
                    JAVA_IMAGE, "sleep", "300", env_extra=environment)
        self.docker("start", INIT_HELPER)
        directories = ("secrets", "configs", "logs", "artifacts", "imports", "backups", "workspace")
        self.exec_in(INIT_HELPER, "mkdir -p " + " ".join(
            [f"{STATE_ROOT_IN_CONTAINER}/{item}" for item in directories]
            + [f"{PROJECTS_ROOT_IN_CONTAINER}/{PROJECT_DIR}"]))
        if restored is not None:
            for kind in STATE_KINDS:
                source = Path(restored) / kind
                if source.is_dir() and any(source.iterdir()):
                    self.docker("cp", f"{source}/.", f"{INIT_HELPER}:{STATE_ROOT_IN_CONTAINER}/{kind}/")
        self.docker("cp", str(self.source_dir / "HealthServer.java"),
                    f"{INIT_HELPER}:{HEALTH_SERVER_PATH}")
        self.exec_in(INIT_HELPER, "; ".join([
            f"chown -R root:root {STATE_ROOT_IN_CONTAINER} {PROJECTS_ROOT_IN_CONTAINER}",
            f"chmod 0700 {STATE_ROOT_IN_CONTAINER}/secrets",
            f"chmod 0750 {STATE_ROOT_IN_CONTAINER}/configs {STATE_ROOT_IN_CONTAINER}/artifacts "
            f"{STATE_ROOT_IN_CONTAINER}/workspace {STATE_ROOT_IN_CONTAINER}/imports",
            f"chmod 2750 {STATE_ROOT_IN_CONTAINER}/logs",
            f"chmod 0755 {PROJECTS_ROOT_IN_CONTAINER} {PROJECTS_ROOT_IN_CONTAINER}/{PROJECT_DIR}",
        ]))
        listing = self.exec_in(INIT_HELPER,
                               f"find {STATE_ROOT_IN_CONTAINER} -type f | wc -l; "
                               f"stat -c '%a %U:%G %n' {STATE_ROOT_IN_CONTAINER}/secrets "
                               f"{STATE_ROOT_IN_CONTAINER}/logs {HEALTH_SERVER_PATH}")
        self.docker("rm", "-f", INIT_HELPER, check=False)
        return listing.splitlines()

    # ------------------------------------------------------------------ phases

    def preflight(self):
        probe = self.docker("info", "--format",
                            "{{.Name}} | OSType {{.OSType}} | server {{.ServerVersion}} | "
                            "{{.OperatingSystem}} | {{.Driver}}")
        engine = probe.stdout.strip()
        if "OSType linux" not in engine:
            raise SystemExit(f"the drill needs a Linux engine: {engine}")
        for image in (MYSQL_IMAGE, JAVA_IMAGE):
            inspect = self.docker("image", "inspect", image, check=False)
            if inspect.returncode != 0:
                raise SystemExit(f"image {image} is not present locally; pull it first "
                                 f"(docker pull {image})")
        for port in (self.api_port, self.verify_port):
            if not port_is_free(port):
                raise SystemExit(f"host port {port} is already in use; free it or set "
                                 "APPHUB_P606_API_PORT / APPHUB_P606_VERIFY_PORT")
        self.api_jar, self.runner_jar = self.build_jars()
        self.record = {
            "engine": engine,
            "dockerHost": os.environ.get("DOCKER_HOST", "(default context)"),
            "images": {"mysql": MYSQL_IMAGE, "java": JAVA_IMAGE},
            "apiPort": self.api_port,
            "verifyPort": self.verify_port,
            "apiJar": {"name": self.api_jar.name, "bytes": self.api_jar.stat().st_size,
                       "sha256": sha256_file(self.api_jar)},
            "runnerJar": {"name": self.runner_jar.name, "bytes": self.runner_jar.stat().st_size,
                          "sha256": sha256_file(self.runner_jar)},
            "portsFree": [self.api_port, self.verify_port],
            "preflightUtc": utc_now(),
        }
        self.save_step("preflight", dict(self.record))
        self.log(f"preflight ok: {engine}")

    def ensure_creds(self):
        if self.creds_path.exists():
            self.creds = read_creds(self.creds_path)
            return
        self.creds = generate_creds()
        write_creds(self.creds_path, self.creds)
        self.log(f"generated throwaway credentials at {self.creds_path} (mode 600, never an artifact)")

    def jars_from_record(self):
        """Re-resolve the jars preflight recorded; a changed jar is a different drill input."""
        record = self.load_step("preflight")
        self.api_jar = ROOT / "backend/apphub-api/target" / record["apiJar"]["name"]
        self.runner_jar = ROOT / "backend/apphub-runner/target" / record["runnerJar"]["name"]
        for path, recorded in ((self.api_jar, record["apiJar"]), (self.runner_jar, record["runnerJar"])):
            if not path.is_file():
                raise SystemExit(f"{path} is missing; re-run preflight")
            if sha256_file(path) != recorded["sha256"]:
                raise SystemExit(f"{path} changed since preflight; re-run preflight")

    def run_backup_tool(self, arguments, expect_status="passed"):
        """Run tools/apphub-backup.py; the credentials travel in the subprocess environment only."""
        environment = self.environment()
        environment["MYSQL_PWD"] = self.creds["MYSQL_ROOT_PASSWORD"]
        for key in CRED_KEYS:
            environment[key] = self.creds[key]
        result = subprocess.run([sys.executable, "-B", str(BACKUP_TOOL), *arguments],
                                capture_output=True, text=True, env=environment)
        summary = None
        try:
            summary = json.loads(result.stdout)
        except json.JSONDecodeError:
            pass
        if result.returncode != 0:
            raise SystemExit(f"apphub-backup {arguments[0]} exited {result.returncode}: "
                             f"{(result.stderr or result.stdout).strip()[:600]}")
        if expect_status and (summary is None or summary.get("status") != expect_status):
            raise SystemExit(f"apphub-backup {arguments[0]} did not report {expect_status}: {summary}")
        return summary

    def create_backup(self, stamp):
        # run_backup_tool owns the [interpreter, -B, tool] prefix; passing it here too would
        # shift "create" out of argv[1] and argparse would reject the whole command.
        command = ["create",
                   "--backup-dir", str(self.backups), "--stamp", stamp,
                   "--dump-via", f"docker:{MYSQL}", "--db-name", DB_NAME, "--db-user", "root",
                   "--db-password-env", "MYSQL_PWD"]
        for kind in STATE_KINDS:
            command += [f"--{kind}-dir", str(self.staging_out / kind)]
        for key in CRED_KEYS:
            command += ["--forbid-value-env", key]
        return self.run_backup_tool(command)

    # ------------------------------------------------------------------ phases

    def up(self):
        self.require("preflight")
        self.ensure_creds()
        self.jars_from_record()
        self.log("up: clean network, volumes, MySQL, accounts, schema, API, runner registration, Runner")
        self.clean()
        self.docker("network", "create", NETWORK)
        for volume in (STATE_VOLUME, PROJECTS_VOLUME):
            self.docker("volume", "create", volume)
        self.mysql_up()
        self.apply_accounts(scope="bootstrap")
        migration = self.run_migrator("migrate")
        self.apply_accounts()
        self.source_dir.mkdir(parents=True, exist_ok=True)
        source = extract_health_server_source(HEALTH_SERVER_HELPER)
        (self.source_dir / "HealthServer.java").write_text(source)
        volume_listing = self.volume_init()
        self.start_api(API, self.api_port, self.creds["APPHUB_SECRET_MASTER_KEY"])
        registration = REGISTRATION_TEMPLATE.read_text().replace("__RUNNER_IDENTITY__", RUNNER_IDENTITY)
        if "__RUNNER_IDENTITY__" in registration:
            raise SystemExit("the runner registration template still contains its placeholder")
        self.sql(registration, database=DB_NAME)
        registered = self.sql_scalar(
            f"SELECT COUNT(*) FROM runner_instances WHERE identity_key = '{RUNNER_IDENTITY}';")
        if registered != "1":
            raise SystemExit(f"the runner registration row is missing after the insert: {registered}")
        self.start_runner()
        self.assert_running(RUNNER)
        self.wait_sql(f"SELECT status FROM runner_instances WHERE identity_key = '{RUNNER_IDENTITY}';",
                      {"RUNNING"}, 90, "runner heartbeat")
        self.save_step("up", {
            "engine": self.load_step("preflight")["engine"],
            "migration": migration,
            "healthServerSource": {"bytes": len(source),
                                   "sha256": hashlib.sha256(source.encode()).hexdigest()},
            "volumeListing": volume_listing,
            "runnerIdentity": RUNNER_IDENTITY,
            "runnerRegistered": True,
        })
        self.log("up complete: API on 127.0.0.1:%d, runner registered and beating" % self.api_port)

    def workload(self):
        self.require("up")
        self.ensure_creds()
        session = ApiSession(f"http://127.0.0.1:{self.api_port}")
        session.login("admin", self.creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"])

        status, root, _ = session.call("POST", "/api/v1/roots",
                                       {"name": "P6-06 restore drill root", "path": PROJECTS_ROOT_IN_CONTAINER},
                                       expect=201)
        root_id = root["id"]
        # The contract cannot create projects (they arrive from scans/imports), so the row mirrors
        # ci-e2e-seed.py; every other write below goes through the real API.
        self.sql("INSERT INTO projects (root_id, name, relative_path, path_hash, ecosystem, framework, "
                 "description, scan_status) "
                 f"SELECT {root_id}, 'Drill Service', '{PROJECT_DIR}', SHA2('{PROJECT_DIR}', 256), 'JAVA', "
                 f"'Spring', 'P6-06 restore drill fixture', 'SUCCEEDED' WHERE NOT EXISTS "
                 f"(SELECT 1 FROM projects WHERE root_id = {root_id} AND path_hash = SHA2('{PROJECT_DIR}', 256))",
                 database=DB_NAME)
        status, projects, _ = session.call("GET", "/api/v1/projects?size=50&sort=name&direction=asc",
                                           expect=200)
        project = next((item for item in projects["items"] if item["name"] == "Drill Service"), None)
        if project is None:
            raise SystemExit("the drill project row is not visible through the API")
        project_id = project["id"]

        # One secret version whose loss/readability the whole drill turns on.
        status, secret, _ = session.call(
            "PUT", f"/api/v1/projects/{project_id}/secrets/{SECRET_NAME}",
            {"baseVersion": 0, "op": "set", "value": self.creds["DRILL_SECRET_VALUE"]}, expect=200)
        secret_version_id = secret["currentVersionId"]
        if not secret_version_id:
            raise SystemExit(f"the secret PUT returned no version: {secret}")

        # A config version that pins that exact secret version: the rollback re-verifies it. The
        # secrets map is keyed by the project secret name (the server resolves key -> secret row),
        # so the key must be SECRET_NAME, not an arbitrary field label.
        status, config, _ = session.call("POST", f"/api/v1/projects/{project_id}/config-versions", {
            "relativePath": ".env",
            "baseVersion": 0,
            "fields": {"APP_PORT": {"op": "set", "value": TARGET_PORT}},
            "secrets": {SECRET_NAME: {"op": "set", "secretVersionId": secret_version_id}},
        }, expect=201)
        config_version_id = config["id"]

        def create_script(name, display, executable, args, kind, category, timeout):
            status, created, _ = session.call("POST", f"/api/v1/projects/{project_id}/scripts", {
                "name": name, "displayName": display,
                "definition": {
                    "executable": executable, "argsTemplate": args,
                    "parameterSchema": {"type": "object", "properties": {}, "required": [],
                                        "additionalProperties": False},
                    "cwdRelativePath": ".", "kind": kind, "sensitiveCategory": category,
                    "timeoutSeconds": timeout,
                },
            }, expect=201)
            return {"id": created["id"], "versionId": created["currentVersionId"]}

        scripts = {
            "build": create_script("drill-build", "Compile the drill service", "javac",
                                   ["HealthServer.java"], "COMMAND", "DEPLOY", 120),
            "start": create_script("drill-start", "Serve the drill service", "java",
                                   ["HealthServer.java", str(TARGET_PORT), TARGET_HEALTH_PATH],
                                   "SERVICE", "DEPLOY", 120),
            "sleeper": create_script("drill-sleeper", "Long-running drill job", "sleep",
                                     ["300"], "COMMAND", "GENERAL", 600),
            "check": create_script("drill-check", "Post-restore smoke job", "echo",
                                   ["drill-ok"], "COMMAND", "GENERAL", 60),
        }

        status, _, project_etag = session.call("GET", f"/api/v1/projects/{project_id}", expect=200)
        status, targets, _ = session.call("GET", f"/api/v1/projects/{project_id}/targets", expect=200)
        if not any(item["environment"] == "DEVELOPMENT" for item in targets["items"]):
            session.call("PUT", f"/api/v1/projects/{project_id}/targets", {
                "items": [{
                    "environment": "DEVELOPMENT", "driver": "LOCAL_PROCESS",
                    "buildScriptVersionId": scripts["build"]["versionId"],
                    "startScriptVersionId": scripts["start"]["versionId"],
                    "artifactPath": ARTIFACT_NAME, "port": TARGET_PORT,
                    "healthPath": TARGET_HEALTH_PATH, "healthTimeoutSeconds": 30,
                }],
            }, {"If-Match": project_etag}, expect=200)
        status, targets, _ = session.call("GET", f"/api/v1/projects/{project_id}/targets", expect=200)
        target = next(item for item in targets["items"] if item["environment"] == "DEVELOPMENT")
        target_id = target["id"]

        # Deploy v1 through the real pipeline: build, publish a release, stop nothing, start and probe.
        status, accepted, _ = session.call(
            "POST", f"/api/v1/projects/{project_id}/deployments",
            {"targetId": target_id, "version": "v1", "configVersionId": config_version_id},
            {"If-Match": target["etag"], "Idempotency-Key": "p606-workload-deploy-v1"}, expect=202)
        job = self.wait_job(session, accepted["jobId"], JOB_TERMINAL, 300, "deploy v1")
        if job["status"] != "SUCCEEDED":
            raise SystemExit(f"deploy v1 ended as {job['status']} ({job['errorCode']})")
        status, deployments, _ = session.call("GET",
                                              f"/api/v1/projects/{project_id}/deployments?size=20",
                                              expect=200)
        deployment = next((item for item in deployments["items"] if item["jobId"] == accepted["jobId"]),
                          None)
        if deployment is None or deployment["status"] != "SUCCEEDED" or not deployment["release"]:
            raise SystemExit(f"deploy v1 did not produce a release: {deployment}")
        if deployment["release"]["version"] != "v1":
            raise SystemExit(f"the release label is {deployment['release']['version']}, not v1")
        release_v1 = deployment["releaseId"]
        status, targets, _ = session.call("GET", f"/api/v1/projects/{project_id}/targets", expect=200)
        if targets["items"][0]["activeReleaseId"] != release_v1:
            raise SystemExit("the active pointer did not move to release v1")

        # A long-running COMMAND job that will be RUNNING when the disaster strikes.
        status, accepted, _ = session.call("POST", f"/api/v1/projects/{project_id}/commands", {
            "scriptId": scripts["sleeper"]["id"], "scriptVersionId": scripts["sleeper"]["versionId"],
            "configVersionId": None, "parameters": {},
        }, {"Idempotency-Key": "p606-workload-sleeper"}, expect=202)
        sleeper_job_id = accepted["jobId"]
        view = self.wait_job(session, sleeper_job_id, ("RUNNING",) + JOB_TERMINAL, 90, "sleeper job")
        if view["status"] != "RUNNING":
            raise SystemExit(f"the sleeper job ended as {view['status']} instead of staying RUNNING")

        self.save_step("workload", {
            "rootId": root_id, "projectId": project_id,
            "secretName": SECRET_NAME, "secretVersionId": secret_version_id,
            "secretAggregateVersion": secret["version"],
            "configVersionId": config_version_id, "configPath": ".env",
            "scripts": scripts,
            "targetId": target_id, "targetPort": TARGET_PORT, "targetHealthPath": TARGET_HEALTH_PATH,
            "deployV1": {"jobId": deployment["jobId"], "releaseId": release_v1,
                         "status": "SUCCEEDED"},
            "sleeperJobId": sleeper_job_id,
        })
        self.log(f"workload complete: release v1 active, job {sleeper_job_id} RUNNING")

    def backup(self):
        self.require("workload")
        self.ensure_creds()
        workload = self.load_step("workload")
        # The engine shares no host directories with the host, so the file sides bridge through a
        # host staging copy; member and archive digests still come from the backup tool itself.
        shutil.rmtree(self.staging_out, ignore_errors=True)
        for kind in STATE_KINDS:
            target = self.staging_out / kind
            target.mkdir(parents=True)
            self.docker("cp", f"{API}:{STATE_ROOT_IN_CONTAINER}/{kind}/.", str(target) + "/")
        staged = {kind: sum(1 for path in (self.staging_out / kind).rglob("*") if path.is_file())
                  for kind in STATE_KINDS}
        if any(count == 0 for count in staged.values()):
            raise SystemExit(f"the staged state kinds are not all populated: {staged}")

        stamp = utc_stamp()
        created = self.create_backup(stamp)
        set_dir = Path(created["setDirectory"])
        manifest = json.loads((set_dir / "manifest.json").read_text())
        backup_point = manifest["consistencyPoint"]["dumpFinishedUtc"]
        verified = self.run_backup_tool(["verify", "--backup", str(set_dir)])
        self.log(f"backup {stamp} created and verified: dump {created['dumpSha256'][:12]}..., "
                 f"files {created['fileCounts']}")

        # The RPO marker: a real write through the API after the backup point, provably absent
        # from the backup set (and therefore provably lost in the disaster). The marks are
        # second-resolution UTC, so two short real waits keep the backup point, the marker and
        # the later disaster in distinct seconds; without them the loss window would read as a
        # zero-length interval, which proves nothing even though the marker is provably gone.
        time.sleep(1)
        session = ApiSession(f"http://127.0.0.1:{self.api_port}")
        session.login("admin", self.creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"])
        status, secret, _ = session.call(
            "PUT", f"/api/v1/projects/{workload['projectId']}/secrets/{SECRET_NAME}",
            {"baseVersion": workload["secretAggregateVersion"], "op": "set",
             "value": self.creds["DRILL_SECRET_VALUE"] + "-marker"}, expect=200)
        marker_written = utc_now()
        time.sleep(2)
        if secret["version"] <= workload["secretAggregateVersion"]:
            raise SystemExit(f"the RPO marker did not advance the secret version: {secret}")

        log_member = next((member for member in manifest["directories"]["logs"]["files"]
                           if member["path"] == f"{workload['sleeperJobId']}.log"), None)
        if log_member is None:
            raise SystemExit("the backup set carries no log member for the running job")
        self.save_step("backup", {
            "stamp": stamp, "setDirectory": str(set_dir), "verifyStatus": verified["status"],
            "backupPointUtc": backup_point, "markerWrittenUtc": marker_written,
            "dumpSha256": created["dumpSha256"], "dumpBytes": created["dumpBytes"],
            "fileCounts": created["fileCounts"], "stagedFileCounts": staged,
            "absentDirectories": created["absentDirectories"],
            "references": created["references"], "keySeparation": created["keySeparation"],
            "sleeperLogMember": {"path": log_member["path"], "bytes": log_member["bytes"],
                                 "sha256": log_member["sha256"]},
            "markerSecret": {"secretName": SECRET_NAME, "aggregateVersion": secret["version"],
                             "currentVersionId": secret["currentVersionId"]},
        })
        self.log(f"backup step complete; RPO marker written at {marker_written}")

    def disaster(self):
        self.require("backup")
        backup = self.load_step("backup")
        set_dir = Path(backup["setDirectory"])
        if not set_dir.is_dir():
            raise SystemExit("the backup set is missing before the disaster; nothing to restore")
        disaster_utc = utc_now()
        self.log("disaster: killing and removing the API, Runner and MySQL, then both volumes")
        for container in (RUNNER, API, MYSQL):
            self.docker("kill", container, check=False)
        for container in (RUNNER, API, MYSQL):
            self.docker("rm", "-f", container, check=False)
        for volume in (STATE_VOLUME, PROJECTS_VOLUME):
            self.docker("volume", "rm", "-f", volume)
        leftover = self.docker("ps", "-a", "--filter", "name=apphub-p606",
                               "--format", "{{.Names}}").stdout.strip()
        volumes = self.docker("volume", "ls", "--filter", "name=apphub-p606",
                              "--format", "{{.Name}}").stdout.strip()
        if leftover:
            raise SystemExit(f"containers survived the disaster: {leftover}")
        if volumes:
            raise SystemExit(f"volumes survived the disaster: {volumes}")
        if not set_dir.is_dir():
            raise SystemExit("the backup set vanished with the disaster")
        self.save_step("disaster", {
            "disasterUtc": disaster_utc,
            "containersRemoved": [RUNNER, API, MYSQL],
            "volumesRemoved": [STATE_VOLUME, PROJECTS_VOLUME],
            "leftoverContainers": leftover, "leftoverVolumes": volumes,
            "backupSetIntact": True,
        })
        self.log("disaster complete: the stack is gone, the host backup set is intact")

    # ------------------------------------------------------------------ recovery phases

    def restore(self):
        self.require("disaster")
        self.ensure_creds()
        self.jars_from_record()
        workload = self.load_step("workload")
        backup = self.load_step("backup")
        set_dir = Path(backup["setDirectory"])
        self.log("restore: verify bytes, files, empty database, dump, schema, key refusals, reveal")

        verify = self.run_backup_tool(["verify", "--backup", str(set_dir)])
        shutil.rmtree(self.staging_in, ignore_errors=True)
        self.staging_in.mkdir(parents=True)
        files = self.run_backup_tool(["restore", "--backup", str(set_dir), "--into", str(self.staging_in),
                                      "--files-only"])
        restored_counts = {kind: entry.get("restored", 0) for kind, entry in files["files"].items()}
        if sorted(restored_counts) != sorted(STATE_KINDS) or any(
                restored_counts[kind] == 0 for kind in STATE_KINDS):
            raise SystemExit(f"the file restore did not cover every kind: {restored_counts}")

        # A fresh empty instance, the same three accounts, then the dump: the tool refuses a
        # non-empty database, so an importer that finds tables would have failed here.
        self.mysql_up()
        self.apply_accounts(scope="bootstrap")
        database = self.run_backup_tool(["restore", "--backup", str(set_dir), "--database-only",
                                         "--restore-via", f"docker:{MYSQL}", "--db-name", DB_NAME,
                                         "--db-user", "root", "--db-password-env", "MYSQL_PWD"])
        tables = self.sql_scalar(
            f"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = '{DB_NAME}';")
        if not tables.isdigit() or int(tables) < 1:
            raise SystemExit(f"the restored database carries no tables: {tables}")
        # The imported tables exist again, so the table-level half of the grants template can
        # land exactly like it does on a provisioned host.
        self.apply_accounts()

        migration = self.run_migrator("validate")
        if not any("Migration validation passed" in line for line in migration["outputTail"]):
            raise SystemExit(f"SchemaMigrator validate did not confirm the restored schema: {migration}")

        runner_row = self.sql_scalar(
            f"SELECT COUNT(*) FROM runner_instances WHERE identity_key = '{RUNNER_IDENTITY}';")
        if runner_row != "1":
            raise SystemExit("the restored dump does not carry the runner registration row")
        sleeper_after = self.sql_scalar(
            f"SELECT CONCAT(status, '/', IFNULL(error_code, '')) FROM execution_jobs "
            f"WHERE id = {workload['sleeperJobId']};")
        if not sleeper_after.startswith("RUNNING"):
            raise SystemExit(f"the restored in-flight job reads {sleeper_after}, not RUNNING")
        secret_versions = self.sql_scalar(
            "SELECT COUNT(*) FROM secret_versions v JOIN project_secrets s "
            "ON s.project_id = v.project_id AND s.id = v.secret_id "
            f"WHERE v.project_id = {workload['projectId']} AND s.name = '{SECRET_NAME}';")
        if secret_versions != "1":
            raise SystemExit(f"the RPO marker survived the restore: {secret_versions} secret version(s)")

        volume_listing = self.volume_init(restored=self.staging_in)

        # The keyless API boots (boot never needs the key) and refuses to reveal.
        keyless = ApiSession(f"http://127.0.0.1:{self.verify_port}")
        self.start_api(VERIFY_API, self.verify_port, None)
        keyless.login("admin", self.creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"])
        status, payload, _ = keyless.call(
            "POST", f"/api/v1/projects/{workload['projectId']}/secrets/{SECRET_NAME}/reveal",
            {"secretVersionId": workload["secretVersionId"],
             "reason": "P6-06 drill: keyless refusal"}, expect=503)
        keyless_code = payload.get("code")
        if keyless_code != "SECRET_STORE_UNAVAILABLE":
            raise SystemExit(f"the keyless reveal failed with {keyless_code}, not SECRET_STORE_UNAVAILABLE")
        self.docker("rm", "-f", VERIFY_API)

        # A wrong key is refused too, and a rollback pinned to the restored secret is refused
        # before any job row exists: the undecryptable release must not be substituted.
        wrong = ApiSession(f"http://127.0.0.1:{self.verify_port}")
        self.start_api(VERIFY_API, self.verify_port, base64.b64encode(secrets.token_bytes(32)).decode())
        wrong.login("admin", self.creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"])
        status, payload, _ = wrong.call(
            "POST", f"/api/v1/projects/{workload['projectId']}/secrets/{SECRET_NAME}/reveal",
            {"secretVersionId": workload["secretVersionId"],
             "reason": "P6-06 drill: wrong-key refusal"}, expect=503)
        wrong_code = payload.get("code")
        if wrong_code != "SECRET_STORE_UNAVAILABLE":
            raise SystemExit(f"the wrong-key reveal failed with {wrong_code}, not SECRET_STORE_UNAVAILABLE")
        status, targets, _ = wrong.call("GET", f"/api/v1/projects/{workload['projectId']}/targets",
                                        expect=200)
        status, payload, _ = wrong.call(
            "POST", f"/api/v1/targets/{workload['targetId']}/rollbacks",
            {"releaseId": workload["deployV1"]["releaseId"]},
            {"If-Match": targets["items"][0]["etag"], "Idempotency-Key": "p606-wrong-key-rollback"},
            expect=409)
        rollback_code = payload.get("code")
        if rollback_code != "SECRET_VERSION_UNAVAILABLE":
            raise SystemExit(f"the wrong-key rollback failed with {rollback_code}, not SECRET_VERSION_UNAVAILABLE")
        rollback_jobs = self.sql_scalar("SELECT COUNT(*) FROM execution_jobs WHERE type = 'ROLLBACK';")
        if rollback_jobs != "0":
            raise SystemExit("the refused rollback still created a job row")
        self.docker("rm", "-f", VERIFY_API)

        # The escrowed key: the restored secret version must decrypt to the backed-up value.
        session = ApiSession(f"http://127.0.0.1:{self.api_port}")
        self.start_api(API, self.api_port, self.creds["APPHUB_SECRET_MASTER_KEY"])
        api_serving = utc_now()
        session.login("admin", self.creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"])
        status, revealed, _ = session.call(
            "POST", f"/api/v1/projects/{workload['projectId']}/secrets/{SECRET_NAME}/reveal",
            {"secretVersionId": workload["secretVersionId"],
             "reason": "P6-06 drill: restored value check"}, expect=200)
        if revealed.get("value") != self.creds["DRILL_SECRET_VALUE"]:
            raise SystemExit("the restored secret does not decrypt to the backed-up value")
        status, secrets_page, _ = session.call(
            "GET", f"/api/v1/projects/{workload['projectId']}/secrets?size=50", expect=200)
        current = next(item for item in secrets_page["items"] if item["name"] == SECRET_NAME)
        if current["version"] != workload["secretAggregateVersion"] \
                or current["currentVersionId"] != workload["secretVersionId"]:
            raise SystemExit(f"the RPO marker survived the restore: {current}")

        self.save_step("restore", {
            "verifyStatus": verify["status"],
            "files": {"restored": restored_counts,
                      "manifestFileCounts": {kind: backup["fileCounts"].get(kind) for kind in STATE_KINDS},
                      "volumeListing": volume_listing},
            "database": {"imported": bool(database["database"]["imported"]), "tables": int(tables)},
            "migration": migration,
            "runnerRowRestored": runner_row == "1",
            "sleeperStateAfterRestore": sleeper_after,
            "markerLoss": {"secretVersionsFound": int(secret_versions),
                           "aggregateVersionAfterRestore": current["version"]},
            "keylessReveal": {"status": 503, "code": keyless_code},
            "wrongKeyReveal": {"status": 503, "code": wrong_code},
            "wrongKeyRollback": {"status": 409, "code": rollback_code,
                                 "rollbackJobsCreated": int(rollback_jobs)},
            "keyedReveal": {"status": 200, "valueMatches": True},
            "apiServingUtc": api_serving,
        })
        self.log("restore complete: bytes verified, schema validated, key refusals proven, value revealed")

    def reconcile(self):
        self.require("restore")
        self.ensure_creds()
        # Phases also run as separate processes; re-resolve and re-digest the jars from the
        # preflight record so the phase never depends on state left in memory by an earlier run.
        self.jars_from_record()
        workload = self.load_step("workload")
        backup = self.load_step("backup")
        self.log("reconcile: start the Runner; the in-flight job must freeze UNKNOWN, never re-run")
        self.start_runner()
        self.assert_running(RUNNER)
        session = ApiSession(f"http://127.0.0.1:{self.api_port}")
        session.login("admin", self.creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"])
        view = self.wait_job(session, workload["sleeperJobId"], ("UNKNOWN",), 180, "reconcile freeze")
        reconciled_utc = utc_now()
        if view["errorCode"] != "LEASE_EXPIRED":
            raise SystemExit(f"the frozen job carries {view['errorCode']} instead of LEASE_EXPIRED")

        # The restored log must be byte-identical: a re-run would have appended fresh lines.
        member = backup["sleeperLogMember"]
        target = self.staging_out / "reconcile"
        shutil.rmtree(target, ignore_errors=True)
        target.mkdir(parents=True)
        self.docker("cp", f"{RUNNER}:{STATE_ROOT_IN_CONTAINER}/logs/{member['path']}",
                    str(target / member["path"]))
        digest = sha256_file(target / member["path"])
        if digest != member["sha256"]:
            raise SystemExit("the job log changed after the restore; the frozen job was re-run")

        self.save_step("reconcile", {
            "frozenJob": {"jobId": workload["sleeperJobId"], "status": view["status"],
                          "errorCode": view["errorCode"]},
            "logDigest": {"member": member, "restoredSha256": digest, "identical": True},
            "reconciledUtc": reconciled_utc,
        })
        self.log("reconcile complete: frozen UNKNOWN/LEASE_EXPIRED, log byte-identical")

    def resume(self):
        self.require("reconcile")
        self.ensure_creds()
        # Same reasoning as reconcile: resume may run alone, and it still belongs to the drill
        # whose input digests preflight fixed; a rebuilt jar is a different drill, not a resume.
        self.jars_from_record()
        workload = self.load_step("workload")
        session = ApiSession(f"http://127.0.0.1:{self.api_port}")
        session.login("admin", self.creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"])

        # v2: a fresh build and a real switchover against the restored database, stores and source.
        status, targets, _ = session.call("GET", f"/api/v1/projects/{workload['projectId']}/targets",
                                          expect=200)
        status, accepted, _ = session.call(
            "POST", f"/api/v1/projects/{workload['projectId']}/deployments",
            {"targetId": workload["targetId"], "version": "v2",
             "configVersionId": workload["configVersionId"]},
            {"If-Match": targets["items"][0]["etag"], "Idempotency-Key": "p606-resume-deploy-v2"},
            expect=202)
        deploy_v2_job = accepted["jobId"]
        job = self.wait_job(session, deploy_v2_job, JOB_TERMINAL, 300, "deploy v2")
        if job["status"] != "SUCCEEDED":
            raise SystemExit(f"deploy v2 ended as {job['status']} ({job['errorCode']})")
        service_resumed = utc_now()
        status, deployments, _ = session.call(
            "GET", f"/api/v1/projects/{workload['projectId']}/deployments?size=20", expect=200)
        v2 = next((item for item in deployments["items"] if item["jobId"] == deploy_v2_job), None)
        if v2 is None or v2["status"] != "SUCCEEDED" or not v2["release"] \
                or v2["release"]["version"] != "v2":
            raise SystemExit(f"deploy v2 did not publish release v2: {v2}")
        status, targets, _ = session.call("GET", f"/api/v1/projects/{workload['projectId']}/targets",
                                          expect=200)
        if targets["items"][0]["activeReleaseId"] != v2["releaseId"]:
            raise SystemExit("the active pointer did not move to release v2")

        # Rollback to v1: the restored artifact bytes and the restored secret versions are
        # re-verified by the real pipeline before anything is stopped.
        status, accepted, _ = session.call(
            "POST", f"/api/v1/targets/{workload['targetId']}/rollbacks",
            {"releaseId": workload["deployV1"]["releaseId"]},
            {"If-Match": targets["items"][0]["etag"], "Idempotency-Key": "p606-resume-rollback-v1"},
            expect=202)
        rollback_job = accepted["jobId"]
        job = self.wait_job(session, rollback_job, JOB_TERMINAL, 300, "rollback v1")
        if job["status"] != "SUCCEEDED":
            raise SystemExit(f"rollback v1 ended as {job['status']} ({job['errorCode']})")
        status, targets, _ = session.call("GET", f"/api/v1/projects/{workload['projectId']}/targets",
                                          expect=200)
        if targets["items"][0]["activeReleaseId"] != workload["deployV1"]["releaseId"]:
            raise SystemExit("the active pointer did not return to release v1")

        # One plain command job proves the runner executes normally after the restore.
        status, accepted, _ = session.call("POST", f"/api/v1/projects/{workload['projectId']}/commands", {
            "scriptId": workload["scripts"]["check"]["id"],
            "scriptVersionId": workload["scripts"]["check"]["versionId"],
            "configVersionId": None, "parameters": {},
        }, {"Idempotency-Key": "p606-resume-check"}, expect=202)
        check_job = accepted["jobId"]
        job = self.wait_job(session, check_job, JOB_TERMINAL, 180, "drill-check")
        if job["status"] != "SUCCEEDED" or job["exitCode"] != 0:
            raise SystemExit(f"the post-restore command ended as {job['status']} exit {job['exitCode']}")

        self.save_step("resume", {
            "deployV2": {"jobId": deploy_v2_job, "releaseId": v2["releaseId"], "status": "SUCCEEDED"},
            "rollbackV1": {"jobId": rollback_job, "releaseId": workload["deployV1"]["releaseId"],
                           "status": "SUCCEEDED"},
            "command": {"jobId": check_job, "status": "SUCCEEDED", "exitCode": 0},
            "serviceResumedUtc": service_resumed,
        })
        self.log("resume complete: v2 built and healthy, v1 rolled back, command job succeeded")

    def evidence(self):
        for name in ("preflight", "up", "workload", "backup", "disaster", "restore", "reconcile", "resume"):
            self.require(name)
        # Same reasoning as the other phases: evidence may run alone, and its leak scan needs
        # the generated credential values that a fresh process has not loaded yet.
        self.ensure_creds()
        preflight = self.load_step("preflight")
        up = self.load_step("up")
        workload = self.load_step("workload")
        backup = self.load_step("backup")
        disaster = self.load_step("disaster")
        restore = self.load_step("restore")
        reconcile = self.load_step("reconcile")
        resume = self.load_step("resume")
        rpo = rpo_rto({
            "backupPointUtc": backup["backupPointUtc"], "markerWrittenUtc": backup["markerWrittenUtc"],
            "disasterUtc": disaster["disasterUtc"], "apiServingUtc": restore["apiServingUtc"],
            "reconciledUtc": reconcile["reconciledUtc"], "serviceResumedUtc": resume["serviceResumedUtc"],
        })

        # Credential leak scan: every file of the backup set, plus the evidence document itself.
        set_dir = Path(backup["setDirectory"])
        leaks = []
        scanned_files = 0
        for path in sorted(set_dir.rglob("*")):
            if path.is_file():
                scanned_files += 1
                text = path.read_bytes().decode("latin-1")
                leaks += sorted(f"{path.relative_to(set_dir)}: {key}"
                                for key in credential_leaks(self.creds, text))

        checks = [
            {"id": "preflight-engine-images-ports", "result": "passed",
             "detail": {"engine": preflight["engine"], "dockerHost": preflight["dockerHost"],
                        "ports": preflight["portsFree"], "apiJar": preflight["apiJar"]}},
            {"id": "stack-up-migrated-and-registered", "result": "passed",
             "detail": {"migration": up["migration"]["action"], "runnerIdentity": up["runnerIdentity"],
                        "runnerRegistered": up["runnerRegistered"]}},
            {"id": "workload-deploy-v1-and-inflight-job", "result": "passed",
             "detail": {"deployV1": workload["deployV1"], "sleeperJobId": workload["sleeperJobId"],
                        "targetPort": workload["targetPort"]}},
            {"id": "backup-created-and-verified", "result": "passed",
             "detail": {"stamp": backup["stamp"], "dumpSha256": backup["dumpSha256"],
                        "dumpBytes": backup["dumpBytes"], "fileCounts": backup["fileCounts"],
                        "verifyStatus": backup["verifyStatus"]}},
            {"id": "backup-references-and-key-separation", "result": "passed",
             "detail": {"references": backup["references"], "keySeparation": backup["keySeparation"]}},
            {"id": "disaster-destroyed-stack-backup-intact", "result": "passed",
             "detail": {"containersRemoved": disaster["containersRemoved"],
                        "volumesRemoved": disaster["volumesRemoved"],
                        "backupSetIntact": disaster["backupSetIntact"]}},
            {"id": "restore-bytes-verified-per-kind", "result": "passed",
             "detail": restore["files"]},
            {"id": "restore-database-imported-schema-validated", "result": "passed",
             "detail": {"database": restore["database"], "migration": restore["migration"],
                        "runnerRowRestored": restore["runnerRowRestored"]}},
            {"id": "restore-marker-lost-proves-rpo", "result": "passed", "detail": restore["markerLoss"]},
            {"id": "fail-closed-missing-master-key", "result": "passed",
             "detail": restore["keylessReveal"]},
            {"id": "fail-closed-wrong-master-key", "result": "passed",
             "detail": {"reveal": restore["wrongKeyReveal"], "rollback": restore["wrongKeyRollback"]}},
            {"id": "restored-secret-revealed-with-escrowed-key", "result": "passed",
             "detail": restore["keyedReveal"]},
            {"id": "reconcile-froze-inflight-job", "result": "passed", "detail": reconcile["frozenJob"]},
            {"id": "reconcile-job-not-rerun-log-identical", "result": "passed",
             "detail": reconcile["logDigest"]},
            {"id": "resume-deploy-v2", "result": "passed", "detail": resume["deployV2"]},
            {"id": "resume-rollback-v1-restored-artifact-and-secrets", "result": "passed",
             "detail": resume["rollbackV1"]},
            {"id": "resume-command-succeeded", "result": "passed", "detail": resume["command"]},
        ]
        evidence = {
            "id": "P6-06-restore-drill",
            "generatedAtUtc": utc_now(),
            "scope": ("isolated Linux container stack (real API + Runner + MySQL 8.4): real deploy and task "
                      "execution, consistent backup, disaster, full restore, reconciliation and service "
                      "resumption, with measured RPO/RTO"),
            "environment": {
                "engine": preflight["engine"],
                "dockerHost": preflight["dockerHost"],
                "images": preflight["images"],
                "network": NETWORK,
                "containers": [MYSQL, API, RUNNER],
                "volumes": [STATE_VOLUME, PROJECTS_VOLUME],
                "database": DB_NAME,
                "databasePolicy": ("the isolated container carries the production schema name so "
                                   "deploy/sql/grants.sql.template applies verbatim; it is "
                                   "reachable only from the drill network (no host port)"),
                "transport": ("the engine shares no host directories, so the file sides bridge through a "
                              "host staging copy with docker cp; the database sides use "
                              "apphub-backup.py --dump-via/--restore-via docker:<container>"),
                "deltasFromDeployTemplates": [
                    "APPHUB_API_ADDRESS=0.0.0.0: the template binds 127.0.0.1 for the nginx upstream the drill does not run",
                    "no --spring.profiles.active=production: TLS terminates at nginx and the drill speaks plain HTTP; ddl-auto=validate stays on and migrations run only through SchemaMigrator",
                    "APPHUB_RUNNER_BASELINE_PATH includes /opt/java/openjdk/bin because the container JDK is not under /usr/bin",
                    "provisioning runs in two passes (database, accounts and the schema-level migrate grant, then the full grants template right after the first migration): deploy/bin/apphub-provision-db.sh applies the whole template in one shot, which MySQL refuses on an empty schema (table-level GRANT -> ERROR 1146); registered as a P6-03 gap",
                ],
            },
            "tools": {
                "apphub-backup.py": sha256_file(BACKUP_TOOL),
                "restore-drill.py": sha256_file(Path(__file__)),
            },
            "fixture": {
                "project": "Drill Service", "targetPort": TARGET_PORT, "healthPath": TARGET_HEALTH_PATH,
                "artifact": ARTIFACT_NAME, "releaseV1": workload["deployV1"]["releaseId"],
                "inFlightJob": workload["sleeperJobId"],
                "restoredSecretVersionId": workload["secretVersionId"],
            },
            "backup": {
                "stamp": backup["stamp"],
                "setDirectory": os.path.relpath(set_dir, ROOT),
                "dumpSha256": backup["dumpSha256"], "dumpBytes": backup["dumpBytes"],
                "fileCounts": backup["fileCounts"], "keySeparation": backup["keySeparation"],
                "references": backup["references"],
            },
            "rpoRto": rpo,
            "checks": checks,
            "credentialLeakScan": {"scannedFiles": scanned_files, "leaks": leaks, "clean": not leaks},
            "status": "passed" if all(check["result"] == "passed" for check in checks) and not leaks
                      else "failed",
            "notCovered": [
                "the production host itself (systemd units, OS least privilege, runner drop-ins): this drill runs containers on one engine",
                "off-host backup copies and object storage: the drill set stays on the same host",
                "nginx TLS termination and the production cookie policy (secure cookies need HTTPS)",
                "MySQL binlog point-in-time recovery: the dump is the only restore source here",
                "cleanup plans and legacy import surfaces: untouched by the drill",
            ],
        }
        text = json.dumps(evidence, ensure_ascii=False, indent=2) + "\n"
        leaks += sorted(f"restore-drill.json: {key}" for key in credential_leaks(self.creds, text))
        evidence["credentialLeakScan"]["leaks"] = sorted(set(leaks))
        evidence["credentialLeakScan"]["clean"] = not leaks
        if leaks:
            evidence["status"] = "failed"
        text = json.dumps(evidence, ensure_ascii=False, indent=2) + "\n"
        if credential_leaks(self.creds, text):
            raise SystemExit("a credential value leaks into the evidence document")
        self.evidence_path.parent.mkdir(parents=True, exist_ok=True)
        self.evidence_path.write_text(text)
        self.save_step("evidence", {
            "path": os.path.relpath(self.evidence_path, ROOT),
            "status": evidence["status"], "rpoRto": rpo,
            "credentialLeakScan": evidence["credentialLeakScan"],
        })
        self.log(f"evidence written to {self.evidence_path.relative_to(ROOT)} ({evidence['status']})")
        if evidence["status"] != "passed":
            raise SystemExit(f"the evidence records a failed drill: {self.evidence_path}")

    # ------------------------------------------------------------------ lifecycle

    def down(self):
        self.clean()
        self.log("drill stack removed; host state under .local/p606-drill and the evidence stay")

    def status(self):
        containers = self.docker("ps", "-a", "--filter", "name=apphub-p606", "--format",
                                 "{{.Names}} {{.Status}}", check=False).stdout.strip()
        volumes = self.docker("volume", "ls", "--filter", "name=apphub-p606", "--format",
                              "{{.Name}}", check=False).stdout.strip()
        steps = sorted(path.stem for path in self.steps_dir.glob("*.json"))
        print(f"containers:\n{containers or '(none)'}\nvolumes:\n{volumes or '(none)'}\nsteps: {steps}")

    def run(self):
        for phase in (self.up, self.workload, self.backup, self.disaster, self.restore, self.reconcile,
                      self.resume, self.evidence):
            phase()
        self.log("drill run complete")


def main(argv=None):
    parser = argparse.ArgumentParser(prog="restore-drill.py", description=__doc__.splitlines()[0])
    parser.add_argument("command", choices=("preflight", "up", "workload", "backup", "disaster", "restore",
                                            "reconcile", "resume", "evidence", "run", "down", "status"))
    args = parser.parse_args(argv)
    drill = Drill()
    {"preflight": drill.preflight, "up": drill.up, "workload": drill.workload,
     "backup": drill.backup, "disaster": drill.disaster, "restore": drill.restore,
     "reconcile": drill.reconcile, "resume": drill.resume, "evidence": drill.evidence,
     "run": drill.run, "down": drill.down, "status": drill.status}[args.command]()
    return 0


if __name__ == "__main__":
    sys.exit(main())
