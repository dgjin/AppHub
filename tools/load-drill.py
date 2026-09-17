#!/usr/bin/env python3
"""P6-07 isolated load drill: queue latency at the confirmed budget, then boundary+1.

The drill runs a real apphub deployment - API and Runner as host processes, MySQL 8.4 in an
isolated container published on a throwaway loopback port - provisions the schema with the
production SchemaMigrator entry point and the production grants template, seeds real users,
memberships, a project row and one approved COMMAND script through the real /api/v1 API, and
then submits real jobs through the frozen submission endpoint:

  phase 'confirmed-budget'  5 concurrent users x 2 jobs (the confirmed P6-07 budget)
  phase 'boundary-plus-one' 6 concurrent users x 2 jobs (one user past the confirmed budget)

Queue latency is the database-clock delta from execution_jobs.created_at to started_at for
each submitted job; p50/p95/max use the nearest-rank method and the phase-1 gate is the
confirmed p95 <= 60 s. The boundary+1 phase asserts function only (all jobs succeed, zero
errors); its latency record carries no budget assertion. Results land in
docs/evidence/P6/load-results.json (the register is docs/evidence/P6/nfr-budgets.json).

Login discipline: the API rate-limits POST /api/v1/auth/login to 10 attempts per 60 s window
per peer address (LoginRateLimiter), counting successful attempts too. The drill therefore
logs in every identity exactly once - admin plus the six load users - and both phases reuse
those sessions, so the drill's own traffic never trips the product guard it must respect.

Ownership boundaries:
  - the development stack (127.0.0.1:33306 MySQL, :8081 API), the legacy service (:3000)
    and the shared MySQL (:3306) are never contacted; the drill publishes its own container
    on 127.0.0.1:33310 and binds its API to 127.0.0.1:8087;
  - credentials are throwaway and only ever written to the 0600 creds.env; the evidence
    assembly refuses to write if any credential value appears in the JSON;
  - migrations run through dev.apphub.core.SchemaMigrator (the production entry point),
    Flyway stays off in the API, and the runner keeps its raw-JDBC configuration.

Subcommands (resumable: step JSON under .local/p607-load/steps):
  preflight  fail closed unless the engine, the mysql:8.4 image and the ports are ready
  up         clean slate: container, bootstrap accounts/grants, SchemaMigrator migrate,
             full grants, API process, runner registration row, Runner process
  load       seed through the real API, run phase 1, probe the API, run the boundary phase
  evidence   assemble docs/evidence/P6/load-results.json with checks and the leak scan
  run        preflight -> up -> load -> evidence; the stack is stopped afterwards unless a
             check failed (a failed run keeps the stack up so it can be inspected)
  down       stop the API/Runner processes and remove the MySQL container (logs stay)
  status     print container and process state

Environment knobs:
  APPHUB_P607_STATE_DIR   host state root (default .local/p607-load)
  APPHUB_P607_API_PORT    loopback API port (default 8087)
  APPHUB_P607_MYSQL_PORT  loopback MySQL port (default 33310)
  APPHUB_P607_SKIP_BUILD  reuse the existing jars instead of running mvnw package
  JAVA_HOME               honoured for mvnw and both processes (falls back to .tools/java21)
"""

import argparse
import base64
import hashlib
import json
import math
import os
import platform
import secrets
import shutil
import signal
import socket
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timezone
from http.cookiejar import CookieJar
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

MYSQL_IMAGE = "mysql:8.4"
MYSQL_CONTAINER = "apphub-p607-mysql"
# The schema keeps the production name: the provisioning path bakes "apphub" into every
# GRANT of grants.sql.template, and this container is a throwaway on its own loopback port.
DB_NAME = "apphub"
DB_ACCOUNTS = ("apphub_migrate", "apphub_api", "apphub_runner")
RUNNER_IDENTITY = "p607-load-runner-1"
PROJECT_NAME = "Load Service"
PROJECT_RELATIVE = "load-service"
SCRIPT_NAME = "p607-load-sleep"
JOB_SECONDS = 2
JOB_TERMINAL = ("SUCCEEDED", "FAILED", "CANCELLED", "TIMED_OUT", "UNKNOWN")
BUDGET_P95_MILLIS = 60_000
PHASE_ONE = {"step": "phase1", "name": "confirmed-budget", "users": 5, "jobsPerUser": 2}
PHASE_TWO = {"step": "phase2", "name": "boundary-plus-one", "users": 6, "jobsPerUser": 2}
MAX_USERS = max(PHASE_ONE["users"], PHASE_TWO["users"])
LOAD_USERNAMES = tuple(f"p607-load-u{index}" for index in range(1, MAX_USERS + 1))

CRED_KEYS = ("MYSQL_ROOT_PASSWORD", "APPHUB_MIGRATE_DB_PASSWORD", "APPHUB_DB_PASSWORD",
             "APPHUB_RUNNER_DB_PASSWORD", "APPHUB_BOOTSTRAP_ADMIN_PASSWORD",
             "APPHUB_SECRET_MASTER_KEY", "APPHUB_LOG_CURSOR_KEY", "LOAD_USER_PASSWORD")

GRANTS_TEMPLATE = ROOT / "deploy/sql/grants.sql.template"
REGISTRATION_TEMPLATE = ROOT / "deploy/sql/runner-registration.sql.template"


def utc_now():
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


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


def percentile(samples, fraction):
    """Nearest-rank percentile: rank = ceil(fraction * n), so n=10 already reports p95=max."""
    ordered = sorted(samples)
    rank = max(1, math.ceil(fraction * len(ordered)))
    return ordered[rank - 1]


