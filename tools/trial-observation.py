#!/usr/bin/env python3
"""P7-02 isolated trial drill and observation window.

The drill runs a real apphub deployment on isolated resources - API, Runner and
the vite web surface as host processes, MySQL 8.4 in a throwaway container on
its own loopback port - provisions the schema with the production SchemaMigrator
entry point and the production grants template, and then exercises the surfaces
the cutover depends on, with four accounts in three roles (confirmed scope):

  admin            1 bootstrap administrator
  maintainers      2 (p702-maint-1, p702-maint-2) - task/publish/rollback/edit
  viewer           1 (p702-viewer) - read-only; negatives for every mutation

Coverage, all through the real /api/v1 contract and the real browser surface:

  * key flows: login, task submission (COMMAND), deploy v1 -> v2, rollback v1,
    job logs - each a real job with a real Runner and a real health probe;
  * authorization matrix: maintainer positives, viewer negatives (submit,
    deploy, rollback, cleanup, membership) with 403s and zero side effects;
  * cleanup: a frozen cleanup plan is confirmed into a job that freezes as
    UNKNOWN (CLEANUP is not implemented); the cache directory is untouched.
    It runs before the first deployment: the API refuses a plan while any
    managed instance is not stopped and cleanup never stops services itself;
  * AI: fail-closed 503 without a key, then a real 200 against a local stub
    upstream after a controlled API restart (stub, not a real provider);
  * UI tour: a Playwright run over the vite surface (login gate, portal,
    detail, controlled-task submission, AI panel, viewer scope, request
    surface), screenshots kept under the state directory. The surface and
    the API are probed for real first; a surface killed by external
    interference is relaunched once and the death recorded in the tour
    record (observed live: a silent kill about 11 s after 'up').

Then the confirmed 30-minute observation window (per-minute sampling): HTTP
5xx/latency from the metrics endpoint, queue depth and oldest queue age,
lost-leases/frozen jobs, runner heartbeat age, database reachability, disk
usage and backup age, while the four accounts keep driving a real operation
stream. Exit criteria (template baseline, confirmed before execution): zero
P1-grade incidents across the window (no new 5xx, no lost leases or new frozen
jobs, continuous heartbeat, database always reachable), the key flows verified
inside the window, and the alerting surface carried over from P6-04 (delivery
and inhibition already proven there; production wiring belongs to G6).

Ownership boundaries: the development stack (127.0.0.1:33306 MySQL, :8081 API,
:5174 web), the legacy service (:3000) and the shared MySQL (:3306) are never
contacted. Credentials are throwaway, live only in the 0600 creds.env and are
refused in the evidence JSON. No file outside the isolated state directory and
docs/evidence/P7/ is written.

Subcommands (resumable: step JSON under .local/p702-trial/steps):
  preflight  fail closed unless the engine, ports and Java 21 are ready
  up         clean slate: container, bootstrap accounts/grants, SchemaMigrator
             migrate, full grants, API process (AI fail-closed), runner
             registration row, Runner drive loop, vite web surface
  drill      seed the four accounts/roles, freeze the cleanup plan (before any
             deployment: no managed service may block it yet), run the key flows,
             the authorization matrix, the AI rounds and the browser UI tour
  observe    the confirmed 30-minute observation window with per-minute
             sampling and the multi-user operation stream
  evidence   judge the exit criteria and write E/P7/trial-observation.json
  run        preflight -> up -> drill -> observe -> evidence; the stack is
             stopped afterwards unless a check failed (inspect, then down)
  down       stop API/Runner/web/stub processes, remove the MySQL container and
             reset the runtime tree (workspace, shared state, backups); logs,
             steps and credentials stay for inspection
  status     print container and process state

Environment knobs:
  APPHUB_P702_STATE_DIR    host state root (default .local/p702-trial)
  APPHUB_P702_API_PORT     loopback API port (default 8088)
  APPHUB_P702_MYSQL_PORT   loopback MySQL port (default 33311)
  APPHUB_P702_WEB_PORT     vite dev port (default 5181)
  APPHUB_P702_STUB_PORT    AI stub upstream port (default 9199)
  APPHUB_P702_SKIP_BUILD   reuse the existing jars instead of running mvnw
  APPHUB_P702_OBSERVE_MINUTES   observation window length (default 30)
  JAVA_HOME                honoured for mvnw and every process (falls back to
                           .tools/java21)
"""

import argparse
import base64
import hashlib
import http.server
import json
import os
import platform
import re
import secrets
import shutil
import signal
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from http.cookiejar import CookieJar
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

MYSQL_IMAGE = "mysql:8.4"
MYSQL_CONTAINER = "apphub-p702-mysql"
# The schema keeps the production name: the provisioning path bakes "apphub" into every
# GRANT of grants.sql.template, and this container is a throwaway on its own loopback port.
DB_NAME = "apphub"
DB_ACCOUNTS = ("apphub_migrate", "apphub_api", "apphub_runner")
RUNNER_IDENTITY = "p702-trial-runner-1"
PROJECT_NAME = "Trial Service"
PROJECT_RELATIVE = "trial-service"

# Confirmed trial scope: four accounts in three roles (user-approved before execution).
ADMIN_USERNAME = "admin"
MAINTAINER_USERNAMES = ("p702-maint-1", "p702-maint-2")
VIEWER_USERNAME = "p702-viewer"
TRIAL_USERNAMES = (*MAINTAINER_USERNAMES, VIEWER_USERNAME)
MAINTAINER_CAPABILITIES = ("DEPLOY_NONPROD", "SECRET_USE", "CLEANUP")
VIEWER_CAPABILITIES = ()

SECRET_NAME = "TRIAL_SECRET"
SCRIPT_BUILD = "trial-build"
SCRIPT_START = "trial-start"
SCRIPT_TASK = "trial-sleep"
TASK_SECONDS = 2
CLEANUP_TARGET = "dist"

TARGET_PORT = 8091
TARGET_HEALTH_PATH = "/health"
ARTIFACT_NAME = "HealthServer.class"

DEFAULT_API_PORT = 8088
DEFAULT_MYSQL_PORT = 33311
DEFAULT_WEB_PORT = 5181
DEFAULT_STUB_PORT = 9199

# Confirmed observation parameters (user-approved before execution): 30-minute
# compressed window (the cutover template asks for at least one business cycle;
# production values stay subject to the approval matrix), one sample per minute.
OBSERVATION_MINUTES = 30
SAMPLE_INTERVAL_SECONDS = 60
HEARTBEAT_FRESH_SECONDS = 60

STUB_AI_REPLY = (
    "建议：先核对最近一次任务的状态与日志尾部，再确认目标实例的健康观测；"
    "本建议来自本地桩上游，仅供演练记录，不执行任何操作。"
)

JOB_TERMINAL = ("SUCCEEDED", "FAILED", "CANCELLED", "TIMED_OUT", "UNKNOWN")
CACHE_DIRS = ("dist",)

CRED_KEYS = (
    "MYSQL_ROOT_PASSWORD",
    "APPHUB_MIGRATE_DB_PASSWORD",
    "APPHUB_DB_PASSWORD",
    "APPHUB_RUNNER_DB_PASSWORD",
    "APPHUB_BOOTSTRAP_ADMIN_PASSWORD",
    "APPHUB_SECRET_MASTER_KEY",
    "APPHUB_LOG_CURSOR_KEY",
    "TRIAL_USER_PASSWORD",
    "TRIAL_SECRET_VALUE",
    "STUB_AI_KEY",
)

GRANTS_TEMPLATE = ROOT / "deploy/sql/grants.sql.template"
REGISTRATION_TEMPLATE = ROOT / "deploy/sql/runner-registration.sql.template"
HEALTH_SERVER_HELPER = ROOT / "backend/apphub-runner/src/test/java/dev/apphub/runner/execution/TestHealthServer.java"
BACKUP_TOOL = ROOT / "tools/apphub-backup.py"
PLAYWRIGHT_CONFIG = ROOT / "playwright.trial.config.ts"

EVIDENCE_PATH = ROOT / "docs/evidence/P7/trial-observation.json"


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


def display_path(path):
    """Relative display when the path is under the repository root, absolute otherwise: every
    path in logs and records goes through here, so a custom APPHUB_P702_STATE_DIR outside the
    tree cannot crash the formatting."""
    try:
        return str(Path(path).relative_to(ROOT))
    except ValueError:
        return str(path)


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
        "TRIAL_USER_PASSWORD": secrets.token_hex(12),
        "TRIAL_SECRET_VALUE": secrets.token_hex(16),
        "STUB_AI_KEY": secrets.token_hex(16),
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


def parse_prometheus_counters(text):
    """Sum http_server_requests_seconds_count per status class from the scrape text.

    Micrometer's default metric carries a status tag; only counter lines are summed so
    unrelated series (gauges, histograms) cannot pollute the picture. Returns None for a
    class when no series exists yet - an absent series means "no such response so far",
    which is recorded honestly instead of being folded into zero.
    """
    totals = {}
    for line in text.splitlines():
        if line.startswith("#") or not line.startswith("http_server_requests_seconds_count"):
            continue
        match = re.search(r'status="(\d{3})"', line)
        if not match:
            continue
        try:
            value = float(line.rsplit(" ", 1)[1])
        except (IndexError, ValueError):
            continue
        status_class = match.group(1)[0] + "xx"
        totals[status_class] = totals.get(status_class, 0.0) + value
    return totals


class StubAiHandler(http.server.BaseHTTPRequestHandler):
    """Minimal Gemini-protocol stub: any POST answers one candidate and is logged."""

    calls_path = None

    def do_POST(self):  # noqa: N802 - http.server API
        length = int(self.headers.get("Content-Length", 0))
        body = self.rfile.read(length)
        if StubAiHandler.calls_path:
            with open(StubAiHandler.calls_path, "a") as out:
                out.write(json.dumps({"atUtc": utc_now(), "path": self.path,
                                      "requestBytes": len(body)}) + "\n")
        payload = {"candidates": [{"content": {"parts": [{"text": STUB_AI_REPLY}]}}]}
        data = json.dumps(payload).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *args):  # keep the stub log quiet; the calls file is the record
        pass


class ApiSession:
    """Small cookie-jar client for the real /api/v1 contract (mirrors load-drill.py).

    One session per user, used from a single thread only. Login is rate-limited by the
    product (10 attempts per 60 s window per peer, successful attempts included), so the
    drill logs every identity in exactly once per phase and reuses the sessions.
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


class Trial:
    def __init__(self):
        self.state = Path(os.environ.get("APPHUB_P702_STATE_DIR", ".local/p702-trial"))
        if not self.state.is_absolute():
            self.state = ROOT / self.state
        self.shared = self.state / "state"
        self.workspace = self.state / "workspace"
        self.backup_dir = self.state / "backups"
        self.steps = self.state / "steps"
        self.shots = self.state / "shots"
        self.stub_calls = self.state / "stub-calls.jsonl"
        self.api_port = int(os.environ.get("APPHUB_P702_API_PORT", str(DEFAULT_API_PORT)))
        self.mysql_port = int(os.environ.get("APPHUB_P702_MYSQL_PORT", str(DEFAULT_MYSQL_PORT)))
        self.web_port = int(os.environ.get("APPHUB_P702_WEB_PORT", str(DEFAULT_WEB_PORT)))
        self.stub_port = int(os.environ.get("APPHUB_P702_STUB_PORT", str(DEFAULT_STUB_PORT)))
        self.observation_minutes = int(os.environ.get("APPHUB_P702_OBSERVE_MINUTES",
                                                      str(OBSERVATION_MINUTES)))
        self.creds_path = self.state / "creds.env"
        self.creds = None
        self.api_jar = None
        self.runner_jar = None
        self.engine = None
        for directory in (self.state, self.shared, self.workspace, self.steps, self.shots,
                          self.backup_dir):
            directory.mkdir(parents=True, exist_ok=True)

    def log(self, message):
        print(f"[p702-trial] {message}", flush=True)

    def environment(self):
        environment = dict(os.environ)
        java_home = environment.get("JAVA_HOME")
        if java_home:
            environment["PATH"] = str(Path(java_home) / "bin") + os.pathsep + environment.get("PATH", "")
        return environment

    def java_binary(self):
        java_home = os.environ.get("JAVA_HOME")
        if java_home and (Path(java_home) / "bin" / "java").exists():
            return str(Path(java_home) / "bin" / "java")
        fallback = ROOT / ".tools/java21/bin/java"
        if fallback.exists():
            return str(fallback)
        return "java"

    def docker(self, *arguments, check=True, input_text=None, env_extra=None, timeout=900):
        environment = self.environment()
        environment.update(env_extra or {})
        return subprocess.run(["docker", *arguments], check=check, capture_output=True, text=True,
                              input=input_text, timeout=timeout, env=environment)

    def sql(self, statement, database=None, check=True):
        args = ["exec", "-e", "MYSQL_PWD", MYSQL_CONTAINER, "mysql", "-uroot", "--batch",
                "--skip-column-names"]
        if database:
            args += ["-D", database]
        args += ["-e", statement]
        result = self.docker(*args, check=check,
                             env_extra={"MYSQL_PWD": self.creds["MYSQL_ROOT_PASSWORD"]})
        return (result.stdout or "").strip()

    def sql_scalar(self, statement, database=DB_NAME):
        output = self.sql(statement, database=database)
        return output.splitlines()[0] if output else ""

    def save_step(self, name, payload):
        path = self.steps / f"{name}.json"
        path.write_text(json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True) + "\n")
        return path

    def load_step(self, name):
        path = self.steps / f"{name}.json"
        if not path.is_file():
            raise SystemExit(f"step '{name}' has not run yet ({display_path(path)})")
        return json.loads(path.read_text())

    def require(self, name):
        payload = self.load_step(name)
        return payload

    def wait_http(self, url, label, timeout_seconds, process=None):
        deadline = time.monotonic() + timeout_seconds
        last_error = None
        while time.monotonic() < deadline:
            if process is not None and process.poll() is not None:
                raise SystemExit(f"{label} exited ({process.returncode}) before answering {url} "
                                 "(waiting the full timeout would hide a dead process)")
            try:
                with urllib.request.urlopen(urllib.request.Request(url), timeout=3) as response:
                    if response.status < 500:
                        return
            except (urllib.error.URLError, urllib.error.HTTPError, TimeoutError, ConnectionError) as error:
                last_error = error
            time.sleep(1)
        raise SystemExit(f"{label} did not answer {url} within {timeout_seconds}s "
                         f"(last error: {last_error})")

    def wait_mysql(self, timeout_seconds=240):
        deadline = time.monotonic() + timeout_seconds
        while time.monotonic() < deadline:
            state = self.docker("inspect", "-f", "{{.State.Running}}", MYSQL_CONTAINER, check=False)
            if state.stdout.strip() != "true":
                logs = self.docker("logs", "--tail", "80", MYSQL_CONTAINER, check=False)
                raise SystemExit("the MySQL container exited before becoming ready:\n"
                                 + (logs.stdout or "") + (logs.stderr or ""))
            ping = self.docker("exec", "-e", "MYSQL_PWD", MYSQL_CONTAINER, "mysqladmin", "ping",
                               "--silent", check=False,
                               env_extra={"MYSQL_PWD": self.creds["MYSQL_ROOT_PASSWORD"]})
            if ping.returncode == 0:
                return
            time.sleep(2)
        raise SystemExit("the MySQL container did not become ready within the deadline")

    def wait_log(self, path, needle, process, label, timeout_seconds):
        deadline = time.monotonic() + timeout_seconds
        while time.monotonic() < deadline:
            if Path(path).is_file() and needle in Path(path).read_text(errors="replace"):
                return
            if process.poll() is not None:
                raise SystemExit(f"{label} exited ({process.returncode}) before '{needle}':\n"
                                 + self.tail(path))
            time.sleep(1)
        raise SystemExit(f"{label} never logged '{needle}' within {timeout_seconds}s:\n"
                         + self.tail(path))

    def tail(self, path, lines=25):
        if not Path(path).is_file():
            return "(no log)"
        return "\n".join(Path(path).read_text(errors="replace").splitlines()[-lines:])

    def pid_state(self, name):
        """alive / zombie / gone / no-pid-file for a recorded process. os.kill(pid, 0) is not
        enough: a process started by this very drill run that died is a zombie until reaped and
        still answers signal 0, so the state must come from ps. 'zombie' counts as not usable."""
        pid_file = self.state / f"{name}.pid"
        if not pid_file.is_file():
            return "no-pid-file", None
        pid = int(pid_file.read_text().strip())
        result = subprocess.run(["ps", "-p", str(pid), "-o", "stat="],
                                capture_output=True, text=True)
        state = result.stdout.strip()
        if not state:
            return "gone", pid
        if state.startswith("Z"):
            return "zombie", pid
        return "alive", pid

    def probe_http(self, url, timeout_seconds=5):
        """A single real request for guards: True only for an answer below 500."""
        try:
            with urllib.request.urlopen(urllib.request.Request(url),
                                        timeout=timeout_seconds) as response:
                return response.status < 500
        except (urllib.error.URLError, urllib.error.HTTPError, TimeoutError, ConnectionError,
                OSError):
            return False

    def web_status(self):
        """The vite surface as the tour sees it: the recorded process state plus a real request.

        On 2026-09-16 the web process was killed silently by an external user-land process about
        11 s after 'up' (no crash output, no crash report, no jetsam entry - an environment fact
        on a shared workstation, not a stack defect), and the tour then failed opaquely with
        ERR_CONNECTION_REFUSED. The state is therefore read for real, and a dead surface is
        relaunched once with the death recorded in the tour record."""
        state, pid = self.pid_state("web")
        url = f"http://127.0.0.1:{self.web_port}/"
        return {"url": url, "httpOk": self.probe_http(url), "pid": pid, "pidState": state}

    def job_row(self, job_id):
        # '--' placeholders keep every column non-empty: sql() strips the output, so a trailing
        # empty (NULL) field would otherwise lose its separator and shift the split.
        output = self.sql(
            f"SELECT id, status, COALESCE(error_code, '--'), COALESCE(trace_id, '--'), "
            f"COALESCE(CAST(lease_until AS CHAR), '--') "
            f"FROM execution_jobs WHERE id = {int(job_id)}", database=DB_NAME)
        if not output:
            raise SystemExit(f"job {job_id} is not visible in the database")
        fields = output.splitlines()[0].split("\t")
        if len(fields) != 5:
            raise SystemExit(f"job {job_id} came back with {len(fields)} columns, expected 5: {output!r}")
        cleaned = ["" if value == "--" else value for value in fields]
        return {"id": cleaned[0], "status": cleaned[1], "errorCode": cleaned[2],
                "traceId": cleaned[3], "leaseUntil": cleaned[4]}

    def wait_job(self, session, job_id, label, timeout_seconds=300):
        deadline = time.monotonic() + timeout_seconds
        row = None
        while time.monotonic() < deadline:
            row = self.job_row(job_id)
            if row["status"] in JOB_TERMINAL:
                return row
            time.sleep(2)
        raise SystemExit(f"{label}: job {job_id} did not reach a terminal state in "
                         f"{timeout_seconds}s (last {row})")

    def preflight(self):
        try:
            probe = self.docker("info", "--format", "{{.ServerVersion}}")
        except (subprocess.CalledProcessError, FileNotFoundError, subprocess.TimeoutExpired) as error:
            detail = (getattr(error, "stderr", "") or str(error)).strip()
            raise SystemExit(
                "Docker preflight failed: no reachable Docker engine.\n"
                "The isolated trial stack needs a real engine; this run fails closed instead of "
                "silently degrading.\n"
                f"DOCKER_HOST={os.environ.get('DOCKER_HOST', '(default)')}\n"
                f"detail: {detail[:400]}")
        self.engine = probe.stdout.strip()
        for port, label in ((self.mysql_port, "mysql"), (self.api_port, "api"),
                            (self.web_port, "web"), (self.stub_port, "stub"),
                            (TARGET_PORT, "target")):
            if not port_is_free(port):
                raise SystemExit(f"port {port} ({label}) is already in use; the drill refuses to "
                                 "share ports with anything")
        java = subprocess.run([self.java_binary(), "-version"], capture_output=True, text=True)
        version_line = (java.stderr or java.stdout).splitlines()[0] if (java.stderr or java.stdout) else ""
        if '"21' not in version_line:
            raise SystemExit(f"Java 21 is required, found: {version_line or 'unknown'}")
        self.log(f"preflight ok: engine {self.engine}, ports free, {version_line}")

    def clean(self):
        self.docker("rm", "-f", MYSQL_CONTAINER, check=False)

    def mysql_up(self):
        self.docker("rm", "-f", MYSQL_CONTAINER, check=False)
        # V5 trigger DDL needs log_bin_trust_function_creators=1 under the mysql:8.4 default
        # binary logging, exactly as the CI stack and Testcontainers do.
        self.docker("run", "-d", "--name", MYSQL_CONTAINER,
                    "-p", f"127.0.0.1:{self.mysql_port}:3306",
                    "-e", "MYSQL_ROOT_PASSWORD", MYSQL_IMAGE,
                    "--log-bin-trust-function-creators=1",
                    env_extra={"MYSQL_ROOT_PASSWORD": self.creds["MYSQL_ROOT_PASSWORD"]})
        self.wait_mysql()
        self.log(f"mysql:8.4 ready on 127.0.0.1:{self.mysql_port}")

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
        if os.environ.get("APPHUB_P702_SKIP_BUILD") != "1":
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

    def resolve_jars(self):
        """Absolute jar paths for phases invoked on their own (drill / observe / evidence after a
        separate up): up.json records the names from the bring-up, and both files must exist.
        A phase that starts with no jar otherwise fails opaquely as 'java: Unable to access
        jarfile None' - the separately-invoked-phase lesson from the P6-06 restore drill."""
        if self.api_jar is not None and self.runner_jar is not None:
            return
        up = self.load_step("up")
        api = ROOT / "backend/apphub-api/target" / up["apiJar"]
        runner = ROOT / "backend/apphub-runner/target" / up["runnerJar"]
        for path in (api, runner):
            if not path.is_file():
                raise SystemExit(f"the jar recorded by 'up' is missing: {path} "
                                 "(rerun 'up' or rebuild apphub-api / apphub-runner)")
        self.api_jar, self.runner_jar = api, runner

    def migrate(self):
        self.resolve_jars()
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
        for relative in ("secrets", "configs", "logs", "artifacts", "imports"):
            (self.shared / relative).mkdir(parents=True, exist_ok=True)
        project = self.workspace / PROJECT_RELATIVE
        project.mkdir(parents=True, exist_ok=True)
        for cache in CACHE_DIRS:
            (project / cache).mkdir(parents=True, exist_ok=True)
            (project / cache / "trial-cache-item.txt").write_text("frozen cleanup target\n")

    def extract_health_server(self):
        """Replays the JLS 3.10.6 text-block rules on the helper constant instead of slicing the
        file: take the body between the delimiters and strip the incidental whitespace (the shared
        indent of the body lines and the closing delimiter). Slicing to EOF would keep the closing
        delimiter, the class brace after it and lose the imports -- exactly the shape javac rejects."""
        lines = HEALTH_SERVER_HELPER.read_text().splitlines()
        opener = next((index for index, line in enumerate(lines) if '"""' in line), None)
        if opener is None or not lines[opener].rstrip().endswith('"""'):
            raise SystemExit("the helper's text block does not open at the end of a line")
        closer = next((index for index in range(opener + 1, len(lines))
                       if lines[index].strip().removesuffix(";").strip() == '"""'), None)
        if closer is None:
            raise SystemExit("the helper's text block never closes")
        body_lines = lines[opener + 1:closer]
        indents = [len(line) - len(line.lstrip()) for line in body_lines if line.strip()]
        indents.append(len(lines[closer]) - len(lines[closer].lstrip()))
        indent = min(indents)
        body = "\n".join(line[indent:] if line.strip() else "" for line in body_lines) + "\n"
        if ('"""' in body or not body.startswith("import ") or not body.rstrip().endswith("}")
                or "class HealthServer" not in body or "main(String[] args)" not in body):
            raise SystemExit("the extracted HealthServer source does not look like the launcher")
        return body

    def api_environment(self, ai_stub=False):
        environment = {
            "APPHUB_DB_URL": f"jdbc:mysql://127.0.0.1:{self.mysql_port}/{DB_NAME}?connectionTimeZone=UTC",
            "APPHUB_DB_USERNAME": "apphub_api",
            "APPHUB_DB_PASSWORD": self.creds["APPHUB_DB_PASSWORD"],
            "APPHUB_FLYWAY_ENABLED": "false",
            "APPHUB_API_ADDRESS": "127.0.0.1",
            "APPHUB_API_PORT": str(self.api_port),
            "APPHUB_ALLOWED_ROOT_BASES": str(self.workspace),
            "APPHUB_IMPORT_PACKAGE_DIRECTORY": str(self.shared / "imports"),
            "APPHUB_SECRET_STORE_DIRECTORY": str(self.shared / "secrets"),
            "APPHUB_CONFIG_STORE_DIRECTORY": str(self.shared / "configs"),
            "APPHUB_LOG_DIRECTORY": str(self.shared / "logs"),
            "APPHUB_LOG_CURSOR_KEY": self.creds["APPHUB_LOG_CURSOR_KEY"],
            "APPHUB_BOOTSTRAP_ADMIN_USERNAME": ADMIN_USERNAME,
            "APPHUB_BOOTSTRAP_ADMIN_PASSWORD": self.creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"],
            "APPHUB_SECRET_MASTER_KEY": self.creds["APPHUB_SECRET_MASTER_KEY"],
            "APPHUB_SECURITY_METRICS_ALLOW": "127.0.0.1",
            "APPHUB_OPS_STALENESS_SECONDS": "60",
            "APPHUB_OPS_REFRESH_SECONDS": "5",
            "APPHUB_OPS_REFRESH_WAIT_SECONDS": "5",
            "APPHUB_OPS_DISK_PATHS": str(self.state),
            "APPHUB_OPS_BACKUP_DIRECTORY": str(self.backup_dir),
        }
        if ai_stub:
            environment.update({
                "APPHUB_AI_PROTOCOL": "gemini",
                "APPHUB_AI_API_KEY": self.creds["STUB_AI_KEY"],
                "APPHUB_AI_MODEL": "trial-stub",
                "APPHUB_AI_BASE_URL": f"http://127.0.0.1:{self.stub_port}",
                "APPHUB_AI_TIMEOUT_SECONDS": "20",
            })
        else:
            # Explicitly empty: every AI call must fail closed with 503.
            environment["APPHUB_AI_API_KEY"] = ""
        return environment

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
            "APPHUB_RUNNER_LOG_DIRECTORY": str(self.shared / "logs"),
            "APPHUB_RUNNER_ARTIFACT_DIRECTORY": str(self.shared / "artifacts"),
            "APPHUB_RUNNER_LOG_MAX_BYTES": "52428800",
            "APPHUB_RUNNER_ARTIFACT_QUOTA_BYTES": "5368709120",
        }

    def start_process(self, name, command, environment):
        log_path = self.state / f"{name}.log"
        with open(log_path, "w") as sink:
            process = subprocess.Popen(command, cwd=ROOT, env={**self.environment(), **environment},
                                       stdout=sink, stderr=subprocess.STDOUT, start_new_session=True)
        (self.state / f"{name}.pid").write_text(f"{process.pid}\n")
        return process, log_path

    def start_api(self, ai_stub=False):
        self.resolve_jars()
        process, log_path = self.start_process("api", [self.java_binary(), "-jar", str(self.api_jar)],
                                               self.api_environment(ai_stub=ai_stub))
        self.wait_http(f"http://127.0.0.1:{self.api_port}/api/v1/auth/csrf", "apphub-api", 180,
                       process=process)
        if process.poll() is not None:
            raise SystemExit(f"apphub-api exited ({process.returncode}) right after answering:\n"
                             + self.tail(log_path))
        self.log(f"apphub-api ready on 127.0.0.1:{self.api_port} (pid {process.pid}, "
                 f"ai {'stub' if ai_stub else 'fail-closed'})")

    def start_runner(self):
        self.resolve_jars()
        process, log_path = self.start_process("runner", [self.java_binary(), "-jar",
                                                          str(self.runner_jar)],
                                               self.runner_environment())
        self.wait_log(log_path, "drive loop started", process, "apphub-runner", 120)
        self.log(f"apphub-runner drive loop started (pid {process.pid}, identity {RUNNER_IDENTITY})")

    def start_web(self):
        environment = {"APPHUB_API_PROXY_TARGET": f"http://127.0.0.1:{self.api_port}",
                       "DISABLE_HMR": "true"}
        process, log_path = self.start_process(
            "web", ["npm", "run", "dev", "--", "--port", str(self.web_port), "--strictPort",
                    "--host", "127.0.0.1"], environment)
        self.wait_http(f"http://127.0.0.1:{self.web_port}/", "vite dev server", 120, process=process)
        if process.poll() is not None:
            raise SystemExit(f"vite exited ({process.returncode}) right after answering:\n"
                             + self.tail(log_path))
        self.log(f"vite web surface ready on 127.0.0.1:{self.web_port} (pid {process.pid})")

    def start_stub(self):
        StubAiHandler.calls_path = str(self.stub_calls)
        self.stub_calls.write_text("")
        server = http.server.ThreadingHTTPServer(("127.0.0.1", self.stub_port), StubAiHandler)
        thread = threading.Thread(target=server.serve_forever, name="p702-ai-stub", daemon=True)
        thread.start()
        self._stub_server = server
        self.log(f"AI stub upstream listening on 127.0.0.1:{self.stub_port}")

    def stub_call_count(self):
        if not self.stub_calls.is_file():
            return 0
        return len([line for line in self.stub_calls.read_text().splitlines() if line.strip()])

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
        # is an unreaped zombie; SIGTERM leaves exactly that state behind, so EPERM counts
        # as stopped (same finding as the load drill).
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

    def stop_stub(self):
        server = getattr(self, "_stub_server", None)
        if server is not None:
            server.shutdown()
            server.server_close()
            self._stub_server = None
            self.log("AI stub upstream stopped")

    def down(self):
        self.stop_stub()
        self.stop_process("web")
        self.stop_process("runner")
        self.stop_process("api")
        self.docker("rm", "-f", MYSQL_CONTAINER, check=False)
        # A fresh 'up' rebuilds the database from zero, so the runtime tree resets with it: a
        # leftover workspace made a second rehearsal fail as ARTIFACT_EXISTS against release
        # artifacts the new database never knew. Logs, steps, credentials and screenshots stay
        # for inspection.
        for directory in (self.workspace, self.shared, self.backup_dir):
            if directory.exists():
                shutil.rmtree(directory)
        self.log(f"container removed; runtime state reset (workspace, shared state, backups); "
                 f"logs and steps stay under {display_path(self.state)}")

    def status(self):
        state = self.docker("inspect", "-f", "{{.State.Status}}", MYSQL_CONTAINER, check=False)
        self.log(f"container {MYSQL_CONTAINER}: {state.stdout.strip() or 'absent'}")
        for name in ("api", "runner", "web"):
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
                alive = "alive (not reapable)"
            self.log(f"{name}: pid {pid} {alive}")

    # ------------------------------------------------------------------ trial scope

    def ensure_session(self, username, password):
        """One login per identity per phase; the session is reused afterwards.

        POST /api/v1/auth/login is rate-limited to 10 attempts per 60 s window per peer
        (successful attempts included), so the whole drill budgets its logins and reuses
        the sessions instead of logging in per step.
        """
        sessions = getattr(self, "sessions", None)
        if sessions is None:
            sessions = {}
            self.sessions = sessions
        if username not in sessions:
            session = ApiSession(f"http://127.0.0.1:{self.api_port}")
            session.login(username, password)
            sessions[username] = session
        return sessions[username]

    def seed(self):
        """The confirmed scope through the real API: root, project (fixture row), secret and
        config version, three scripts, the DEVELOPMENT target, four accounts in three roles."""
        self.require("up")
        admin = self.ensure_session(ADMIN_USERNAME, self.creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"])
        status, me, _ = admin.call("GET", "/api/v1/auth/me", expect=200)
        if me["username"] != ADMIN_USERNAME:
            raise SystemExit(f"the admin session belongs to {me['username']}")

        # The launcher source must exist before the first build script runs.
        (self.workspace / PROJECT_RELATIVE / "HealthServer.java").write_text(self.extract_health_server())

        status, roots, _ = admin.call("GET", "/api/v1/roots?page=0&size=50", expect=200)
        root = next((item for item in roots["items"] if item["canonicalPath"] == str(self.workspace)), None)
        if root is None:
            status, root, _ = admin.call("POST", "/api/v1/roots",
                                         {"name": "P7-02 trial workspace", "path": str(self.workspace)},
                                         expect=201)
        root_id = root["id"]

        # The contract cannot create projects (they arrive from scans/imports), so this one row
        # mirrors ci-e2e-seed.py; every other write goes through the real API.
        self.sql("INSERT INTO projects (root_id, name, relative_path, path_hash, ecosystem, framework, "
                 "description, scan_status) "
                 f"SELECT {int(root_id)}, '{PROJECT_NAME}', '{PROJECT_RELATIVE}', "
                 f"SHA2('{PROJECT_RELATIVE}', 256), 'JAVA', 'Plain', 'P7-02 trial fixture', 'SUCCEEDED' "
                 f"WHERE NOT EXISTS (SELECT 1 FROM projects WHERE root_id = {int(root_id)} "
                 f"AND path_hash = SHA2('{PROJECT_RELATIVE}', 256))", database=DB_NAME)
        status, projects, _ = admin.call("GET", "/api/v1/projects?size=50&sort=name&direction=asc",
                                         expect=200)
        project = next((item for item in projects["items"] if item["name"] == PROJECT_NAME), None)
        if project is None:
            raise SystemExit("the trial project row is not visible through the API: "
                             + ", ".join(sorted(item["name"] for item in projects["items"])))
        project_id = project["id"]

        status, secret, _ = admin.call(
            "PUT", f"/api/v1/projects/{project_id}/secrets/{SECRET_NAME}",
            {"baseVersion": 0, "op": "set", "value": self.creds["TRIAL_SECRET_VALUE"]}, expect=200)
        secret_version_id = secret["currentVersionId"]
        if not secret_version_id:
            raise SystemExit(f"the secret PUT returned no version: {secret}")

        status, config, _ = admin.call("POST", f"/api/v1/projects/{project_id}/config-versions", {
            "relativePath": ".env",
            "baseVersion": 0,
            "fields": {"APP_PORT": {"op": "set", "value": TARGET_PORT}},
            "secrets": {SECRET_NAME: {"op": "set", "secretVersionId": secret_version_id}},
        }, expect=201)
        config_version_id = config["id"]

        def create_script(name, display, executable, args, kind, category, timeout):
            status, created, _ = admin.call("POST", f"/api/v1/projects/{project_id}/scripts", {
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
            "build": create_script(SCRIPT_BUILD, "Trial: compile the launcher", "javac",
                                   ["HealthServer.java"], "COMMAND", "DEPLOY", 120),
            "start": create_script(SCRIPT_START, "Trial: serve the launcher", "java",
                                   ["HealthServer.java", str(TARGET_PORT), TARGET_HEALTH_PATH],
                                   "SERVICE", "DEPLOY", 120),
            "task": create_script(SCRIPT_TASK, "Trial: bounded sleep task", "sleep",
                                  [str(TASK_SECONDS)], "COMMAND", "GENERAL", 120),
        }

        status, _, project_etag = admin.call("GET", f"/api/v1/projects/{project_id}", expect=200)
        status, targets, _ = admin.call("GET", f"/api/v1/projects/{project_id}/targets", expect=200)
        if not any(item["environment"] == "DEVELOPMENT" for item in targets["items"]):
            admin.call("PUT", f"/api/v1/projects/{project_id}/targets", {
                "items": [{
                    "environment": "DEVELOPMENT", "driver": "LOCAL_PROCESS",
                    "buildScriptVersionId": scripts["build"]["versionId"],
                    "startScriptVersionId": scripts["start"]["versionId"],
                    "artifactPath": ARTIFACT_NAME, "port": TARGET_PORT,
                    "healthPath": TARGET_HEALTH_PATH, "healthTimeoutSeconds": 30,
                }],
            }, {"If-Match": project_etag}, expect=200)
        status, targets, _ = admin.call("GET", f"/api/v1/projects/{project_id}/targets", expect=200)
        target = next(item for item in targets["items"] if item["environment"] == "DEVELOPMENT")

        status, users_view, _ = admin.call("GET", "/api/v1/admin/users?size=100", expect=200)
        by_username = {user["username"]: user for user in users_view["items"]}
        created_users = []
        for username in TRIAL_USERNAMES:
            if username in by_username:
                continue
            admin.call("POST", "/api/v1/admin/users",
                       {"username": username, "password": self.creds["TRIAL_USER_PASSWORD"],
                        "displayName": username, "globalRole": "USER"}, expect=201)
            created_users.append(username)
        if created_users:
            status, users_view, _ = admin.call("GET", "/api/v1/admin/users?size=100", expect=200)
            by_username = {user["username"]: user for user in users_view["items"]}

        role_plan = ((MAINTAINER_USERNAMES[0], "MAINTAINER", list(MAINTAINER_CAPABILITIES)),
                     (MAINTAINER_USERNAMES[1], "MAINTAINER", list(MAINTAINER_CAPABILITIES)),
                     (VIEWER_USERNAME, "VIEWER", list(VIEWER_CAPABILITIES)))
        members_created = []
        for username, role, capabilities in role_plan:
            user_id = by_username[username]["id"]
            status, members, _ = admin.call("GET", f"/api/v1/projects/{project_id}/members", expect=200)
            if any(member["userId"] == user_id for member in members["items"]):
                continue
            status, _, project_etag = admin.call("GET", f"/api/v1/projects/{project_id}", expect=200)
            admin.call("PUT", f"/api/v1/projects/{project_id}/members",
                       {"userId": user_id, "projectRole": role, "capabilities": capabilities},
                       {"If-Match": project_etag}, expect=200)
            members_created.append({"username": username, "role": role, "capabilities": capabilities})

        status, members, _ = admin.call("GET", f"/api/v1/projects/{project_id}/members", expect=200)
        membership_view = [{"userId": member["userId"], "role": member["projectRole"],
                            "capabilities": member.get("capabilities")} for member in members["items"]]
        self.save_step("seed", {
            "rootId": root_id,
            "projectId": project_id,
            "projectName": PROJECT_NAME,
            "projectDirectory": display_path(self.workspace / PROJECT_RELATIVE),
            "secretName": SECRET_NAME,
            "secretVersionId": secret_version_id,
            "configVersionId": config_version_id,
            "configPath": ".env",
            "scripts": scripts,
            "targetId": target["id"],
            "targetPort": TARGET_PORT,
            "targetHealthPath": TARGET_HEALTH_PATH,
            "accounts": {"admin": ADMIN_USERNAME, "maintainers": list(MAINTAINER_USERNAMES),
                         "viewer": VIEWER_USERNAME, "createdNow": created_users},
            "memberships": membership_view,
            "membershipsCreatedNow": members_created,
        })
        self.log(f"trial scope sealed: project #{project_id}, target #{target['id']}, "
                 f"{len(TRIAL_USERNAMES)} trial identities ({len(created_users)} created now)")
        return admin

    # ------------------------------------------------------------------ key flows

    def read_job_logs(self, session, job_id, limit_bytes=16384, max_chunks=40):
        """Reassembles the cursor-chunked, redacted job output through the real endpoint."""
        text = ""
        cursor = None
        chunks = 0
        eof = False
        while chunks < max_chunks:
            path = f"/api/v1/jobs/{job_id}/logs?limitBytes={limit_bytes}"
            if cursor:
                path += "&cursor=" + urllib.parse.quote(cursor)
            status, chunk, _ = session.call("GET", path, expect=200)
            text += chunk.get("text") or ""
            chunks += 1
            eof = bool(chunk.get("eof"))
            cursor = chunk.get("nextCursor")
            if eof or not cursor:
                break
        return {"bytes": len(text.encode()), "chunks": chunks, "eof": eof}

    def submit_deploy(self, session, project_id, target_id, config_version_id, version, key):
        """One deployment through the real pipeline, with the strong If-Match the contract asks for."""
        status, targets, _ = session.call("GET", f"/api/v1/projects/{project_id}/targets", expect=200)
        target = next((item for item in targets["items"] if item["id"] == target_id), None)
        if target is None:
            raise SystemExit(f"target {target_id} is not registered")
        status, accepted, _ = session.call(
            "POST", f"/api/v1/projects/{project_id}/deployments",
            {"targetId": target_id, "version": version, "configVersionId": config_version_id},
            {"If-Match": target["etag"], "Idempotency-Key": key}, expect=202)
        return accepted["jobId"]

    def deployment_view(self, session, project_id, job_id):
        status, deployments, _ = session.call(
            "GET", f"/api/v1/projects/{project_id}/deployments?size=20", expect=200)
        return next((item for item in deployments["items"] if item["jobId"] == job_id), None)

    def active_release_id(self, session, project_id, target_id):
        status, targets, _ = session.call("GET", f"/api/v1/projects/{project_id}/targets", expect=200)
        target = next(item for item in targets["items"] if item["id"] == target_id)
        return target["activeReleaseId"]

    def _deploy_and_check(self, session, project_id, target_id, config_version_id, version, key):
        job_id = self.submit_deploy(session, project_id, target_id, config_version_id, version, key)
        row = self.wait_job(session, job_id, f"deploy {version}", 300)
        if row["status"] != "SUCCEEDED":
            raise SystemExit(f"deploy {version} ended as {row['status']} ({row['errorCode']})")
        deployment = self.deployment_view(session, project_id, job_id)
        if deployment is None or not deployment.get("release") or deployment["release"]["version"] != version:
            raise SystemExit(f"deploy {version} did not publish release {version}: {deployment}")
        if self.active_release_id(session, project_id, target_id) != deployment["releaseId"]:
            raise SystemExit(f"the active pointer did not move to release {version}")
        self.wait_http(f"http://127.0.0.1:{TARGET_PORT}{TARGET_HEALTH_PATH}",
                       f"the {version} launcher", 60)
        return {"jobId": job_id, "releaseId": deployment["releaseId"], "status": row["status"]}

    def run_key_flows(self):
        """Login, submit -> SUCCEEDED -> log read, deploy v1 -> v2, rollback v1; every step a real job."""
        self.require("seed")
        seed = self.load_step("seed")
        project_id = seed["projectId"]
        target_id = seed["targetId"]
        config_version_id = seed["configVersionId"]
        task = seed["scripts"]["task"]

        session = self.ensure_session(MAINTAINER_USERNAMES[0], self.creds["TRIAL_USER_PASSWORD"])
        status, me, _ = session.call("GET", "/api/v1/auth/me", expect=200)
        flows = {"maintainer": me["username"]}

        # (a) one COMMAND task, its terminal state and its real log output
        status, accepted, _ = session.call("POST", f"/api/v1/projects/{project_id}/commands",
                                           {"scriptId": task["id"], "scriptVersionId": task["versionId"],
                                            "configVersionId": None, "parameters": {}},
                                           {"Idempotency-Key": "p702-flow-task-1"}, expect=202)
        task_job_id = accepted["jobId"]
        row = self.wait_job(session, task_job_id, "trial task", 120)
        if row["status"] != "SUCCEEDED":
            raise SystemExit(f"the trial task ended as {row['status']} ({row['errorCode']})")
        logs = self.read_job_logs(session, task_job_id)
        if logs["bytes"] <= 0:
            raise SystemExit("the completed task produced no readable log output")
        flows["task"] = {"jobId": task_job_id, "status": row["status"], "traceId": row["traceId"],
                         "logs": logs}

        # (b) deploy v1, (c) deploy v2 over the running v1, (d) rollback to release v1
        flows["deployV1"] = self._deploy_and_check(session, project_id, target_id, config_version_id,
                                                   "v1", "p702-flow-deploy-v1")
        flows["deployV2"] = self._deploy_and_check(session, project_id, target_id, config_version_id,
                                                   "v2", "p702-flow-deploy-v2")
        status, targets, _ = session.call("GET", f"/api/v1/projects/{project_id}/targets", expect=200)
        target = next(item for item in targets["items"] if item["id"] == target_id)
        status, accepted, _ = session.call(
            "POST", f"/api/v1/targets/{target_id}/rollbacks", {"releaseId": flows["deployV1"]["releaseId"]},
            {"If-Match": target["etag"], "Idempotency-Key": "p702-flow-rollback-v1"}, expect=202)
        rollback_job = accepted["jobId"]
        row = self.wait_job(session, rollback_job, "rollback v1", 300)
        if row["status"] != "SUCCEEDED":
            raise SystemExit(f"rollback v1 ended as {row['status']} ({row['errorCode']})")
        if self.active_release_id(session, project_id, target_id) != flows["deployV1"]["releaseId"]:
            raise SystemExit("the active pointer did not return to release v1")
        self.wait_http(f"http://127.0.0.1:{TARGET_PORT}{TARGET_HEALTH_PATH}", "the rolled-back launcher", 60)
        flows["rollbackV1"] = {"jobId": rollback_job, "releaseId": flows["deployV1"]["releaseId"],
                               "status": row["status"]}

        self.save_step("flows", flows)
        self.log(f"key flows verified: task {task_job_id} SUCCEEDED with {logs['bytes']} log bytes; "
                 f"deploy v1/v2 and rollback v1 SUCCEEDED")

    # ------------------------------------------------------------------ authorization matrix

    def run_authorization_matrix(self):
        """Maintainer positives and viewer negatives against the real API.

        Every negative must answer 403 and leave zero side effects; the job/plan counters are
        sampled around each refusal so a silently accepted write cannot pass as one."""
        self.require("seed")
        seed = self.load_step("seed")
        project_id = seed["projectId"]
        target_id = seed["targetId"]
        task = seed["scripts"]["task"]

        maint2 = self.ensure_session(MAINTAINER_USERNAMES[1], self.creds["TRIAL_USER_PASSWORD"])
        viewer = self.ensure_session(VIEWER_USERNAME, self.creds["TRIAL_USER_PASSWORD"])

        def counters():
            return {
                "jobs": int(self.sql_scalar("SELECT COUNT(*) FROM execution_jobs;")),
                "plans": int(self.sql_scalar("SELECT COUNT(*) FROM cleanup_plans;")),
                "members": int(self.sql_scalar(
                    f"SELECT COUNT(*) FROM project_members WHERE project_id = {int(project_id)};")),
            }

        positives = []
        negatives = []

        # maintainer-2 can read and run, and the write is a real accepted job.
        status, detail, _ = maint2.call("GET", f"/api/v1/projects/{project_id}", expect=200)
        positives.append({"actor": MAINTAINER_USERNAMES[1], "action": "read project",
                          "status": status, "detail": detail["name"]})
        status, accepted, _ = maint2.call("POST", f"/api/v1/projects/{project_id}/commands",
                                          {"scriptId": task["id"], "scriptVersionId": task["versionId"],
                                           "configVersionId": None, "parameters": {}},
                                          {"Idempotency-Key": "p702-matrix-maint-task"}, expect=202)
        row = self.wait_job(maint2, accepted["jobId"], "maintainer-2 task", 120)
        if row["status"] != "SUCCEEDED":
            raise SystemExit(f"the maintainer-2 task ended as {row['status']} ({row['errorCode']})")
        positives.append({"actor": MAINTAINER_USERNAMES[1], "action": "submit command",
                          "status": 202, "jobId": accepted["jobId"], "jobStatus": row["status"]})

        status, targets, _ = maint2.call("GET", f"/api/v1/projects/{project_id}/targets", expect=200)
        target = next(item for item in targets["items"] if item["id"] == target_id)
        release_id = target["activeReleaseId"]

        def refusal(actor, label, method, path, body=None, headers=None):
            before = counters()
            status, payload, _ = actor.call(method, path, body, headers)
            after = counters()
            delta = {key: after[key] - before[key] for key in before}
            record = {"actor": label, "action": method + " " + path, "status": status,
                      "code": (payload or {}).get("code"), "sideEffectDelta": delta}
            negatives.append(record)
            if status != 403:
                raise SystemExit(f"{label} {method} {path}: expected 403, got {status}: {payload}")
            if any(value != 0 for value in delta.values()):
                raise SystemExit(f"{label} {method} {path}: the refusal left side effects ({delta})")
            return record

        # viewer: reads pass, every mutation is refused with a 403 and zero side effects
        status, viewer_detail, viewer_etag = viewer.call("GET", f"/api/v1/projects/{project_id}",
                                                        expect=200)
        positives.append({"actor": VIEWER_USERNAME, "action": "read project", "status": status,
                          "detail": viewer_detail["name"]})
        status, _, _ = viewer.call("GET", f"/api/v1/projects/{project_id}/scripts?page=0&size=100",
                                   expect=200)
        positives.append({"actor": VIEWER_USERNAME, "action": "read scripts", "status": status})
        status, _, _ = viewer.call("GET", f"/api/v1/jobs?projectId={project_id}&size=5", expect=200)
        positives.append({"actor": VIEWER_USERNAME, "action": "read jobs", "status": status})

        refusal(viewer, VIEWER_USERNAME, "POST", f"/api/v1/projects/{project_id}/commands",
                {"scriptId": task["id"], "scriptVersionId": task["versionId"],
                 "configVersionId": None, "parameters": {}},
                {"Idempotency-Key": "p702-matrix-viewer-command"})
        refusal(viewer, VIEWER_USERNAME, "POST", f"/api/v1/projects/{project_id}/deployments",
                {"targetId": target_id, "version": "v9", "configVersionId": seed["configVersionId"]},
                {"If-Match": target["etag"], "Idempotency-Key": "p702-matrix-viewer-deploy"})
        refusal(viewer, VIEWER_USERNAME, "POST", f"/api/v1/targets/{target_id}/rollbacks",
                {"releaseId": release_id},
                {"If-Match": target["etag"], "Idempotency-Key": "p702-matrix-viewer-rollback"})
        refusal(viewer, VIEWER_USERNAME, "POST", f"/api/v1/projects/{project_id}/cleanup-plans",
                {"targets": [CLEANUP_TARGET]})
        refusal(viewer, VIEWER_USERNAME, "PUT", f"/api/v1/projects/{project_id}/members",
                {"userId": "1", "projectRole": "VIEWER", "capabilities": []},
                {"If-Match": viewer_etag})

        matrix = {"positives": positives, "negatives": negatives}
        self.save_step("matrix", matrix)
        self.log(f"authorization matrix: {len(positives)} positives, {len(negatives)} refusals "
                 "(all 403 with zero side effects)")

    # ------------------------------------------------------------------ cleanup freeze

    def run_cleanup_drill(self):
        """A frozen cleanup plan confirmed into the single CLEANUP job.

        The runner claims it, finds no CLEANUP handler and freezes it as UNKNOWN with
        RUNNER_TYPE_UNSUPPORTED - the honest path while CLEANUP execution is not implemented.
        The drill asserts that freeze and that the cache directory lost nothing.

        It must run before the first deployment: the API refuses a plan while any managed
        instance is not stopped (409 PROJECT_BUSY; cleanup never stops services implicitly) and
        the stop endpoint is contract-planned, not implemented in this release. The precondition
        is checked up front and recorded, so a reordered drill fails loudly instead of tripping
        over a 409."""
        self.require("seed")
        seed = self.load_step("seed")
        project_id = seed["projectId"]
        session = self.ensure_session(MAINTAINER_USERNAMES[0], self.creds["TRIAL_USER_PASSWORD"])

        blocking = int(self.sql_scalar(
            f"SELECT COUNT(*) FROM service_instances WHERE project_id = {int(project_id)} "
            f"AND status <> 'STOPPED';"))
        if blocking:
            raise SystemExit(f"the cleanup drill must run before any deployment, but {blocking} "
                             "managed instance(s) are not stopped (the API refuses a cleanup plan "
                             "then; the stop endpoint is contract-planned, not implemented)")

        cache_dir = self.workspace / PROJECT_RELATIVE / CLEANUP_TARGET
        before_files = sorted(str(path.relative_to(cache_dir)) for path in cache_dir.rglob("*"))
        status, plan, _ = session.call("POST", f"/api/v1/projects/{project_id}/cleanup-plans",
                                       {"targets": [CLEANUP_TARGET]}, expect=201)
        plan_id = plan["planId"]
        if not plan["version"].startswith("sha256:") or not plan["items"]:
            raise SystemExit(f"the cleanup plan is not measurable: {plan}")
        status, confirmation, _ = session.call(
            "POST", f"/api/v1/projects/{project_id}/cleanups",
            {"planId": plan_id, "version": plan["version"]},
            {"Idempotency-Key": "p702-cleanup-1"}, expect=202)
        job_id = confirmation["jobId"]
        row = self.wait_job(session, job_id, "cleanup job", 180)
        if row["status"] != "UNKNOWN" or row["errorCode"] != "RUNNER_TYPE_UNSUPPORTED":
            raise SystemExit(f"the cleanup job froze as {row['status']}/{row['errorCode']} instead of "
                             "UNKNOWN/RUNNER_TYPE_UNSUPPORTED")
        after_files = sorted(str(path.relative_to(cache_dir)) for path in cache_dir.rglob("*"))
        if after_files != before_files:
            raise SystemExit("the cleanup drill changed the cache directory; it must delete nothing")
        record = {"planId": plan_id, "planVersion": plan["version"], "jobId": job_id,
                  "jobStatus": row["status"], "jobErrorCode": row["errorCode"],
                  "frozenPlanItems": len(plan["items"]),
                  "blockingInstances": blocking,
                  "precondition": "no managed instance existed yet: the drill ran before the "
                                  "project's first deployment, the state the API requires "
                                  "(cleanup refuses to plan while any instance is not stopped)",
                  "cacheDirectory": display_path(cache_dir),
                  "cacheFilesBefore": before_files, "cacheFilesAfter": after_files,
                  "deletedNothing": True}
        self.save_step("cleanup", record)
        self.log(f"cleanup frozen honestly: plan {plan_id} -> job {job_id} "
                 f"{row['status']}/{row['errorCode']} with zero deletions")

    # ------------------------------------------------------------------ AI rounds

    def ai_call(self, session, project_id, prompt, expect):
        body = {"projectId": project_id, "prompt": prompt}
        started = time.monotonic()
        status, payload, _ = session.call("POST", "/api/v1/ai/explanations", body, expect=expect)
        return status, payload, round((time.monotonic() - started) * 1000)

    def run_ai_fail_closed(self):
        """No provider key is configured: every explanation must fail closed with 503."""
        self.require("seed")
        seed = self.load_step("seed")
        session = self.ensure_session(MAINTAINER_USERNAMES[0], self.creds["TRIAL_USER_PASSWORD"])
        status, payload, latency = self.ai_call(
            session, seed["projectId"], "演练请求：请概括最近一次任务的状态与下一步排查建议。", expect=503)
        if (payload or {}).get("code") != "SERVICE_UNAVAILABLE":
            raise SystemExit(f"the keyless explanation failed with {(payload or {}).get('code')}")
        record = {"status": status, "code": payload["code"], "latencyMs": latency,
                  "providerConfigured": False}
        self.save_step("ai-fail-closed", record)
        self.log(f"AI fail-closed verified: {status} {payload['code']} in {latency} ms")
        return record

    def restart_api_with_stub(self):
        """Starts the local stub upstream and restarts the API against it.

        Sessions live in the API process, so a restart drops them: every identity logs in
        again afterwards (still one login per identity per phase)."""
        self.stop_process("api")
        self.start_stub()
        self.start_api(ai_stub=True)
        self.sessions = {}
        self.ensure_session(ADMIN_USERNAME, self.creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"])
        for username in (*MAINTAINER_USERNAMES, VIEWER_USERNAME):
            self.ensure_session(username, self.creds["TRIAL_USER_PASSWORD"])
        self.log(f"API restarted against the stub upstream; {len(self.sessions)} sessions re-established")

    def run_ai_stub_round(self):
        """With the stub configured, one real round trip must answer 200 with a bounded reply."""
        self.require("seed")
        seed = self.load_step("seed")
        session = self.ensure_session(MAINTAINER_USERNAMES[0], self.creds["TRIAL_USER_PASSWORD"])
        calls_before = self.stub_call_count()
        status, payload, latency = self.ai_call(
            session, seed["projectId"], "演练请求：给出排查步骤（桩上游）。", expect=200)
        text = (payload or {}).get("text") or ""
        if STUB_AI_REPLY not in text:
            raise SystemExit(f"the stubbed reply does not carry the stub text: {text[:200]}")
        if not (payload or {}).get("traceId"):
            raise SystemExit("the explanation carries no traceId")
        calls_after = self.stub_call_count()
        if calls_after <= calls_before:
            raise SystemExit("the stub upstream was never called: the answer is not a real round trip")
        record = {"status": status, "latencyMs": latency, "replyChars": len(text),
                  "traceId": payload["traceId"], "stubCallsBefore": calls_before,
                  "stubCallsAfter": calls_after, "stubPath": "local ThreadingHTTPServer",
                  "provider": "stub (not a real provider)"}
        self.save_step("ai-stub", record)
        self.log(f"AI stub round trip verified: {status} in {latency} ms, "
                 f"stub calls {calls_before} -> {calls_after}")
        return record

    # ------------------------------------------------------------------ backup

    def make_backup(self):
        """A real verified backup set through tools/apphub-backup.py; its consistency point
        feeds the window's backup-age samples (full restore proof is P6-06's scope)."""
        self.require("seed")
        stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
        environment = self.environment()
        environment.update({
            "MYSQL_PWD": self.creds["MYSQL_ROOT_PASSWORD"],
            "TRIAL_SECRET_VALUE": self.creds["TRIAL_SECRET_VALUE"],
            "APPHUB_SECRET_MASTER_KEY": self.creds["APPHUB_SECRET_MASTER_KEY"],
        })
        create = subprocess.run(
            [sys.executable, str(BACKUP_TOOL), "create",
             "--backup-dir", str(self.backup_dir), "--stamp", stamp,
             "--dump-via", f"docker:{MYSQL_CONTAINER}",
             "--db-name", DB_NAME, "--db-user", "root", "--db-password-env", "MYSQL_PWD",
             "--secrets-dir", str(self.shared / "secrets"),
             "--configs-dir", str(self.shared / "configs"),
             "--artifacts-dir", str(self.shared / "artifacts"),
             "--logs-dir", str(self.shared / "logs"),
             "--forbid-value-env", "TRIAL_SECRET_VALUE",
             "--forbid-value-env", "APPHUB_SECRET_MASTER_KEY"],
            cwd=ROOT, capture_output=True, text=True, env=environment, timeout=600)
        if create.returncode != 0:
            raise SystemExit("the backup tool refused (exit "
                             f"{create.returncode}): {(create.stderr or create.stdout).strip()[-500:]}")
        created = json.loads(create.stdout)
        if created.get("status") != "passed":
            raise SystemExit(f"the backup set did not pass its own checks: {created.get('problems')}")
        verify = subprocess.run([sys.executable, str(BACKUP_TOOL), "verify",
                                 "--backup", created["setDirectory"]],
                                cwd=ROOT, capture_output=True, text=True, env=environment, timeout=600)
        verify_summary = json.loads(verify.stdout) if verify.stdout.strip() else {"status": "failed"}
        if verify.returncode != 0 or verify_summary.get("status") != "passed":
            raise SystemExit(f"backup verify failed: {verify_summary}")
        manifest = json.loads((Path(created["setDirectory"]) / "manifest.json").read_text())
        record = {"stamp": created["stamp"], "setDirectory": created["setDirectory"],
                  "status": created["status"], "verifyStatus": verify_summary["status"],
                  "consistencyPointUtc": manifest["consistencyPoint"]["dumpFinishedUtc"],
                  "dumpBytes": created["dumpBytes"], "fileCounts": created.get("fileCounts"),
                  "keySeparationClean": bool(created.get("keySeparation", {}).get("absent"))}
        if not record["keySeparationClean"]:
            raise SystemExit("the backup key-separation scan found credential markers")
        self.save_step("backup", record)
        self.log(f"backup {stamp} created and verified "
                 f"({record['dumpBytes']} dump bytes, files {record['fileCounts']})")
        return record

    # ------------------------------------------------------------------ browser UI tour

    def run_ui_tour(self):
        """The confirmed browser tour over the vite surface: seven Playwright cases that walk
        the portal, the detail surfaces, the controlled-task submission, the AI panel, the
        viewer scope and the browser request surface (screenshots under the state directory).

        The guard is the lesson of the 2026-09-16 rehearsal (the vite process was killed
        silently by an external user-land process before the tour). The API and the surface are
        probed for real; a dead surface is relaunched once and the death is recorded in the tour
        record - the seven assertions never change, and the record never hides the relaunch."""
        if not PLAYWRIGHT_CONFIG.is_file():
            raise SystemExit(f"{PLAYWRIGHT_CONFIG.name} is missing; the UI tour cannot run")
        if not self.probe_http(f"http://127.0.0.1:{self.api_port}/api/v1/auth/csrf"):
            raise SystemExit("the API is not answering before the UI tour; the tour needs a live "
                             "backend (inspect api.log, then rerun the drill)")
        surface = self.web_status()
        relaunch = None
        if not surface["httpOk"]:
            relaunch = {"previousPid": surface["pid"], "previousState": surface["pidState"],
                        "previousLogTail": self.tail(self.state / "web.log"),
                        "reason": "the vite surface stopped answering between 'up' and the tour; "
                                  "relaunched so the seven assertions run against a live surface"}
            self.log(f"the web surface is not answering before the tour "
                     f"(pid {surface['pid']}, state {surface['pidState']}); relaunching it")
            self.start_web()
            surface = self.web_status()
            if not surface["httpOk"]:
                raise SystemExit(f"the relaunched web surface still does not answer "
                                 f"(pid {surface['pid']}, state {surface['pidState']}); "
                                 "inspect web.log")
        environment = self.environment()
        environment.update({
            "APPHUB_E2E_BASE_URL": f"http://127.0.0.1:{self.web_port}",
            "APPHUB_P702_STATE_DIR": str(self.state),
            "TRIAL_ADMIN_USERNAME": ADMIN_USERNAME,
            "TRIAL_ADMIN_PASSWORD": self.creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"],
            "TRIAL_MAINT_USERNAME": MAINTAINER_USERNAMES[0],
            "TRIAL_MAINT_PASSWORD": self.creds["TRIAL_USER_PASSWORD"],
            "TRIAL_VIEWER_USERNAME": VIEWER_USERNAME,
            "TRIAL_VIEWER_PASSWORD": self.creds["TRIAL_USER_PASSWORD"],
        })
        log_path = self.state / "playwright.log"
        self.log("running the browser UI tour (playwright, e2e-trial, 7 cases)")
        with open(log_path, "w") as sink:
            result = subprocess.run(["npx", "playwright", "test", "--config", str(PLAYWRIGHT_CONFIG)],
                                    cwd=ROOT, stdout=sink, stderr=subprocess.STDOUT, env=environment,
                                    timeout=1200)
        junit_path = self.state / "playwright-junit.xml"
        summary = {"tests": 0, "failures": 0, "errors": 0, "skipped": 0, "cases": []}
        if junit_path.is_file():
            # The JUnit file is produced by this drill's own Playwright run inside the state
            # directory; it is not untrusted input (same parser as collect-test-evidence.py).
            root = ET.parse(junit_path).getroot()
            suites = [root] if root.tag == "testsuite" else list(root)
            for suite in suites:
                for attribute in ("tests", "failures", "errors", "skipped"):
                    summary[attribute] += int(suite.get(attribute, 0) or 0)
                for case in suite.iter("testcase"):
                    entry = {"name": case.get("name")}
                    if case.find("failure") is not None or case.find("error") is not None:
                        entry["failed"] = True
                    summary["cases"].append(entry)
        record = {"exitCode": result.returncode, "junit": summary,
                  "logTail": self.tail(log_path, 40),
                  "shotsDirectory": str(self.shots),
                  "webSurface": {"url": surface["url"], "pid": surface["pid"],
                                 "pidState": surface["pidState"], "relaunch": relaunch}}
        if result.returncode != 0:
            raise SystemExit(f"the browser UI tour failed (exit {result.returncode}); "
                             f"see {display_path(log_path)}")
        if summary["tests"] == 0 or summary["failures"] or summary["errors"]:
            raise SystemExit(f"the UI tour JUnit does not prove a clean run: {summary}")
        self.save_step("ui-tour", record)
        self.log(f"UI tour passed: {summary['tests']} cases, 0 failures "
                 f"(screenshots under {display_path(self.shots)})")
        return record

    # ------------------------------------------------------------------ observation window

    # The window's backup-age bound: a sample older than this fails the exit criteria. One hour
    # covers the whole rehearsal (create -> verify -> window) without hiding a stale store.
    BACKUP_AGE_LIMIT_SECONDS = 3600

    def backup_age_seconds(self):
        """Seconds since the newest backup set's consistency point; None before any backup exists."""
        manifests = sorted(self.backup_dir.glob("*/manifest.json"),
                           key=lambda path: path.stat().st_mtime)
        if not manifests:
            return None
        manifest = json.loads(manifests[-1].read_text())
        finished = (manifest.get("consistencyPoint") or {}).get("dumpFinishedUtc")
        if not finished:
            return None
        return seconds_between(finished, utc_now())

    def http_counters(self):
        """Cumulative response counters per status class, straight from the scrape endpoint."""
        try:
            with urllib.request.urlopen(
                    urllib.request.Request(f"http://127.0.0.1:{self.api_port}/actuator/prometheus"),
                    timeout=10) as response:
                return parse_prometheus_counters(response.read().decode(errors="replace"))
        except (urllib.error.URLError, TimeoutError, ConnectionError, OSError) as error:
            return {"error": f"{type(error).__name__}: {str(error)[:200]}"}

    def sample_state(self):
        """One window sample: the job and runner counters in a single SQL round trip, the API's own
        response counters, the deployed target's health, the backup age and the free disk space.

        Every part fails into an explicit marker instead of a silent default, so a sample that
        could not be taken can never read as a healthy one."""
        sample = {"atUtc": utc_now()}
        try:
            fields = self.sql(
                "SELECT "
                "(SELECT COUNT(*) FROM execution_jobs WHERE status = 'QUEUED'), "
                "(SELECT COALESCE(TIMESTAMPDIFF(SECOND, MIN(created_at), CURRENT_TIMESTAMP(6)), 0) "
                "FROM execution_jobs WHERE status = 'QUEUED'), "
                "(SELECT COUNT(*) FROM execution_jobs WHERE status = 'RUNNING'), "
                "(SELECT COUNT(*) FROM execution_jobs WHERE status = 'UNKNOWN'), "
                "(SELECT COUNT(*) FROM execution_jobs WHERE status = 'UNKNOWN' "
                "AND error_code = 'LEASE_EXPIRED'), "
                f"(SELECT COALESCE(TIMESTAMPDIFF(SECOND, MAX(heartbeat_at), CURRENT_TIMESTAMP(6)), -1) "
                f"FROM runner_instances WHERE identity_key = '{RUNNER_IDENTITY}'), "
                "(SELECT COUNT(*) FROM execution_jobs)",
                database=DB_NAME).splitlines()[0].split("\t")
            sample.update({
                "queueDepth": int(fields[0]),
                "oldestQueuedAgeSeconds": int(fields[1]),
                "runningNow": int(fields[2]),
                "unknownTotal": int(fields[3]),
                "leaseExpiredTotal": int(fields[4]),
                "heartbeatAgeSeconds": int(fields[5]),
                "jobsTotal": int(fields[6]),
            })
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired, IndexError, ValueError) as error:
            sample["databaseError"] = f"{type(error).__name__}: {str(error)[:200]}"
        sample["httpCounters"] = self.http_counters()
        try:
            with urllib.request.urlopen(urllib.request.Request(
                    f"http://127.0.0.1:{TARGET_PORT}{TARGET_HEALTH_PATH}"), timeout=5) as response:
                sample["targetHealth"] = response.status
        except (urllib.error.URLError, TimeoutError, ConnectionError, OSError) as error:
            sample["targetHealth"] = None
            sample["targetHealthError"] = type(error).__name__
        try:
            sample["backupAgeSeconds"] = self.backup_age_seconds()
        except (OSError, json.JSONDecodeError) as error:
            sample["backupAgeSeconds"] = None
            sample["backupAgeError"] = type(error).__name__
        sample["diskFreeBytes"] = shutil.disk_usage(str(self.state)).free
        return sample

    def observe(self):
        """The confirmed 30-minute observation window: 31 one-minute samples of the live stack.

        Every round carries real traffic - one bounded command waited to its terminal state with
        its log read, plus reads from all three roles - the release flow publishes v3 in round 0
        and is polled to its terminal state, and every fifth round asks the AI stub. The window's
        exit criteria are evaluated in evidence(); a failing round stops the run with the stack
        still up for inspection."""
        self.require("seed")
        self.require("backup")
        self.creds = read_creds(self.creds_path)
        seed = self.load_step("seed")
        project_id = seed["projectId"]
        target_id = seed["targetId"]
        config_version_id = seed["configVersionId"]
        task = seed["scripts"]["task"]

        maint1 = self.ensure_session(MAINTAINER_USERNAMES[0], self.creds["TRIAL_USER_PASSWORD"])
        maint2 = self.ensure_session(MAINTAINER_USERNAMES[1], self.creds["TRIAL_USER_PASSWORD"])
        viewer = self.ensure_session(VIEWER_USERNAME, self.creds["TRIAL_USER_PASSWORD"])
        admin = self.ensure_session(ADMIN_USERNAME, self.creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"])

        samples = []
        rounds = []
        deploy_job = None
        deploy_record = None
        window_start_utc = utc_now()
        window_origin = time.monotonic()
        self.log(f"observation window opens: {self.observation_minutes} minutes, "
                 f"{self.observation_minutes + 1} samples, one per minute")
        for round_index in range(self.observation_minutes + 1):
            due = window_origin + round_index * SAMPLE_INTERVAL_SECONDS
            delay = due - time.monotonic()
            if delay > 0:
                time.sleep(delay)
            sample = self.sample_state()
            samples.append(sample)
            entry = {"round": round_index, "sampleAtUtc": sample["atUtc"]}

            if round_index == 1:
                # The window's own sign-in: a session created fresh inside the observation period.
                fresh = ApiSession(f"http://127.0.0.1:{self.api_port}")
                fresh.login(MAINTAINER_USERNAMES[1], self.creds["TRIAL_USER_PASSWORD"])
                entry["login"] = {"actor": MAINTAINER_USERNAMES[1], "status": 200}

            status, accepted, _ = maint1.call(
                "POST", f"/api/v1/projects/{project_id}/commands",
                {"scriptId": task["id"], "scriptVersionId": task["versionId"],
                 "configVersionId": None, "parameters": {}},
                {"Idempotency-Key": f"p702-window-task-{round_index}"}, expect=202)
            job_id = accepted["jobId"]
            task_row = self.wait_job(maint1, job_id, f"window task r{round_index}", 120)
            if task_row["status"] != "SUCCEEDED":
                raise SystemExit(f"round {round_index}: the window task ended "
                                 f"{task_row['status']}/{task_row['errorCode']}")
            logs = self.read_job_logs(maint1, job_id)
            if logs["bytes"] <= 0:
                raise SystemExit(f"round {round_index}: the window task produced no log output")
            entry["task"] = {"jobId": job_id, "status": task_row["status"], "logBytes": logs["bytes"]}

            if round_index == 0:
                deploy_job = self.submit_deploy(maint1, project_id, target_id, config_version_id,
                                                "v3", "p702-window-deploy-v3")
                entry["deploy"] = {"action": "submit", "jobId": deploy_job}
            if deploy_job is not None and deploy_record is None:
                row = self.job_row(deploy_job)
                if row["status"] in JOB_TERMINAL:
                    if row["status"] != "SUCCEEDED":
                        raise SystemExit(f"the window deploy v3 ended "
                                         f"{row['status']}/{row['errorCode']}")
                    deployment = self.deployment_view(maint1, project_id, deploy_job)
                    if deployment is None or (deployment.get("release") or {}).get("version") != "v3":
                        raise SystemExit(f"deploy v3 did not publish release v3: {deployment}")
                    if self.active_release_id(maint1, project_id, target_id) != deployment["releaseId"]:
                        raise SystemExit("the active pointer did not move to release v3")
                    self.wait_http(f"http://127.0.0.1:{TARGET_PORT}{TARGET_HEALTH_PATH}",
                                   "the v3 launcher", 60)
                    deploy_record = {"jobId": deploy_job, "releaseId": deployment["releaseId"],
                                     "status": row["status"], "observedRound": round_index}
                    entry["deploy"] = {"action": "terminal", "jobId": deploy_job,
                                       "status": row["status"], "releaseId": deployment["releaseId"],
                                       "observedRound": round_index}

            status, _, _ = maint2.call("GET", f"/api/v1/projects/{project_id}", expect=200)
            status, _, _ = viewer.call("GET", f"/api/v1/jobs?projectId={project_id}&size=5", expect=200)
            status, _, _ = admin.call("GET", "/api/v1/projects?size=50", expect=200)
            entry["reads"] = {"maintainer2": 200, "viewer": 200, "admin": 200}

            if round_index % 5 == 0:
                status, payload, latency = self.ai_call(
                    maint1, project_id,
                    f"观察窗第 {round_index} 分钟：请概括当前队列状态与下一步核查建议。", expect=200)
                if STUB_AI_REPLY not in ((payload or {}).get("text") or ""):
                    raise SystemExit(f"round {round_index}: the AI stub round lost its stub text")
                entry["ai"] = {"status": status, "latencyMs": latency}
            rounds.append(entry)
            self.log(f"window r{round_index:02d}: queue {sample.get('queueDepth')} running "
                     f"{sample.get('runningNow')} unknown {sample.get('unknownTotal')} "
                     f"heartbeat {sample.get('heartbeatAgeSeconds')}s target {sample.get('targetHealth')} "
                     f"task {task_row['status']}")

        if deploy_record is None:
            raise SystemExit("the window never observed the v3 release reach a terminal state")
        five_xx = [s.get("httpCounters", {}).get("5xx") for s in samples]
        baseline_5xx = five_xx[0] or 0.0
        final_5xx = five_xx[-1] or 0.0
        unknown_series = [s["unknownTotal"] for s in samples if "unknownTotal" in s]
        lease_series = [s["leaseExpiredTotal"] for s in samples if "leaseExpiredTotal" in s]
        record = {
            "confirmedWindowMinutes": self.observation_minutes,
            "sampleIntervalSeconds": SAMPLE_INTERVAL_SECONDS,
            "startUtc": window_start_utc,
            "endUtc": samples[-1]["atUtc"],
            "durationSeconds": int(time.monotonic() - window_origin),
            "http5xx": {"baseline": baseline_5xx, "final": final_5xx,
                        "delta": int(final_5xx - baseline_5xx)},
            "unknownDelta": (unknown_series[-1] - unknown_series[0]) if unknown_series else None,
            "leaseExpiredDelta": (lease_series[-1] - lease_series[0]) if lease_series else None,
            "deployV3": deploy_record,
            "rounds": rounds,
            "samples": samples,
        }
        self.save_step("observe", record)
        self.log(f"observation window closed: {record['durationSeconds']} s, "
                 f"5xx delta {record['http5xx']['delta']}, unknown delta {record['unknownDelta']}, "
                 f"lost-lease delta {record['leaseExpiredDelta']}")
        return record

    # ------------------------------------------------------------------ evidence

    def evidence(self):
        """The gate record: every confirmed flow's execution record distilled into checks, plus
        the parameters confirmed before execution.

        The file is never written when a throwaway credential value would leak into it. A failing
        verdict is written as it stands and then reported - never softened into a pass."""
        self.creds = read_creds(self.creds_path) if self.creds_path.is_file() else {}
        up = self.load_step("up")
        seed = self.load_step("seed")
        flows = self.load_step("flows")
        matrix = self.load_step("matrix")
        cleanup = self.load_step("cleanup")
        ai_fail = self.load_step("ai-fail-closed")
        ai_stub = self.load_step("ai-stub")
        tour = self.load_step("ui-tour")
        tour_relaunch = (tour.get("webSurface") or {}).get("relaunch")
        backup = self.load_step("backup")
        window = self.load_step("observe")
        samples = window["samples"]
        rounds = window["rounds"]
        minutes = window["confirmedWindowMinutes"]

        scrape_errors = [counter["error"] for counter in
                         (sample.get("httpCounters", {}) for sample in samples) if "error" in counter]
        five_xx = [sample.get("httpCounters", {}).get("5xx") for sample in samples]
        baseline_5xx = five_xx[0] or 0.0
        final_5xx = five_xx[-1] or 0.0
        five_xx_delta = int(final_5xx - baseline_5xx)
        unknown_series = [sample["unknownTotal"] for sample in samples if "unknownTotal" in sample]
        lease_series = [sample["leaseExpiredTotal"] for sample in samples
                        if "leaseExpiredTotal" in sample]
        heartbeats = [age for age in (sample.get("heartbeatAgeSeconds") for sample in samples)
                      if age is not None]
        targets = [sample.get("targetHealth") for sample in samples]
        backup_ages = [age for age in (sample.get("backupAgeSeconds") for sample in samples)
                       if age is not None]
        db_errors = [sample["databaseError"] for sample in samples if sample.get("databaseError")]

        alerting_path = ROOT / "docs/evidence/P6/monitor-alert-drill.json"
        alerting_sha = sha256_file(alerting_path) if alerting_path.is_file() else None

        checks = [
            {"name": "isolated stack on the container engine (mysql:8.4, throwaway loopback ports)",
             "passed": bool(up["engine"]) and up["database"]["migration"]["exitCode"] == 0,
             "detail": f"{up['engine']}; {up['mysqlPublished']}; api 127.0.0.1:{up['apiPort']}, "
                       f"web 127.0.0.1:{up['webPort']}, deploy target 127.0.0.1:{up['targetPort']}"},
            {"name": "schema migrated through the production SchemaMigrator entry point",
             "passed": up["database"]["migration"]["exitCode"] == 0,
             "detail": f"migrate exit {up['database']['migration']['exitCode']}; {up['database']['grants']}; "
                       f"Flyway in the API: {up['database']['flywayInApi']}"},
            {"name": "trial scope exactly as confirmed: four accounts in three roles",
             "passed": len(seed["memberships"]) == 3
                       and sorted(member["role"] for member in seed["memberships"])
                       == ["MAINTAINER", "MAINTAINER", "VIEWER"],
             "detail": f"admin {seed['accounts']['admin']}; maintainers "
                       f"{seed['accounts']['maintainers']} with {list(MAINTAINER_CAPABILITIES)}; "
                       f"viewer {seed['accounts']['viewer']} with no capabilities"},
            {"name": "key flows exercised live: login, command with logs, deploy v1 -> v2, rollback v1",
             "passed": flows["task"]["status"] == "SUCCEEDED" and flows["task"]["logs"]["bytes"] > 0
                       and flows["deployV1"]["status"] == "SUCCEEDED"
                       and flows["deployV2"]["status"] == "SUCCEEDED"
                       and flows["rollbackV1"]["status"] == "SUCCEEDED",
             "detail": f"task {flows['task']['jobId']} SUCCEEDED with {flows['task']['logs']['bytes']} "
                       f"log bytes; deploy v1 {flows['deployV1']['jobId']} -> v2 "
                       f"{flows['deployV2']['jobId']} -> rollback {flows['rollbackV1']['jobId']}"},
            {"name": "authorization matrix: maintainer positives, five viewer refusals with zero side effects",
             "passed": len(matrix["negatives"]) == 5
                       and all(refusal["status"] == 403 for refusal in matrix["negatives"])
                       and all(all(value == 0 for value in refusal["sideEffectDelta"].values())
                               for refusal in matrix["negatives"]),
             "detail": f"{len(matrix['positives'])} positives; refusals: "
                       + "; ".join(f"{refusal['status']} {refusal['action']}"
                                   for refusal in matrix["negatives"])},
            {"name": "cleanup drill freezes honestly: UNKNOWN / RUNNER_TYPE_UNSUPPORTED with zero deletions",
             "passed": cleanup["jobStatus"] == "UNKNOWN"
                       and cleanup["jobErrorCode"] == "RUNNER_TYPE_UNSUPPORTED"
                       and cleanup["deletedNothing"]
                       and cleanup["blockingInstances"] == 0
                       and cleanup["cacheFilesBefore"] == cleanup["cacheFilesAfter"],
             "detail": f"plan {cleanup['planId']} -> job {cleanup['jobId']}; "
                       f"{cleanup['frozenPlanItems']} frozen items; "
                       f"{len(cleanup['cacheFilesBefore'])} cache files unchanged; "
                       f"ran before the first deployment with {cleanup['blockingInstances']} "
                       "unstopped managed instance(s) in the way"},
            {"name": "AI fails closed without a provider key (503 SERVICE_UNAVAILABLE)",
             "passed": ai_fail["status"] == 503 and ai_fail["code"] == "SERVICE_UNAVAILABLE",
             "detail": f"HTTP {ai_fail['status']} {ai_fail['code']} in {ai_fail['latencyMs']} ms "
                       f"(provider configured: {ai_fail['providerConfigured']})"},
            {"name": "AI round trip against the confirmed local stub upstream (stub, not a real provider)",
             "passed": ai_stub["status"] == 200 and ai_stub["stubCallsAfter"] > ai_stub["stubCallsBefore"]
                       and bool(ai_stub["traceId"]),
             "detail": f"HTTP {ai_stub['status']} in {ai_stub['latencyMs']} ms; stub calls "
                       f"{ai_stub['stubCallsBefore']} -> {ai_stub['stubCallsAfter']}; "
                       f"trace {ai_stub['traceId']}"},
            {"name": "verified backup set created mid-rehearsal (restore proof stays P6-06 / P7-04)",
             "passed": backup["status"] == "passed" and backup["verifyStatus"] == "passed"
                       and backup["keySeparationClean"],
             "detail": f"{backup['stamp']}: {backup['dumpBytes']} dump bytes, "
                       f"files {backup['fileCounts']}, key separation clean, "
                       f"consistency point {backup['consistencyPointUtc']}"},
            {"name": "browser tour over the vite surface: seven Playwright cases, zero failures",
             "passed": tour["exitCode"] == 0 and tour["junit"]["tests"] == 7
                       and tour["junit"]["failures"] == 0 and tour["junit"]["errors"] == 0,
             "detail": f"{tour['junit']['tests']} cases, {tour['junit']['failures']} failures, "
                       f"{tour['junit']['errors']} errors; screenshots under {tour['shotsDirectory']}"
                       + (f"; the vite surface was relaunched before the tour (previous pid "
                          f"{tour_relaunch['previousPid']} {tour_relaunch['previousState']}) - "
                          "recorded, not hidden" if tour_relaunch else "")},
            {"name": f"observation window ran the confirmed length: {minutes} minutes",
             "passed": len(samples) == minutes + 1 and window["durationSeconds"] >= minutes * 60,
             "detail": f"{len(samples)} samples, {window['durationSeconds']} s monotonic from "
                       f"{window['startUtc']} to {window['endUtc']}"},
            {"name": "zero new 5xx responses inside the window (baseline sampled before the window)",
             "passed": not scrape_errors and five_xx_delta <= 0 and len(five_xx) == len(samples),
             "detail": f"5xx counters {baseline_5xx} -> {final_5xx} (delta {five_xx_delta}); "
                       f"scrape reachable on every sample: {not scrape_errors}"},
            {"name": "zero lost leases inside the window",
             "passed": bool(lease_series) and lease_series[-1] - lease_series[0] == 0,
             "detail": f"LEASE_EXPIRED total {lease_series[0]} -> {lease_series[-1]}"},
            {"name": "zero newly frozen jobs inside the window",
             "passed": bool(unknown_series) and unknown_series[-1] - unknown_series[0] == 0,
             "detail": f"UNKNOWN total {unknown_series[0]} -> {unknown_series[-1]} "
                       "(the cleanup freeze predates the window)"},
            {"name": "runner heartbeat stayed fresh on every sample",
             "passed": len(heartbeats) == len(samples)
                       and all(0 <= age < HEARTBEAT_FRESH_SECONDS for age in heartbeats),
             "detail": f"heartbeat age {min(heartbeats)}..{max(heartbeats)} s < "
                       f"{HEARTBEAT_FRESH_SECONDS} s on {len(heartbeats)} samples"},
            {"name": "database reachable on every sample",
             "passed": not db_errors and len(unknown_series) == len(samples),
             "detail": f"{len(db_errors)} failed samples of {len(samples)}"},
            {"name": "operation stream inside the window: one bounded command per round to its "
                     "terminal state with its log read",
             "passed": len(rounds) == minutes + 1
                       and all(entry["task"]["status"] == "SUCCEEDED" and entry["task"]["logBytes"] > 0
                               for entry in rounds),
             "detail": f"{len(rounds)} rounds; every round submitted a command and read its logs; "
                       f"AI rounds: {len([entry for entry in rounds if 'ai' in entry])}"},
            {"name": "release flow completed inside the window: deploy v3 published and target healthy",
             "passed": bool(window["deployV3"]) and window["deployV3"]["status"] == "SUCCEEDED",
             "detail": f"deploy v3 job {window['deployV3']['jobId']} release "
                       f"{window['deployV3']['releaseId']} observed in round "
                       f"{window['deployV3']['observedRound']}"},
            {"name": "deployed target answered its health path on every sample",
             "passed": bool(targets) and all(status == 200 for status in targets),
             "detail": f"GET 127.0.0.1:{TARGET_PORT}{TARGET_HEALTH_PATH} -> {sorted(set(targets))}"},
            {"name": "backup age stayed inside the confirmed bound on every sample",
             "passed": len(backup_ages) == len(samples)
                       and all(age < self.BACKUP_AGE_LIMIT_SECONDS for age in backup_ages),
             "detail": f"backup age {min(backup_ages)}..{max(backup_ages)} s < "
                       f"{self.BACKUP_AGE_LIMIT_SECONDS} s on {len(backup_ages)} samples"},
            {"name": "alerting surface reuses the proven P6-04 delivery and inhibition "
                     "(production wiring stays G6)",
             "passed": alerting_sha is not None,
             "detail": f"docs/evidence/P6/monitor-alert-drill.json sha256:{alerting_sha}"},
        ]

        payload = {
            "id": "P7-02",
            "title": "isolated rehearsal and approved multi-user trial run",
            "recordedAtUtc": utc_now(),
            "verdict": "pending",
            "confirmedBeforeExecution": {
                "source": "user confirmation before execution (this session, three parameters)",
                "trialScope": "4 accounts / 3 roles: admin x1, maintainer x2 "
                              "(MAINTAINER + DEPLOY_NONPROD/SECRET_USE/CLEANUP), viewer x1 "
                              "(VIEWER, no capabilities)",
                "observationWindow": f"{minutes} minutes, one sample per minute ({minutes + 1} samples)",
                "exitCriteria": "template baseline: zero new 5xx, zero lost leases, zero newly "
                                "frozen jobs, continuous runner heartbeat, database reachable "
                                "throughout, key flows (login / submit / publish / log read) "
                                "exercised live inside the window, alerting surface reuses the "
                                "P6-04 proven delivery and suppression",
            },
            "environment": {
                "engine": up["engine"],
                "mysql": up["mysqlPublished"],
                "api": f"127.0.0.1:{up['apiPort']}",
                "web": f"127.0.0.1:{up['webPort']}",
                "aiStub": f"127.0.0.1:{up['stubPort']}",
                "deployTarget": f"127.0.0.1:{up['targetPort']}",
                "aiProvider": "local Gemini-protocol stub (not a real provider); the keyless mode "
                              "was proven fail-closed before the controlled restart",
                "stateDirectory": up["stateDirectory"],
            },
            "checks": checks,
            "window": {
                "startUtc": window["startUtc"], "endUtc": window["endUtc"],
                "durationSeconds": window["durationSeconds"], "sampleCount": len(samples),
                "http5xx": window["http5xx"],
                "unknownDelta": window["unknownDelta"],
                "leaseExpiredDelta": window["leaseExpiredDelta"],
                "deployV3": window["deployV3"],
                "samples": samples,
            },
            "references": {
                "steps": sorted(path.name for path in self.steps.glob("*.json")),
                "alerting": {"path": "docs/evidence/P6/monitor-alert-drill.json",
                             "sha256": alerting_sha},
                "restoreDrill": {"path": "docs/evidence/P6/restore-drill.json"},
                "playwrightJunit": f"{display_path(self.state)}/playwright-junit.xml",
                "uiTourScreenshots": tour["shotsDirectory"],
            },
        }
        text = json.dumps(payload, ensure_ascii=False)
        leaks = credential_leaks(self.creds, text)
        checks.append({"name": "credential scan over this record",
                       "passed": not leaks,
                       "detail": "no value from the throwaway creds.env appears in this record"
                                 if not leaks else f"credential values found: {leaks}"})
        if leaks:
            raise SystemExit(f"refusing to write the evidence: credential values found ({leaks})")
        passed = all(check["passed"] for check in checks)
        payload["verdict"] = "pass" if passed else "fail"
        EVIDENCE_PATH.parent.mkdir(parents=True, exist_ok=True)
        EVIDENCE_PATH.write_text(json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True) + "\n")
        self.log(f"evidence written to {display_path(EVIDENCE_PATH)}: "
                 f"verdict {payload['verdict']} "
                 f"({sum(1 for check in checks if check['passed'])}/{len(checks)} checks)")
        if not passed:
            failing = [check["name"] for check in checks if not check["passed"]]
            raise SystemExit(f"the trial verdict is fail; failing checks: {failing}")
        return payload

    # ------------------------------------------------------------------ lifecycle

    def up(self):
        """One bring-up: preflight, throwaway credentials, jars, isolated MySQL, migration through
        the production entry point, two-phase grants, runner registration, then the API process
        (AI fail-closed), the Runner drive loop and the vite web surface."""
        self.preflight()
        if not self.creds_path.is_file():
            write_creds(self.creds_path, generate_creds())
            self.log(f"throwaway credentials written to {display_path(self.creds_path)} (mode 0600)")
        self.creds = read_creds(self.creds_path)
        self.api_jar, self.runner_jar = self.build_jars()
        self.prepare_directories()
        self.mysql_up()
        self.apply_accounts(scope="bootstrap")
        migration = self.migrate()
        self.apply_accounts(scope="full")
        self.register_runner()
        self.start_api(ai_stub=False)
        self.start_runner()
        self.start_web()
        record = {
            "engine": self.engine,
            "mysqlImage": MYSQL_IMAGE,
            "mysqlPublished": f"127.0.0.1:{self.mysql_port} -> 3306 ({MYSQL_CONTAINER})",
            "apiPort": self.api_port,
            "webPort": self.web_port,
            "stubPort": self.stub_port,
            "targetPort": TARGET_PORT,
            "apiJar": self.api_jar.name,
            "runnerJar": self.runner_jar.name,
            "stateDirectory": display_path(self.state),
            "database": {
                "migration": migration,
                "grants": "two-phase from deploy/sql/grants.sql.template (bootstrap before the "
                          "first migration, full after)",
                "flywayInApi": "disabled (APPHUB_FLYWAY_ENABLED=false); the schema arrives "
                               "through SchemaMigrator",
            },
            "runner": {
                "identity": RUNNER_IDENTITY, "registered": True, "driveLoopStarted": True,
                "maxJobsPerPass": 4, "idleIntervalSeconds": 2, "heartbeatIntervalSeconds": 10,
                "leaseTtlSeconds": 30,
            },
            "aiController": "no provider key: every explanation fails closed until the controlled "
                            "stub restart",
        }
        self.save_step("up", record)
        self.log("isolated trial stack is up")
        return record

    def drill(self):
        """The isolated rehearsal of every confirmed flow, in order: seed, the cleanup freeze, key
        flows, authorization matrix, AI fail-closed, the controlled stub restart with the AI round,
        the browser tour and the backup set.

        The cleanup drill runs before the first deployment on purpose: the API refuses a cleanup
        plan while any managed instance is not stopped (cleanup never stops services implicitly,
        and the stop endpoint is contract-planned, not implemented in this release), so the only
        honest rehearsal window is the project's pre-deployment maintenance state."""
        self.require("up")
        self.creds = read_creds(self.creds_path)
        self.seed()
        self.run_cleanup_drill()
        self.run_key_flows()
        self.run_authorization_matrix()
        self.run_ai_fail_closed()
        self.restart_api_with_stub()
        self.run_ai_stub_round()
        self.run_ui_tour()
        self.make_backup()
        self.log("rehearsal complete: every confirmed flow has a real execution record")

    def run(self):
        """up -> drill -> observe -> evidence. Any failure leaves the stack up for inspection;
        'down' stops it."""
        try:
            self.up()
            self.drill()
            self.observe()
            self.evidence()
        except BaseException:
            self.log("the run stopped with an error; the stack is left up for inspection "
                     "(run 'down' to stop it)")
            raise
        self.log("P7-02 trial complete; the stack is left up for inspection (run 'down' to stop it)")


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("command", choices=("preflight", "up", "drill", "observe", "evidence",
                                            "run", "down", "status"))
    arguments = parser.parse_args()
    trial = Trial()
    actions = {
        "preflight": trial.preflight,
        "up": trial.up,
        "drill": trial.drill,
        "observe": trial.observe,
        "evidence": trial.evidence,
        "run": trial.run,
        "down": trial.down,
        "status": trial.status,
    }
    actions[arguments.command]()


if __name__ == "__main__":
    main()