def generate_creds():
    """Throwaway credentials for one drill; only ever written to the 0600 creds.env."""
    return {
        "MYSQL_ROOT_PASSWORD": secrets.token_hex(24),
        "APPHUB_MIGRATE_DB_PASSWORD": secrets.token_hex(24),
        "APPHUB_DB_PASSWORD": secrets.token_hex(24),
        "APPHUB_RUNNER_DB_PASSWORD": secrets.token_hex(24),
        "APPHUB_BOOTSTRAP_ADMIN_PASSWORD": secrets.token_hex(12),
        "APPHUB_SECRET_MASTER_KEY": base64.b64encode(secrets.token_bytes(32)).decode(),
        "APPHUB_LOG_CURSOR_KEY": base64.b64encode(secrets.token_bytes(32)).decode(),
        "LOAD_USER_PASSWORD": secrets.token_hex(12),
    }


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


def credential_leaks(creds, text):
    """Names of credential values found verbatim in text; empty means the scan is clean."""
    return [key for key in CRED_KEYS if creds.get(key) and creds[key] in text]


def port_is_free(port):
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        probe.settimeout(0.5)
        return probe.connect_ex(("127.0.0.1", port)) != 0


class ApiSession:
    """Small cookie-jar client for the real /api/v1 contract (mirrors ci-e2e-seed.py).

    One session per user, used from a single thread only; concurrent users get their own.
    """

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
            headers={"Content-Type": "application/x-www-form-urlencoded", **token})
        try:
            with self.opener.open(request) as response:
                if response.status != 200:
                    raise SystemExit(f"login {username}: {response.status}")
        except urllib.error.HTTPError as error:
            raise SystemExit(f"login {username}: {error.code}")


class Drill:
    def __init__(self):
        self.state = Path(os.environ.get("APPHUB_P607_STATE_DIR", ".local/p607-load"))
        if not self.state.is_absolute():
            self.state = ROOT / self.state
        self.steps_dir = self.state / "steps"
        self.workspace = self.state / "workspace"
        self.shared_state = self.state / "state"
        self.creds_path = self.state / "creds.env"
        self.log_path = self.state / "drill.log"
        self.evidence_path = ROOT / "docs/evidence/P6/load-results.json"
        self.api_port = int(os.environ.get("APPHUB_P607_API_PORT", "8087"))
        self.mysql_port = int(os.environ.get("APPHUB_P607_MYSQL_PORT", "33310"))
        self.state.mkdir(parents=True, exist_ok=True)
        self.steps_dir.mkdir(parents=True, exist_ok=True)
        self.creds = read_creds(self.creds_path) if self.creds_path.is_file() else {}
        self.engine = None
        self.api_jar = None
        self.runner_jar = None

    # ------------------------------------------------------------------ plumbing

    def log(self, message):
        line = f"[{utc_now()}] {message}"
        print(line, flush=True)
        with open(self.log_path, "a", encoding="utf-8") as sink:
            sink.write(line + "\n")

    def environment(self):
        environment = dict(os.environ)
        java_home = environment.get("JAVA_HOME") or str(ROOT / ".tools/java21")
        if (Path(java_home) / "bin" / "java").is_file():
            environment["JAVA_HOME"] = java_home
            environment["PATH"] = str(Path(java_home) / "bin") + os.pathsep + environment.get("PATH", "")
        return environment

    def java_binary(self):
        environment = self.environment()
        java_home = environment.get("JAVA_HOME")
        if java_home and (Path(java_home) / "bin" / "java").is_file():
            return str(Path(java_home) / "bin" / "java")
        found = shutil.which("java")
        if not found:
            raise SystemExit("no java found: set JAVA_HOME or place a JDK under .tools/java21")
        return found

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
        argv = ["exec", "-i", "-e", "MYSQL_PWD", MYSQL_CONTAINER, "mysql", "-u", user,
                "--batch", "--skip-column-names", "--default-character-set=utf8mb4"]
        if database:
            argv += ["-D", database]
        argv += ["-e", statement]
        result = self.docker(*argv, check=check, env_extra={"MYSQL_PWD": password})
        return result.stdout.strip()

    def sql_scalar(self, statement, database=DB_NAME):
        lines = [line for line in self.sql(statement, database=database).splitlines() if line.strip() != ""]
        return lines[0] if lines else ""

    # ------------------------------------------------------------------ step store

    def save_step(self, name, payload):
        path = self.steps_dir / f"{name}.json"
        payload["stepCompletedUtc"] = utc_now()
        path.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n")
        self.log(f"step '{name}' recorded -> {path.relative_to(ROOT)}")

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
        raise SystemExit(f"{label} did not answer {url} within {timeout_seconds}s "
                         f"(last error: {last_error})\n{self.tail(self.state / 'api.log')}")

    def wait_mysql(self, timeout_seconds=240):
        deadline = time.monotonic() + timeout_seconds
        while time.monotonic() < deadline:
            state = self.docker("inspect", "-f", "{{.State.Running}}", MYSQL_CONTAINER, check=False)
            if state.stdout.strip() != "true":
                logs = self.docker("logs", "--tail", "40", MYSQL_CONTAINER, check=False)
                raise SystemExit("MySQL container exited before becoming ready:\n"
                                 + logs.stdout + logs.stderr)
            ping = self.docker("exec", "-e", "MYSQL_PWD", MYSQL_CONTAINER, "mysqladmin", "ping", "--silent",
                               check=False, env_extra={"MYSQL_PWD": self.creds["MYSQL_ROOT_PASSWORD"]})
            if ping.returncode == 0:
                return
            time.sleep(2)
        raise SystemExit("MySQL container did not become ready within the deadline")

    def wait_log(self, path, needle, process, label, timeout_seconds):
        deadline = time.monotonic() + timeout_seconds
        while time.monotonic() < deadline:
            if path.is_file() and needle in path.read_text(errors="replace"):
                return
            if process.poll() is not None:
                raise SystemExit(f"{label} exited ({process.returncode}) before logging {needle!r}:\n"
                                 + self.tail(path))
            time.sleep(1)
        raise SystemExit(f"{label} never logged {needle!r} within {timeout_seconds}s:\n" + self.tail(path))

    def job_rows(self, ids):
        id_list = ",".join(str(int(job_id)) for job_id in ids)
        output = self.sql(
            "SELECT id, status, TIMESTAMPDIFF(MICROSECOND, created_at, started_at), "
            "TIMESTAMPDIFF(MICROSECOND, started_at, finished_at) FROM execution_jobs "
            f"WHERE id IN ({id_list}) ORDER BY id", database=DB_NAME)
        rows = []
        for line in output.splitlines():
            if not line.strip():
                continue
            fields = line.split("\t")
            rows.append({"id": fields[0], "status": fields[1],
                         "queueMicroseconds": fields[2], "executionMicroseconds": fields[3]})
        return rows

    def wait_jobs(self, ids, label, timeout_seconds=600):
        deadline = time.monotonic() + timeout_seconds
        last = []
        while time.monotonic() < deadline:
            last = self.job_rows(ids)
            if len(last) == len(ids) and all(row["status"] in JOB_TERMINAL for row in last):
                return last
            time.sleep(2)
        counts = {}
        for row in last:
            counts[row["status"]] = counts.get(row["status"], 0) + 1
        raise SystemExit(f"{label}: jobs did not reach a terminal state within {timeout_seconds}s: {counts}")

    @staticmethod
    def tail(path, lines=25):
        if not Path(path).is_file():
            return "(no log)"
        return "\n".join(Path(path).read_text(errors="replace").splitlines()[-lines:])

    # ------------------------------------------------------------------ stack

    def preflight(self):
        try:
            probe = self.docker("info", "--format",
                                "{{.Name}} | OSType {{.OSType}} | server {{.ServerVersion}}")
        except (subprocess.CalledProcessError, FileNotFoundError, subprocess.TimeoutExpired) as error:
            detail = (getattr(error, "stderr", "") or str(error)).strip()
            raise SystemExit(
                "Docker preflight failed: no reachable Docker engine.\n"
                "The load drill needs a real engine for its MySQL container and fails closed "
                "instead of measuring anything else.\n"
                f"DOCKER_HOST={os.environ.get('DOCKER_HOST', '(default)')}\n"
                f"detail: {detail[:400]}")
        if probe.returncode != 0:
            raise SystemExit(f"docker info failed: {(probe.stderr or probe.stdout).strip()[:400]}")
        self.engine = probe.stdout.strip()
        image = self.docker("image", "inspect", MYSQL_IMAGE, "--format", "{{.Id}}", check=False)
        if image.returncode != 0:
            raise SystemExit(f"image {MYSQL_IMAGE} is not available locally; pull it before the drill")
        if not port_is_free(self.mysql_port):
            raise SystemExit(f"loopback port {self.mysql_port} is already in use; "
                             "the drill never shares a port with another stack")
        if not port_is_free(self.api_port):
            raise SystemExit(f"loopback port {self.api_port} is already in use; "
                             "run 'down' if a previous drill was left behind")
        self.log(f"preflight ok: {self.engine}; {MYSQL_IMAGE} present; "
                 f"ports {self.mysql_port} and {self.api_port} free")

    def clean(self):
        self.docker("rm", "-f", MYSQL_CONTAINER, check=False)

    def mysql_up(self):
        self.docker("rm", "-f", MYSQL_CONTAINER, check=False)
        # V5 trigger DDL needs log_bin_trust_function_creators=1 under the mysql:8.4 default
        # binary logging, exactly as the CI stack and Testcontainers do. The only published
        # port is this drill's own loopback port.
        self.docker("run", "-d", "--name", MYSQL_CONTAINER,
                    "-p", f"127.0.0.1:{self.mysql_port}:3306",
                    "-e", "MYSQL_ROOT_PASSWORD", MYSQL_IMAGE,
                    "--log-bin-trust-function-creators=1",
                    env_extra={"MYSQL_ROOT_PASSWORD": self.creds["MYSQL_ROOT_PASSWORD"]})
        self.wait_mysql()

    def apply_accounts(self, scope="full"):
        sql_text = render_accounts_sql(self.creds, GRANTS_TEMPLATE.read_text(), DB_NAME, scope=scope)
        self.docker("exec", "-i", "-e", "MYSQL_PWD", MYSQL_CONTAINER, "mysql", "-uroot", "--batch",
                    input_text=sql_text, env_extra={"MYSQL_PWD": self.creds["MYSQL_ROOT_PASSWORD"]})
        accounts = self.sql_scalar("SELECT COUNT(*) FROM mysql.user WHERE user LIKE 'apphub%';",
                                   database="mysql")
        self.log(f"accounts present ({accounts}); {scope} grants applied")

    def register_runner(self):
        sql_text = REGISTRATION_TEMPLATE.read_text().replace("__RUNNER_IDENTITY__", RUNNER_IDENTITY)
        if "__RUNNER_IDENTITY__" in sql_text:
            raise SystemExit("the registration template still contains its placeholder")
        self.docker("exec", "-i", "-e", "MYSQL_PWD", MYSQL_CONTAINER, "mysql", "-uroot", "--batch",
                    "-D", DB_NAME, input_text=sql_text,
                    env_extra={"MYSQL_PWD": self.creds["MYSQL_ROOT_PASSWORD"]})
        registered = self.sql_scalar(
            f"SELECT COUNT(*) FROM runner_instances WHERE identity_key = '{RUNNER_IDENTITY}';")
        if registered != "1":
            raise SystemExit(f"runner registration row missing after the template applied ({registered})")
        return True

    def build_jars(self):
        api_jars = sorted((ROOT / "backend/apphub-api/target").glob("apphub-api-*.jar"),
                          key=lambda path: path.stat().st_mtime)
        runner_jars = sorted((ROOT / "backend/apphub-runner/target").glob("apphub-runner-*.jar"),
                             key=lambda path: path.stat().st_mtime)
        if os.environ.get("APPHUB_P607_SKIP_BUILD") != "1":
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

    def migrate(self):
        environment = self.environment()
        environment.update({
            "APPHUB_MIGRATION_DB_URL": f"jdbc:mysql://127.0.0.1:{self.mysql_port}/{DB_NAME}"
                                       "?connectionTimeZone=UTC",
            "APPHUB_MIGRATION_DB_USERNAME": "apphub_migrate",
            "APPHUB_MIGRATION_DB_PASSWORD": self.creds["APPHUB_MIGRATE_DB_PASSWORD"],
        })
        result = subprocess.run(
            [self.java_binary(), "-Dloader.main=dev.apphub.core.SchemaMigrator",
             "-cp", str(self.api_jar), "org.springframework.boot.loader.launch.PropertiesLauncher",
             "migrate"],
            cwd=ROOT, capture_output=True, text=True, env=environment, timeout=600)
        combined = ((result.stdout or "") + (result.stderr or "")).strip()
        if result.returncode != 0:
            raise SystemExit(f"SchemaMigrator migrate exited {result.returncode}:\n{combined[-800:]}")
        return {"action": "migrate", "exitCode": result.returncode,
                "outputTail": combined.splitlines()[-5:]}

    def prepare_directories(self):
        for relative in ("secrets", "configs", "logs", "artifacts", "imports", "backups"):
            (self.shared_state / relative).mkdir(parents=True, exist_ok=True)
        (self.workspace / PROJECT_RELATIVE).mkdir(parents=True, exist_ok=True)

    def api_environment(self):
        return {
            "APPHUB_DB_URL": f"jdbc:mysql://127.0.0.1:{self.mysql_port}/{DB_NAME}?connectionTimeZone=UTC",
            "APPHUB_DB_USERNAME": "apphub_api",
            "APPHUB_DB_PASSWORD": self.creds["APPHUB_DB_PASSWORD"],
            "APPHUB_FLYWAY_ENABLED": "false",
            "APPHUB_API_ADDRESS": "127.0.0.1",
            "APPHUB_API_PORT": str(self.api_port),
            "APPHUB_ALLOWED_ROOT_BASES": str(self.workspace),
            "APPHUB_IMPORT_PACKAGE_DIRECTORY": str(self.shared_state / "imports"),
            "APPHUB_IMPORT_MAX_RECORDS": "5000",
            "APPHUB_SECRET_STORE_DIRECTORY": str(self.shared_state / "secrets"),
            "APPHUB_CONFIG_STORE_DIRECTORY": str(self.shared_state / "configs"),
            "APPHUB_LOG_DIRECTORY": str(self.shared_state / "logs"),
            "APPHUB_LOG_CURSOR_KEY": self.creds["APPHUB_LOG_CURSOR_KEY"],
            "APPHUB_BOOTSTRAP_ADMIN_USERNAME": "admin",
            "APPHUB_BOOTSTRAP_ADMIN_PASSWORD": self.creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"],
            "APPHUB_SECRET_MASTER_KEY": self.creds["APPHUB_SECRET_MASTER_KEY"],
            "APPHUB_SECURITY_METRICS_ALLOW": "127.0.0.1",
            "APPHUB_OPS_STALENESS_SECONDS": "60",
            "APPHUB_OPS_REFRESH_SECONDS": "5",
            "APPHUB_OPS_REFRESH_WAIT_SECONDS": "5",
            "APPHUB_OPS_DISK_PATHS": str(self.state),
            "APPHUB_OPS_BACKUP_DIRECTORY": str(self.shared_state / "backups"),
        }

    def runner_environment(self):
        return {
            "APPHUB_DB_URL": f"jdbc:mysql://127.0.0.1:{self.mysql_port}/{DB_NAME}"
                             "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true",
            "APPHUB_RUNNER_DB_USERNAME": "apphub_runner",
            "APPHUB_RUNNER_DB_PASSWORD": self.creds["APPHUB_RUNNER_DB_PASSWORD"],
            "APPHUB_RUNNER_IDENTITY": RUNNER_IDENTITY,
            "APPHUB_RUNNER_LEASE_TTL_SECONDS": "30",
            "APPHUB_RUNNER_MAX_JOBS_PER_PASS": "4",
            "APPHUB_RUNNER_BASELINE_PATH": "/usr/bin:/bin",
            "APPHUB_RUNNER_DRIVE_LOOP": "true",
            "APPHUB_RUNNER_IDLE_INTERVAL_SECONDS": "2",
            "APPHUB_RUNNER_HEARTBEAT_INTERVAL_SECONDS": "10",
            "APPHUB_RUNNER_ALLOWED_ENV": "",
            "APPHUB_RUNNER_LOG_DIRECTORY": str(self.shared_state / "logs"),
            "APPHUB_RUNNER_ARTIFACT_DIRECTORY": str(self.shared_state / "artifacts"),
            "APPHUB_RUNNER_LOG_MAX_BYTES": "52428800",
            "APPHUB_RUNNER_ARTIFACT_QUOTA_BYTES": "5368709120",
        }

    def start_process(self, name, jar, environment):
        log_path = self.state / f"{name}.log"
        with open(log_path, "w") as sink:
            process = subprocess.Popen(
                [self.java_binary(), "-jar", str(jar)], cwd=ROOT, env={**self.environment(), **environment},
                stdout=sink, stderr=subprocess.STDOUT, start_new_session=True)
        (self.state / f"{name}.pid").write_text(f"{process.pid}\n")
        return process, log_path

    def start_api(self):
        process, log_path = self.start_process("api", self.api_jar, self.api_environment())
        self.wait_http(f"http://127.0.0.1:{self.api_port}/api/v1/auth/csrf", "apphub-api", 180)
        if process.poll() is not None:
            raise SystemExit(f"apphub-api exited ({process.returncode}) right after answering:\n"
                             + self.tail(log_path))
        self.log(f"apphub-api ready on 127.0.0.1:{self.api_port} (pid {process.pid})")

    def start_runner(self):
        process, log_path = self.start_process("runner", self.runner_jar, self.runner_environment())
        self.wait_log(log_path, "drive loop started", process, "apphub-runner", 120)
        self.log(f"apphub-runner drive loop started (pid {process.pid}, identity {RUNNER_IDENTITY})")

    def stop_process(self, name):
        pid_file = self.state / f"{name}.pid"
        if not pid_file.is_file():
            return
        pid = int(pid_file.read_text().strip())
        try:
            os.killpg(pid, signal.SIGTERM)
        except ProcessLookupError:
            pid_file.unlink(missing_ok=True)
            return
        # macOS answers killpg(pid, 0) with EPERM - not ESRCH - once every member of a group
        # is an unreaped zombie: the signal cannot be delivered, which is exactly the state
        # SIGTERM leaves behind here. Treating EPERM as "still running" made the drill crash
        # in its own teardown, so it counts as stopped.
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            try:
                os.killpg(pid, 0)
            except (ProcessLookupError, PermissionError):
                break
            time.sleep(0.5)
        else:
            try:
                os.killpg(pid, signal.SIGKILL)
            except (ProcessLookupError, PermissionError):
                pass
        pid_file.unlink(missing_ok=True)
        self.log(f"stopped {name} (pid {pid})")

    def down(self):
        self.stop_process("runner")
        self.stop_process("api")
        self.docker("rm", "-f", MYSQL_CONTAINER, check=False)
        self.log(f"container removed; logs and steps stay under {self.state.relative_to(ROOT)}")

    # ------------------------------------------------------------------ phases

    def up(self):
        self.preflight()
        self.clean()
        if not self.creds_path.is_file():
            write_creds(self.creds_path, generate_creds())
            self.log(f"generated throwaway credentials at {self.creds_path.relative_to(ROOT)} (mode 600)")
        self.creds = read_creds(self.creds_path)
        self.api_jar, self.runner_jar = self.build_jars()
        self.prepare_directories()
        self.mysql_up()
        self.apply_accounts(scope="bootstrap")
        migration = self.migrate()
        self.apply_accounts(scope="full")
        self.start_api()
        registered = self.register_runner()
        self.start_runner()
        java = subprocess.run([self.java_binary(), "-version"], capture_output=True, text=True)
        java_line = (java.stderr or java.stdout).splitlines()[0] if (java.stderr or java.stdout) else "unknown"
        self.save_step("up", {
            "engine": self.engine,
            "mysqlImage": MYSQL_IMAGE,
            "mysqlContainer": MYSQL_CONTAINER,
            "mysqlPublished": f"127.0.0.1:{self.mysql_port}->3306",
            "apiPort": self.api_port,
            "dbName": DB_NAME,
            "workspace": str(self.workspace),
            "database": {
                "provisioning": "deploy/sql/grants.sql.template (bootstrap scope, then full scope)",
                "migration": migration,
                "flywayInApi": "disabled (APPHUB_FLYWAY_ENABLED=false)",
            },
            "apiJar": {"file": self.api_jar.name, "sha256": sha256_file(self.api_jar)},
            "runnerJar": {"file": self.runner_jar.name, "sha256": sha256_file(self.runner_jar)},
            "runner": {"identity": RUNNER_IDENTITY, "registered": registered, "driveLoopStarted": True,
                       "maxJobsPerPass": 4, "idleIntervalSeconds": 2, "leaseTtlSeconds": 30,
                       "baselinePath": "/usr/bin:/bin"},
            "java": java_line,
            "host": platform.platform(),
        })

    def seed(self):
        origin = f"http://127.0.0.1:{self.api_port}"
        admin = ApiSession(origin)
        admin.login("admin", self.creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"])
        _, me, _ = admin.call("GET", "/api/v1/auth/me", expect=200)
        self.log(f"admin session: {me['username']} / {me['globalRole']}")

        _, roots, _ = admin.call("GET", "/api/v1/roots?page=0&size=50", expect=200)
        root = next((item for item in roots["items"] if item["canonicalPath"] == str(self.workspace)), None)
        if root is None:
            _, root, _ = admin.call("POST", "/api/v1/roots",
                                    {"name": "P6-07 load workspace", "path": str(self.workspace)},
                                    expect=201)
        self.log(f"root #{root['id']} -> {root['canonicalPath']}")

        # The project row is the one fixture the API cannot create (projects arrive from
        # imports/scans; the scan executor is out of scope). The shape mirrors
        # MemberAndAuditHttpIntegrationTest.prepareProject and tools/ci-e2e-seed.py exactly.
        self.sql(
            "INSERT INTO projects (root_id, name, relative_path, path_hash, ecosystem, framework, "
            f"description, scan_status) SELECT {int(root['id'])}, '{PROJECT_NAME}', '{PROJECT_RELATIVE}', "
            f"SHA2('{PROJECT_RELATIVE}', 256), 'NODE', 'Vite', 'P6-07 load drill fixture', 'SUCCEEDED' "
            f"WHERE NOT EXISTS (SELECT 1 FROM projects WHERE root_id = {int(root['id'])} "
            f"AND path_hash = SHA2('{PROJECT_RELATIVE}', 256))", database=DB_NAME)
        _, projects, _ = admin.call("GET", "/api/v1/projects?size=50&sort=name&direction=asc", expect=200)
        project = next((item for item in projects["items"] if item["name"] == PROJECT_NAME), None)
        if project is None:
            raise SystemExit(f"seeded project is not visible: "
                             f"{sorted(item['name'] for item in projects['items'])}")
        project_id = project["id"]

        _, users_view, _ = admin.call("GET", "/api/v1/admin/users?size=100", expect=200)
        by_username = {user["username"]: user for user in users_view["items"]}
        missing = [username for username in LOAD_USERNAMES if username not in by_username]
        for username in missing:
            admin.call("POST", "/api/v1/admin/users",
                       {"username": username, "password": self.creds["LOAD_USER_PASSWORD"],
                        "displayName": username, "globalRole": "USER"}, expect=201)
        if missing:
            _, users_view, _ = admin.call("GET", "/api/v1/admin/users?size=100", expect=200)
            by_username = {user["username"]: user for user in users_view["items"]}
        self.log(f"load users present: {len(LOAD_USERNAMES)}"
                 + (f" (created {len(missing)})" if missing else ""))

        # OPERATOR already implies RUN; no extra capabilities are granted to a load user.
        for username in LOAD_USERNAMES:
            user_id = by_username[username]["id"]
            _, members, _ = admin.call("GET", f"/api/v1/projects/{project_id}/members", expect=200)
            if any(member["userId"] == user_id for member in members["items"]):
                continue
            _, _, project_etag = admin.call("GET", f"/api/v1/projects/{project_id}", expect=200)
            admin.call("PUT", f"/api/v1/projects/{project_id}/members",
                       {"userId": user_id, "projectRole": "OPERATOR", "capabilities": []},
                       {"If-Match": project_etag}, expect=200)

        _, scripts, _ = admin.call("GET", f"/api/v1/projects/{project_id}/scripts?page=0&size=100",
                                   expect=200)
        script = next((item for item in scripts["items"] if item["name"] == SCRIPT_NAME), None)
        if script is None:
            _, script, _ = admin.call("POST", f"/api/v1/projects/{project_id}/scripts", {
                "name": SCRIPT_NAME,
                "displayName": "P6-07 load drill sleeper",
                "definition": {
                    "executable": "sleep",
                    "argsTemplate": ["{seconds}"],
                    "parameterSchema": {
                        "type": "object",
                        "properties": {"seconds": {"type": "integer"},
                                       "runTag": {"type": "string", "maxLength": 64}},
                        "required": ["seconds"],
                        "additionalProperties": False,
                    },
                    "cwdRelativePath": ".",
                    "kind": "COMMAND",
                    "sensitiveCategory": "GENERAL",
                    "timeoutSeconds": 120,
                },
            }, expect=201)
        self.log(f"project #{project_id}; script #{script['id']} (sleep {JOB_SECONDS}s)")
        return {"projectId": project_id, "scriptId": script["id"],
                "scriptVersionId": script.get("currentVersionId"), "rootId": root["id"]}, admin

    def login_users(self):
        """Every load identity logs in exactly once; both phases reuse these sessions.

        The login rate limiter counts successful attempts inside its 60 s window, so a drill
        that logged in per phase would trip the product's own guard (10 attempts per peer).
        """
        origin = f"http://127.0.0.1:{self.api_port}"
        sessions = {}
        for username in LOAD_USERNAMES:
            session = ApiSession(origin)
            session.login(username, self.creds["LOAD_USER_PASSWORD"])
            sessions[username] = session
        self.log(f"{len(sessions)} load-user sessions established (one login each; "
                 "the phases reuse them)")
        return sessions

    def phase(self, spec, project_id, script_id, sessions):
        users = LOAD_USERNAMES[: spec["users"]]
        results = {}
        failures = []
        lock = threading.Lock()
        barrier = threading.Barrier(len(users))

        def worker(username):
            try:
                session = sessions[username]
                barrier.wait(timeout=90)
                job_ids = []
                for index in range(spec["jobsPerUser"]):
                    key = f"p607-{spec['name']}-{username}-{index + 1}"
                    _, accepted, _ = session.call(
                        "POST", f"/api/v1/projects/{project_id}/commands",
                        {"scriptId": str(script_id),
                         "parameters": {"seconds": JOB_SECONDS, "runTag": spec["name"]}},
                        {"Idempotency-Key": key}, expect=202)
                    job_ids.append(accepted["jobId"])
                with lock:
                    results[username] = job_ids
            except BaseException as error:  # noqa: BLE001 - one failing user must not hide the rest
                with lock:
                    failures.append(f"{username}: {type(error).__name__}: {error}")

        submit_start = utc_now()
        started_monotonic = time.monotonic()
        threads = [threading.Thread(target=worker, args=(username,), name=f"load-{username}")
                   for username in users]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join()
        submit_end = utc_now()
        if failures:
            raise SystemExit(f"{spec['name']}: submissions failed: {failures}")

        owned = {job_id: username for username in users for job_id in results[username]}
        rows = self.wait_jobs(list(owned), spec["name"])
        drain_end = utc_now()
        for row in rows:
            queue = row.pop("queueMicroseconds")
            execution = row.pop("executionMicroseconds")
            row["user"] = owned[row["id"]]
            row["queueLatencyMillis"] = None if queue in ("", "NULL") else round(int(queue) / 1000)
            row["executionMillis"] = None if execution in ("", "NULL") else round(int(execution) / 1000)
        status_counts = {}
        for row in rows:
            status_counts[row["status"]] = status_counts.get(row["status"], 0) + 1
        latencies = [row["queueLatencyMillis"] for row in rows if row["queueLatencyMillis"] is not None]
        if len(latencies) != len(rows):
            raise SystemExit(f"{spec['name']}: some jobs never started; a queue latency cannot be claimed")
        stats = {
            "samples": len(latencies),
            "p50Millis": percentile(latencies, 0.50),
            "p95Millis": percentile(latencies, 0.95),
            "maxMillis": max(latencies),
            "method": "nearest-rank over execution_jobs.created_at -> started_at (database clock)",
        }
        all_succeeded = status_counts == {"SUCCEEDED": len(rows)}
        if spec is PHASE_ONE:
            gate = {"criterion": "queue latency p95 <= 60 s (confirmed P6-07 budget)",
                    "budgetP95Millis": BUDGET_P95_MILLIS,
                    "measuredP95Millis": stats["p95Millis"],
                    "verdict": "pass" if stats["p95Millis"] <= BUDGET_P95_MILLIS else "fail"}
        else:
            gate = {"criterion": "all jobs SUCCEEDED with zero errors (boundary+1 functional gate)",
                    "verdict": "pass" if all_succeeded else "fail"}
        self.log(f"{spec['name']}: {status_counts} over {len(rows)} jobs; "
                 f"queue p50 {stats['p50Millis']}ms / p95 {stats['p95Millis']}ms / "
                 f"max {stats['maxMillis']}ms; gate {gate['verdict']}")
        return {
            "name": spec["name"], "users": list(users), "jobsPerUser": spec["jobsPerUser"],
            "jobSeconds": JOB_SECONDS,
            "jobs": rows,
            "statusCounts": status_counts,
            "allSucceeded": all_succeeded,
            "queueLatencyMillis": stats,
            "wallClockUtc": {"submitStartUtc": submit_start, "submitEndUtc": submit_end,
                             "drainEndUtc": drain_end},
            "submissionSeconds": seconds_between(submit_start, submit_end),
            "drainSeconds": int(time.monotonic() - started_monotonic),
            "gate": gate,
        }

    def probe_api(self, admin, phase1):
        job_id = phase1["jobs"][0]["id"]
        _, view, _ = admin.call("GET", f"/api/v1/jobs/{job_id}", expect=200)
        logs_status, logs_payload, _ = admin.call("GET", f"/api/v1/jobs/{job_id}/logs")
        if logs_status != 200:
            raise SystemExit(f"GET /api/v1/jobs/{job_id}/logs -> {logs_status} under load")
        items = logs_payload.get("items", []) if isinstance(logs_payload, dict) else []
        return {"jobId": job_id, "jobStatus": view["status"], "logEndpointStatus": logs_status,
                "logCursorItems": len(items)}

    def load(self):
        self.require("up")
        seed, admin = self.seed()
        sessions = self.login_users()
        phase1 = self.phase(PHASE_ONE, seed["projectId"], seed["scriptId"], sessions)
        phase1["apiProbe"] = self.probe_api(admin, phase1)
        self.save_step("phase1", phase1)
        phase2 = self.phase(PHASE_TWO, seed["projectId"], seed["scriptId"], sessions)
        self.save_step("phase2", phase2)

    # ------------------------------------------------------------------ evidence

    def evidence(self):
        up = self.load_step("up")
        phase1 = self.load_step("phase1")
        phase2 = self.load_step("phase2")
        probe = phase1.get("apiProbe", {})
        phase1_jobs = len(phase1["jobs"])
        phase2_jobs = len(phase2["jobs"])
        phase2_users = len(phase2["users"])
        checks = [
            {"name": "isolated stack on the container engine (mysql:8.4 on a throwaway loopback port)",
             "passed": True,
             "detail": f"{up['engine']}; {up['mysqlPublished']}; api on 127.0.0.1:{up['apiPort']}"},
            {"name": "schema migrated with the production SchemaMigrator entry point",
             "passed": up["database"]["migration"]["exitCode"] == 0,
             "detail": f"migrate exit {up['database']['migration']['exitCode']}; "
                       f"Flyway {up['database']['flywayInApi']}"},
            {"name": "runner registered and drive loop started before any job was submitted",
             "passed": bool(up["runner"]["registered"] and up["runner"]["driveLoopStarted"]),
             "detail": f"identity {up['runner']['identity']}, max {up['runner']['maxJobsPerPass']} jobs per pass, "
                       f"idle {up['runner']['idleIntervalSeconds']}s"},
            {"name": f"confirmed-budget: all {phase1_jobs} jobs SUCCEEDED (zero errors)",
             "passed": phase1["allSucceeded"],
             "detail": f"statuses {phase1['statusCounts']}"},
            {"name": "confirmed-budget: queue latency p95 within the 60 s budget",
             "passed": phase1["gate"]["verdict"] == "pass",
             "detail": f"p95 {phase1['queueLatencyMillis']['p95Millis']} ms "
                       f"(p50 {phase1['queueLatencyMillis']['p50Millis']} ms, "
                       f"max {phase1['queueLatencyMillis']['maxMillis']} ms) over "
                       f"{phase1['queueLatencyMillis']['samples']} samples, nearest-rank"},
            {"name": f"boundary+1: all {phase2_jobs} jobs SUCCEEDED with {phase2_users} concurrent users "
                     f"(one past the budget)",
             "passed": phase2["allSucceeded"],
             "detail": f"statuses {phase2['statusCounts']}"},
            {"name": "API serves the job view and the job log of a completed under-load job",
             "passed": probe.get("jobStatus") == "SUCCEEDED" and probe.get("logEndpointStatus") == 200,
             "detail": f"job {probe.get('jobId')}: status {probe.get('jobStatus')}, "
                       f"logs HTTP {probe.get('logEndpointStatus')}"},
        ]
        verdict = "pass" if all(check["passed"] for check in checks) else "fail"
        payload = {
            "id": "P6-07-load-results",
            "generatedAtUtc": utc_now(),
            "budgetReference": {
                "path": "docs/evidence/P6/nfr-budgets.json",
                "tier": "relaxed",
                "concurrentUsers": PHASE_ONE["users"],
                "jobsPerUser": PHASE_ONE["jobsPerUser"],
                "queueLatencyP95Seconds": BUDGET_P95_MILLIS // 1000,
                "boundaryPlusOne": f"{PHASE_TWO['users']} concurrent users x {PHASE_TWO['jobsPerUser']} jobs, "
                                   "functional gate only",
            },
            "method": {
                "submission": "one real API session per user, released together through a barrier; each job is a "
                              f"real POST /api/v1/projects/{{id}}/commands with a unique Idempotency-Key",
                "queueLatency": "execution_jobs.created_at -> started_at, database clock, per submitted job",
                "percentile": "nearest-rank (with n=10 the p95 equals the max, so the gate is conservative)",
                "job": f"approved COMMAND script: sleep {JOB_SECONDS}s (kind COMMAND, category GENERAL, "
                       f"timeout 120s)",
            },
            "environment": up,
            "phases": [phase1, phase2],
            "checks": checks,
            "verdict": verdict,
            "notes": [
                "The runner claims at most 4 jobs per pass and executes them serially; a busy pass is "
                "followed immediately by the next claim, so queue latency is the pass cadence plus the "
                "work in front of the job.",
                "The boundary+1 phase asserts function only (all jobs succeed, zero errors); its latency "
                "record carries no budget assertion.",
                "The aged-queue alert stays at 1800s, far above the measured p95; the observation window "
                "is 60s and unchanged by P6-07.",
                "The environment records the two jar digests the drill actually ran, so the evidence is "
                "bound to exact artifacts.",
            ],
        }
        text = json.dumps(payload, ensure_ascii=False, indent=2) + "\n"
        leaks = credential_leaks(self.creds, text)
        if leaks:
            raise SystemExit(f"refusing to write evidence: credential values found in the JSON ({leaks})")
        self.evidence_path.parent.mkdir(parents=True, exist_ok=True)
        self.evidence_path.write_text(text)
        shown = self.evidence_path.relative_to(ROOT)
        self.log(f"evidence -> {shown} ({verdict})")
        if verdict != "pass":
            failed = [check["name"] for check in checks if not check["passed"]]
            raise SystemExit("load drill checks failed: " + "; ".join(failed))

    def run(self):
        failure = None
        try:
            self.up()
            self.load()
            self.evidence()
        except BaseException as error:
            failure = error
            raise
        finally:
            if failure is None:
                self.down()
            else:
                self.log("a check failed or a step raised: leaving the stack up for inspection; "
                         "stop it with: python3 tools/load-drill.py down")

    def status(self):
        state = self.docker("inspect", "-f", "{{.State.Status}}", MYSQL_CONTAINER, check=False)
        self.log(f"container {MYSQL_CONTAINER}: {state.stdout.strip() or 'absent'}")
        for name in ("api", "runner"):
            pid_file = self.state / f"{name}.pid"
            if not pid_file.is_file():
                continue
            pid = int(pid_file.read_text().strip())
            try:
                os.kill(pid, 0)
                alive = "alive"
            except ProcessLookupError:
                alive = "dead"
            except PermissionError:
                # EPERM means the process exists but refuses the probe (a macOS zombie).
                alive = "alive (not reapable)"
            self.log(f"{name}: pid {pid} {alive}")


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("command", choices=("preflight", "up", "load", "evidence", "run", "down", "status"))
    args = parser.parse_args()
    drill = Drill()
    {"preflight": drill.preflight, "up": drill.up, "load": drill.load, "evidence": drill.evidence,
     "run": drill.run, "down": drill.down, "status": drill.status}[args.command]()


if __name__ == "__main__":
    main()
