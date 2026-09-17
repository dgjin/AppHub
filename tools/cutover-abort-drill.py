"""P7-04 cutover abort and writes-present recovery rehearsal (isolated).

cutover.md rehearses two failure branches that must stay separate (G8):

  * B4 (withdrawal branch): after the entrance cut over, if the new system faults while the
    new system provably holds no new writes or side effects, the entrance may be withdrawn
    back to the old system (approval required in production). The new system must keep zero
    residue.
  * B5 (writes-present recovery branch): once the new system holds new writes, the entrance
    must NOT be withdrawn ("不满足「无写入」即不得撤销入口"); instead: freeze writes,
    reconcile, and recover through the new system - a simple switch back to Express would
    orphan the new writes.

This tool rehearses both branches on an isolated loopback stack: MySQL 8.4 in a throwaway
container, the real apphub-api and apphub-runner jars, plus two loopback stand-ins:

  * a legacy stand-in (never the real legacy service): answers the old identity for reads,
    refuses 423 and records every write attempt - the double-write monitor, proven live
    before the rehearsal;
  * an entrance stand-in proxy (per deploy/nginx/apphub.conf the entrance is a single
    same-origin switch; proxy_pass 127.0.0.1:8081): one control call moves its upstream
    between the legacy stand-in and the new stack; every response carries
    X-Apphub-Entrance-Upstream so the serving side is provable from outside.

"Zero new writes / side effects" is measured on a business watermark - every business
entity table (row counts and, where the schema carries one, the aggregate version sum) -
sampled before the cutover, after the read-only traffic, after the withdrawal and after
recovery. Liveness-only activity (SPRING_SESSION, SPRING_SESSION_ATTRIBUTES,
runner_instances heartbeat, audit_events) is recorded as a diagnostic with its delta,
never folded into the business watermark and never hidden.

Ownership boundaries: the real legacy service (127.0.0.1:3000), the development stack
(127.0.0.1:33306 MySQL, :8081 API, :5174 web) and the shared MySQL (127.0.0.1:3306) are
never contacted. Credentials are throwaway, live only in the 0600 creds.env and are
refused in the evidence JSON; probe bodies redact secret-named fields before they can
reach the archive. This rehearsal is not a production cutover, withdrawal or
write-freeze authorization; the approval matrix in cutover.md stays as it is. No file
outside the isolated state directory and docs/evidence/P7/ is written.

Subcommands (resumable: step JSON under .local/p704-cutover/steps):
  preflight  fail closed unless the engine, ports and Java 21 are ready
  up         clean slate: container, bootstrap accounts/grants, SchemaMigrator migrate,
             full grants, API process, runner registration row, Runner drive loop
  drill      seed, then scenario A (zero-write cutover -> abort -> withdrawal, zero residue)
             and scenario B (writes -> refusal of the simple withdrawal -> freeze ->
             reconcile -> recovery through the new system)
  evidence   judge both scenario records and write E/P7/cutover-abort-and-recovery.json
  run        preflight -> up -> drill -> evidence; the stack is left up for inspection
  down       stop API/Runner processes, remove the MySQL container, reset the runtime tree
  status     print container and process state

Environment knobs:
  APPHUB_P704_STATE_DIR      host state root (default .local/p704-cutover)
  APPHUB_P704_API_PORT       loopback API port (default 8089)
  APPHUB_P704_MYSQL_PORT     loopback MySQL port (default 33312)
  APPHUB_P704_LEGACY_PORT    legacy stand-in port (default 9198)
  APPHUB_P704_ENTRANCE_PORT  entrance stand-in proxy port (default 8092)
  APPHUB_P704_SKIP_BUILD     reuse the existing jars instead of running mvnw
  JAVA_HOME                  honoured for mvnw and every process (falls back to .tools/java21)
"""

import argparse
import base64
import hashlib
import http.server
import json
import os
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

# Every control-plane call in this tool targets loopback. On macOS urllib honours the
# system-wide proxy configuration even with no proxy environment variables set, and a
# proxied 502 (someone else's error page, empty body) would silently replace the
# stand-ins' own answers - the whole "which side served this" proof rests on those
# answers being ours. All loopback traffic goes through an explicit no-proxy opener.
LOOPBACK_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))

MYSQL_IMAGE = "mysql:8.4"
MYSQL_CONTAINER = "apphub-p704-mysql"
# The schema keeps the production name: the provisioning path bakes "apphub" into every
# GRANT of grants.sql.template, and this container is a throwaway on its own loopback port.
DB_NAME = "apphub"
DB_ACCOUNTS = ("apphub_migrate", "apphub_api", "apphub_runner")
RUNNER_IDENTITY = "p704-cutover-runner-1"
PROJECT_NAME = "P7-04 Cutover Fixture"
PROJECT_RELATIVE = "p704-cutover-fixture"

ADMIN_USERNAME = "admin"
MAINTAINER_USERNAME = "p704-maint-1"
# The proven MAINTAINER configuration from the P7-02 trial: commands and metadata edits
# work, role checks still refuse a viewer.
MAINTAINER_CAPABILITIES = ("DEPLOY_NONPROD", "SECRET_USE", "CLEANUP")

SCRIPT_TASK = "p704-sleep"
TASK_SECONDS = 2
TAG_VALUES = ("p704-cutover",)
COMMAND_IDEMPOTENCY_KEY = "p704-cutover-write-command"

DEFAULT_API_PORT = 8089
DEFAULT_MYSQL_PORT = 33312
DEFAULT_LEGACY_PORT = 9198
DEFAULT_ENTRANCE_PORT = 8092

UPSTREAM_LEGACY = "legacy"
UPSTREAM_NEW = "new"
ENTRANCE_HEADER = "X-Apphub-Entrance-Upstream"
ENTRANCE_CONTROL_PATH = "/__entrance__/state"
ENTRANCE_SWITCH_PATH = "/__entrance__/upstream"
LEGACY_CONTROL_PATH = "/__legacy__/state"

SCENARIO_A_ID = "scenario-a-withdrawal"
SCENARIO_B_ID = "scenario-b-write-recovery"

HEARTBEAT_FRESH_SECONDS = 60

CRED_KEYS = (
    "MYSQL_ROOT_PASSWORD",
    "APPHUB_MIGRATE_DB_PASSWORD",
    "APPHUB_DB_PASSWORD",
    "APPHUB_RUNNER_DB_PASSWORD",
    "APPHUB_BOOTSTRAP_ADMIN_PASSWORD",
    "APPHUB_SECRET_MASTER_KEY",
    "APPHUB_LOG_CURSOR_KEY",
    "P704_USER_PASSWORD",
)

GRANTS_TEMPLATE = ROOT / "deploy/sql/grants.sql.template"
REGISTRATION_TEMPLATE = ROOT / "deploy/sql/runner-registration.sql.template"
CUTOVER_DOC = ROOT / "docs/cutover.md"
TRIAL_EVIDENCE = ROOT / "docs/evidence/P7/trial-observation.json"

EVIDENCE_PATH = ROOT / "docs/evidence/P7/cutover-abort-and-recovery.json"

# The business watermark: every entity table a user or operator action can write. Row counts
# catch inserts; the aggregate version sum catches in-place updates. Tables that only carry
# liveness (session access times, runner heartbeats, the audit log) are deliberately NOT
# part of it - their deltas are recorded under "diagnostic" instead, never hidden.
WATERMARK_TABLES = (
    ("project_roots", True),
    ("projects", True),
    ("project_members", True),
    ("project_member_capabilities", False),
    ("project_scripts", True),
    ("script_versions", False),
    ("tags", False),
    ("project_tags", False),
    ("user_favorites", False),
    ("portal_configs", True),
    ("project_configs", True),
    ("config_versions", False),
    ("project_secrets", True),
    ("secret_versions", False),
    ("config_version_secret_refs", False),
    ("deployment_targets", True),
    ("cleanup_plans", False),
    ("cleanup_plan_items", False),
    ("execution_jobs", False),
    ("service_instances", True),
    ("releases", False),
    ("deployments", False),
    ("legacy_imports", False),
    ("legacy_project_mappings", False),
    ("legacy_records", False),
    ("app_users", False),
)

DIAGNOSTIC_TABLES = (
    ("SPRING_SESSION", "COALESCE(MAX(LAST_ACCESS_TIME), 0)"),
    ("SPRING_SESSION_ATTRIBUTES", "0"),
    # UNIX_TIMESTAMP(DATETIME(6)) is a DECIMAL carrying microseconds. Left bare it promotes
    # the whole UNION ALL column to scale 6 and every integer row comes back with a
    # ".000000" tail (caught live: 1789603226257.000000); scaled to epoch microseconds and
    # CAST, the column stays integral and lossless.
    ("runner_instances",
     "COALESCE(CAST(UNIX_TIMESTAMP(MAX(heartbeat_at)) * 1000000 AS SIGNED), 0)"),
    ("audit_events", "COALESCE(MAX(id), 0)"),
)

WITHDRAWAL_REFUSED_REASON = (
    "the new system holds business writes from the cutover window; the boundary rule says "
    "the entrance must not be withdrawn once new writes exist - freeze, reconcile and "
    "recover through the new system instead (cutover.md B5)"
)


def utc_now():
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        for chunk in iter(lambda: stream.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def display_path(path):
    """Relative display when the path is under the repository root, absolute otherwise: every
    path in logs and records goes through here, so a custom APPHUB_P704_STATE_DIR outside the
    tree cannot crash the formatting."""
    try:
        return str(Path(path).relative_to(ROOT))
    except ValueError:
        return str(path)


def generate_creds():
    """Throwaway credentials for one rehearsal; only ever written to the 0600 creds.env."""
    return {
        "MYSQL_ROOT_PASSWORD": secrets.token_hex(24),
        "APPHUB_MIGRATE_DB_PASSWORD": secrets.token_hex(24),
        "APPHUB_DB_PASSWORD": secrets.token_hex(24),
        "APPHUB_RUNNER_DB_PASSWORD": secrets.token_hex(24),
        "APPHUB_BOOTSTRAP_ADMIN_PASSWORD": secrets.token_hex(12),
        "APPHUB_SECRET_MASTER_KEY": base64.b64encode(secrets.token_bytes(32)).decode(),
        "APPHUB_LOG_CURSOR_KEY": base64.b64encode(secrets.token_bytes(32)).decode(),
        "P704_USER_PASSWORD": secrets.token_hex(12),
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


def credential_leaks(creds, text):
    """Names of credential values found verbatim in text; empty means the scan is clean."""
    return [key for key in CRED_KEYS if creds.get(key) and creds[key] in text]


def port_is_free(port):
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        probe.settimeout(0.5)
        return probe.connect_ex(("127.0.0.1", port)) != 0


def build_watermark_sql():
    """One UNION ALL statement over the business tables: name, row count, version sum."""
    selects = []
    for table, has_version in WATERMARK_TABLES:
        version_expr = "COALESCE(SUM(version), 0)" if has_version else "0"
        selects.append(f"SELECT '{table}', COUNT(*), {version_expr} FROM {table}")
    return " UNION ALL ".join(selects)


def build_diagnostic_sql():
    """The liveness tables, same three-column shape, recorded apart from the business set."""
    selects = []
    for table, extra in DIAGNOSTIC_TABLES:
        selects.append(f"SELECT '{table}', COUNT(*), {extra} FROM {table}")
    return " UNION ALL ".join(selects)


def parse_watermark_rows(output):
    rows = {}
    for line in output.splitlines():
        fields = line.split("\t")
        if len(fields) != 3:
            raise SystemExit(f"watermark row is not three columns: {line!r}")
        rows[fields[0]] = {"rows": int(fields[1]), "versionSum": int(fields[2])}
    return rows


def business_delta(before, after):
    """Tables whose row count or version sum moved, with the signed delta; empty means the two
    samples are write-identical."""
    if set(before) != set(after):
        raise SystemExit(f"watermark table sets differ: {sorted(set(before) ^ set(after))}")
    return {table: {"rows": after[table]["rows"] - before[table]["rows"],
                    "versionSum": after[table]["versionSum"] - before[table]["versionSum"]}
            for table in before if before[table] != after[table]}


def withdrawal_decision(business_delta_map):
    """The B3/B4 boundary (P7-04): only a provably write-free new system may have its entrance
    withdrawn. Returns (allowed, reason); a non-empty business delta is always refused."""
    changed = {table: delta for table, delta in business_delta_map.items()
               if delta["rows"] or delta["versionSum"]}
    if not changed:
        return True, "no new business writes and no side effects in the new system"
    return False, WITHDRAWAL_REFUSED_REASON


PROBE_SECRET_FIELD_MARKERS = ("token", "secret", "password", "credential")


def redact_probe_body(value, redacted):
    """Secret-named string fields keep their key and lose their value before any probe body
    reaches a step or the evidence. The live CSRF token archived by an earlier version of the
    identity probe was a blocking finding for the repository security scan. Values become
    "[redacted]" - deliberately the scanner's own placeholder vocabulary, so the redaction
    itself can never read as a credential either."""
    if isinstance(value, dict):
        cleaned = {}
        for key, item in value.items():
            if isinstance(item, str) and any(marker in key.lower()
                                             for marker in PROBE_SECRET_FIELD_MARKERS):
                redacted.append(key)
                cleaned[key] = "[redacted]"
            else:
                cleaned[key] = redact_probe_body(item, redacted)
        return cleaned
    if isinstance(value, list):
        return [redact_probe_body(item, redacted) for item in value]
    return value


class LegacyStandInHandler(http.server.BaseHTTPRequestHandler):
    """The frozen old write face as a loopback stand-in: reads answer the legacy identity,
    every write attempt is refused 423 and recorded - the double-write monitor that proves
    the rehearsal never wrote to the legacy side (proven live before the rehearsal)."""

    state = None
    attempts_path = None

    def _state(self):
        return dict(LegacyStandInHandler.state)

    def _answer(self, status, payload, content_type="application/json"):
        data = json.dumps(payload, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _record_write_attempt(self):
        LegacyStandInHandler.state["writeAttempts"] += 1
        if LegacyStandInHandler.attempts_path:
            with open(LegacyStandInHandler.attempts_path, "a") as out:
                out.write(json.dumps({"atUtc": utc_now(), "method": self.command,
                                      "path": self.path}) + "\n")

    def _refuse_write(self):
        self._record_write_attempt()
        self._answer(423, {"code": "WRITE_FACE_FROZEN",
                           "note": "the legacy write face is closed; this write attempt is "
                                   "recorded by the stand-in monitor"})

    def do_GET(self):  # noqa: N802 - http.server API
        if self.path == LEGACY_CONTROL_PATH:
            self._answer(200, self._state())
            return
        LegacyStandInHandler.state["getRequests"] += 1
        self._answer(200, {"system": "legacy-stand-in", "path": self.path,
                           "note": "loopback stand-in for the frozen old system; not the real "
                                   "legacy service"})

    def do_POST(self):  # noqa: N802 - http.server API
        self._refuse_write()

    def do_PUT(self):  # noqa: N802 - http.server API
        self._refuse_write()

    def do_PATCH(self):  # noqa: N802 - http.server API
        self._refuse_write()

    def do_DELETE(self):  # noqa: N802 - http.server API
        self._refuse_write()

    def log_message(self, *args):  # keep the stand-in log quiet; the state dict is the record
        pass


class EntranceHandler(http.server.BaseHTTPRequestHandler):
    """The cutover entrance as a loopback stand-in proxy: one authorized switch moves the
    upstream between the legacy stand-in and the new stack; every proxied response carries
    X-Apphub-Entrance-Upstream, so which side served is provable from outside. When the
    current upstream is unreachable the proxy answers 502 and keeps naming it - a withdrawn
    entrance would instead answer from the legacy stand-in."""

    upstreams = {}
    state = None

    def _state(self):
        return dict(EntranceHandler.state)

    def _answer(self, status, payload):
        data = json.dumps(payload, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header(ENTRANCE_HEADER, EntranceHandler.state["upstream"])
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):  # noqa: N802 - http.server API
        if self.path == ENTRANCE_CONTROL_PATH:
            self._answer(200, self._state())
            return
        self._proxy()

    def do_POST(self):  # noqa: N802 - http.server API
        if self.path == ENTRANCE_SWITCH_PATH:
            self._switch()
            return
        self._proxy()

    def do_PUT(self):  # noqa: N802 - http.server API
        self._proxy()

    def do_PATCH(self):  # noqa: N802 - http.server API
        self._proxy()

    def do_DELETE(self):  # noqa: N802 - http.server API
        self._proxy()

    def _switch(self):
        length = int(self.headers.get("Content-Length", 0))
        body = json.loads(self.rfile.read(length) or b"{}")
        target = body.get("upstream")
        if target not in (UPSTREAM_LEGACY, UPSTREAM_NEW):
            self._answer(400, {"code": "UNKNOWN_UPSTREAM", "got": target})
            return
        previous = EntranceHandler.state["upstream"]
        EntranceHandler.state["upstream"] = target
        EntranceHandler.state["switches"].append(
            {"atUtc": utc_now(), "from": previous, "to": target,
             "reason": str(body.get("reason") or "")})
        self._answer(200, self._state())

    def _proxy(self):
        target = EntranceHandler.state["upstream"]
        base = EntranceHandler.upstreams[target]
        length = int(self.headers.get("Content-Length", 0))
        payload = self.rfile.read(length) if length else None
        request = urllib.request.Request(base + self.path, data=payload, method=self.command)
        for name, value in self.headers.items():
            if name.lower() in ("host", "connection", "content-length", "transfer-encoding",
                                "accept-encoding"):
                continue
            request.add_header(name, value)
        try:
            with LOOPBACK_OPENER.open(request, timeout=15) as response:
                status, body, headers = response.status, response.read(), response.headers
        except urllib.error.HTTPError as error:
            status, body, headers = error.code, error.read(), error.headers
        except (urllib.error.URLError, TimeoutError, ConnectionError, OSError) as error:
            status, body, headers = 502, json.dumps(
                {"code": "ENTRANCE_UPSTREAM_UNAVAILABLE", "upstream": target,
                 "detail": str(error)[:200]}, ensure_ascii=False).encode(), {}
        EntranceHandler.state["requests"][target] += 1
        self.send_response(status)
        content_type = headers.get("Content-Type") if headers else None
        self.send_header("Content-Type", content_type or "application/json")
        etag = headers.get("ETag") if headers else None
        if etag:
            self.send_header("ETag", etag)
        if headers:
            for cookie in headers.get_all("Set-Cookie") or ():
                self.send_header("Set-Cookie", cookie)
        self.send_header(ENTRANCE_HEADER, target)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):  # keep the proxy log quiet; the state dict is the record
        pass


class ApiSession:
    """Small cookie-jar client for the real /api/v1 contract (mirrors trial-observation.py).

    One session per user, used from a single thread only. Login is rate-limited by the
    product (10 attempts per 60 s window per peer, successful attempts included), so the
    drill logs every identity in exactly once per scenario and reuses the sessions across
    origin switches (the jar is host-scoped, not port-scoped).
    """

    def __init__(self, origin):
        self.origin = origin
        self.last_upstream = None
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
                status, content = response.status, response.read()
                etag = response.headers.get("ETag")
                self.last_upstream = response.headers.get(ENTRANCE_HEADER)
        except urllib.error.HTTPError as error:
            status, content, etag = error.code, error.read(), None
            self.last_upstream = error.headers.get(ENTRANCE_HEADER)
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


class CutoverDrill:
    def __init__(self):
        self.state = Path(os.environ.get("APPHUB_P704_STATE_DIR", ".local/p704-cutover"))
        if not self.state.is_absolute():
            self.state = ROOT / self.state
        self.shared = self.state / "state"
        self.workspace = self.state / "workspace"
        self.steps = self.state / "steps"
        self.api_port = int(os.environ.get("APPHUB_P704_API_PORT", str(DEFAULT_API_PORT)))
        self.mysql_port = int(os.environ.get("APPHUB_P704_MYSQL_PORT", str(DEFAULT_MYSQL_PORT)))
        self.legacy_port = int(os.environ.get("APPHUB_P704_LEGACY_PORT", str(DEFAULT_LEGACY_PORT)))
        self.entrance_port = int(os.environ.get("APPHUB_P704_ENTRANCE_PORT",
                                                str(DEFAULT_ENTRANCE_PORT)))
        self.creds_path = self.state / "creds.env"
        self.creds = None
        self.api_jar = None
        self.runner_jar = None
        self.engine = None
        self.sessions = {}
        for directory in (self.state, self.shared, self.workspace, self.steps):
            directory.mkdir(parents=True, exist_ok=True)

    def log(self, message):
        print(f"[p704-cutover] {message}", flush=True)

    # ------------------------------------------------------------------ process primitives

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
        return self.load_step(name)

    def wait_http(self, url, label, timeout_seconds, process=None):
        deadline = time.monotonic() + timeout_seconds
        last_error = None
        while time.monotonic() < deadline:
            if process is not None and process.poll() is not None:
                raise SystemExit(f"{label} exited ({process.returncode}) before answering {url} "
                                 "(waiting the full timeout would hide a dead process)")
            try:
                with LOOPBACK_OPENER.open(urllib.request.Request(url), timeout=3) as response:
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

    def job_row(self, job_id):
        # '--' placeholders keep every column non-empty: sql() strips the output, so a trailing
        # empty (NULL) field would otherwise lose its separator and shift the split.
        output = self.sql(
            f"SELECT id, status, COALESCE(error_code, '--'), COALESCE(trace_id, '--') "
            f"FROM execution_jobs WHERE id = {int(job_id)}", database=DB_NAME)
        if not output:
            raise SystemExit(f"job {job_id} is not visible in the database")
        fields = output.splitlines()[0].split("\t")
        if len(fields) != 4:
            raise SystemExit(f"job {job_id} came back with {len(fields)} columns, expected 4: {output!r}")
        cleaned = ["" if value == "--" else value for value in fields]
        return {"id": cleaned[0], "status": cleaned[1], "errorCode": cleaned[2],
                "traceId": cleaned[3]}

    def wait_job(self, job_id, label, timeout_seconds=300):
        deadline = time.monotonic() + timeout_seconds
        row = None
        while time.monotonic() < deadline:
            row = self.job_row(job_id)
            if row["status"] in ("SUCCEEDED", "FAILED", "CANCELLED", "TIMED_OUT", "UNKNOWN"):
                return row
            time.sleep(2)
        raise SystemExit(f"{label}: job {job_id} did not reach a terminal state in "
                         f"{timeout_seconds}s (last {row})")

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

    # ------------------------------------------------------------------ stack lifecycle

    def preflight(self):
        try:
            probe = self.docker("info", "--format", "{{.ServerVersion}}")
        except (subprocess.CalledProcessError, FileNotFoundError, subprocess.TimeoutExpired) as error:
            detail = (getattr(error, "stderr", "") or str(error)).strip()
            raise SystemExit(
                "Docker preflight failed: no reachable Docker engine.\n"
                "The isolated rehearsal stack needs a real engine; this run fails closed "
                "instead of silently degrading.\n"
                f"DOCKER_HOST={os.environ.get('DOCKER_HOST', '(default)')}\n"
                f"detail: {detail[:400]}")
        self.engine = probe.stdout.strip()
        for port, label in ((self.mysql_port, "mysql"), (self.api_port, "api"),
                            (self.legacy_port, "legacy stand-in"),
                            (self.entrance_port, "entrance stand-in")):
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
        statements = [
            f"CREATE DATABASE IF NOT EXISTS {DB_NAME} CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_as_ci;",
        ]
        password_keys = {"apphub_migrate": "APPHUB_MIGRATE_DB_PASSWORD",
                         "apphub_api": "APPHUB_DB_PASSWORD",
                         "apphub_runner": "APPHUB_RUNNER_DB_PASSWORD"}
        pairs = tuple((account, self.creds[password_keys[account]]) for account in DB_ACCOUNTS)
        for account, _ in pairs:
            statements.append(f"DROP USER IF EXISTS '{account}'@'%';")
        for account, password in pairs:
            statements.append(f"CREATE USER '{account}'@'%' IDENTIFIED BY '{password}';")
        grants = GRANTS_TEMPLATE.read_text().replace("__DB_CLIENT_HOST__", "%")
        if "__DB_CLIENT_HOST__" in grants:
            raise SystemExit("the grants template still contains a placeholder after substitution")
        if f"ON {DB_NAME}." not in grants:
            raise SystemExit(f"the grants template does not grant on schema {DB_NAME}: it bakes "
                             "the production schema name in, so the rehearsal schema must match it")
        if scope == "bootstrap":
            schema_level = [line for line in grants.splitlines()
                            if line.startswith(f"GRANT ALL PRIVILEGES ON {DB_NAME}.* TO 'apphub_migrate'@")]
            if len(schema_level) != 1:
                raise SystemExit(f"expected exactly one schema-level migrate grant for {DB_NAME}, "
                                 f"found {len(schema_level)}")
            grants = "\n".join(schema_level) + "\n"
        elif scope != "full":
            raise SystemExit(f"unknown provisioning scope: {scope}")
        statements.append(grants)
        self.docker("exec", "-i", "-e", "MYSQL_PWD", MYSQL_CONTAINER, "mysql", "-uroot", "--batch",
                    input_text="\n".join(statements) + "\n",
                    env_extra={"MYSQL_PWD": self.creds["MYSQL_ROOT_PASSWORD"]})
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
        if os.environ.get("APPHUB_P704_SKIP_BUILD") != "1":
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
        """Absolute jar paths for phases invoked on their own (drill / evidence after a separate
        up): up.json records the names from the bring-up, and both files must exist. A phase that
        starts with no jar otherwise fails opaquely as 'java: Unable to access jarfile None'."""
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
            "APPHUB_OPS_BACKUP_DIRECTORY": str(self.shared),
            # Explicitly empty: the rehearsal never configures an AI provider.
            "APPHUB_AI_API_KEY": "",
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

    def start_api(self):
        self.resolve_jars()
        process, log_path = self.start_process("api", [self.java_binary(), "-jar", str(self.api_jar)],
                                               self.api_environment())
        self.wait_http(f"http://127.0.0.1:{self.api_port}/api/v1/auth/csrf", "apphub-api", 180,
                       process=process)
        if process.poll() is not None:
            raise SystemExit(f"apphub-api exited ({process.returncode}) right after answering:\n"
                             + self.tail(log_path))
        self.log(f"apphub-api ready on 127.0.0.1:{self.api_port} (pid {process.pid})")

    def start_runner(self):
        self.resolve_jars()
        process, log_path = self.start_process("runner", [self.java_binary(), "-jar",
                                                          str(self.runner_jar)],
                                               self.runner_environment())
        self.wait_log(log_path, "drive loop started", process, "apphub-runner", 120)
        self.log(f"apphub-runner drive loop started (pid {process.pid}, identity {RUNNER_IDENTITY})")

    def stop_stubs(self):
        for attribute, label in (("_entrance_server", "entrance stand-in"),
                                 ("_legacy_server", "legacy stand-in")):
            server = getattr(self, attribute, None)
            if server is not None:
                server.shutdown()
                server.server_close()
                setattr(self, attribute, None)
                self.log(f"{label} stopped")

    def down(self):
        self.stop_stubs()
        self.stop_process("runner")
        self.stop_process("api")
        self.docker("rm", "-f", MYSQL_CONTAINER, check=False)
        # A fresh 'up' rebuilds the database from zero, so the runtime tree resets with it.
        # Logs, steps and credentials stay for inspection.
        for directory in (self.workspace, self.shared):
            if directory.exists():
                shutil.rmtree(directory)
        self.log(f"container removed; runtime state reset (workspace, shared state); "
                 f"logs and steps stay under {display_path(self.state)}")

    def status(self):
        state = self.docker("inspect", "-f", "{{.State.Status}}", MYSQL_CONTAINER, check=False)
        self.log(f"container {MYSQL_CONTAINER}: {state.stdout.strip() or 'absent'}")
        for name in ("api", "runner"):
            state_name, pid = self.pid_state(name)
            if pid is not None:
                self.log(f"{name}: pid {pid} {state_name}")

    # ------------------------------------------------------------------ stand-ins

    def start_legacy(self):
        LegacyStandInHandler.state = {"getRequests": 0, "writeAttempts": 0, "startedAtUtc": utc_now()}
        LegacyStandInHandler.attempts_path = str(self.state / "legacy-write-attempts.jsonl")
        Path(LegacyStandInHandler.attempts_path).write_text("")
        server = http.server.ThreadingHTTPServer(("127.0.0.1", self.legacy_port),
                                                 LegacyStandInHandler)
        threading.Thread(target=server.serve_forever, name="p704-legacy-stand-in",
                         daemon=True).start()
        self._legacy_server = server
        self.log(f"legacy stand-in listening on 127.0.0.1:{self.legacy_port} "
                 "(never the real legacy service)")

    def start_entrance(self):
        EntranceHandler.upstreams = {"legacy": f"http://127.0.0.1:{self.legacy_port}",
                                     "new": f"http://127.0.0.1:{self.api_port}"}
        EntranceHandler.state = {"upstream": UPSTREAM_LEGACY, "switches": [],
                                 "requests": {UPSTREAM_LEGACY: 0, UPSTREAM_NEW: 0}}
        server = http.server.ThreadingHTTPServer(("127.0.0.1", self.entrance_port),
                                                 EntranceHandler)
        threading.Thread(target=server.serve_forever, name="p704-entrance", daemon=True).start()
        self._entrance_server = server
        self.log(f"entrance stand-in proxy listening on 127.0.0.1:{self.entrance_port} "
                 f"(upstreams: legacy {self.legacy_port}, new {self.api_port})")

    def entrance_state(self):
        with LOOPBACK_OPENER.open(urllib.request.Request(
                f"http://127.0.0.1:{self.entrance_port}{ENTRANCE_CONTROL_PATH}"), timeout=5) as response:
            return json.loads(response.read())

    def entrance_switch(self, target, reason):
        request = urllib.request.Request(
            f"http://127.0.0.1:{self.entrance_port}{ENTRANCE_SWITCH_PATH}",
            data=json.dumps({"upstream": target, "reason": reason}).encode(), method="POST",
            headers={"Content-Type": "application/json"})
        with LOOPBACK_OPENER.open(request, timeout=5) as response:
            state = json.loads(response.read())
        switch = state["switches"][-1]
        self.log(f"entrance switched {switch['from']} -> {switch['to']} ({reason})")
        return switch

    def legacy_state(self):
        with LOOPBACK_OPENER.open(urllib.request.Request(
                f"http://127.0.0.1:{self.legacy_port}{LEGACY_CONTROL_PATH}"), timeout=5) as response:
            return json.loads(response.read())

    def probe_entrance(self, path, timeout_seconds=5):
        """One raw request through the entrance: status, the upstream named by the response
        header and the payload (parsed JSON or a truncated string). Secret-named string fields
        (a CSRF token, say) are redacted before the body can reach a step or the evidence."""
        url = f"http://127.0.0.1:{self.entrance_port}{path}"
        try:
            with LOOPBACK_OPENER.open(urllib.request.Request(url),
                                      timeout=timeout_seconds) as response:
                status, body = response.status, response.read()
                upstream = response.headers.get(ENTRANCE_HEADER)
        except urllib.error.HTTPError as error:
            status, body = error.code, error.read()
            upstream = error.headers.get(ENTRANCE_HEADER)
        except (urllib.error.URLError, TimeoutError, ConnectionError, OSError) as error:
            return {"url": url, "status": None, "upstream": None, "redactedFields": [],
                    "body": str(error)[:200]}
        try:
            parsed = json.loads(body) if body else None
        except ValueError:
            parsed = None
        redacted = []
        parsed = redact_probe_body(parsed, redacted)
        return {"url": url, "status": status, "upstream": upstream, "redactedFields": redacted,
                "body": parsed if parsed is not None else body.decode(errors="replace")[:200]}

    def probe_legacy_write(self):
        """One deliberate write attempt against the legacy stand-in: the monitor self-test."""
        url = f"http://127.0.0.1:{self.legacy_port}/api/projects"
        request = urllib.request.Request(url, data=b'{"probe": true}', method="POST",
                                         headers={"Content-Type": "application/json"})
        try:
            with LOOPBACK_OPENER.open(request, timeout=5) as response:
                return response.status
        except urllib.error.HTTPError as error:
            return error.code

    # ------------------------------------------------------------------ fault and watermarks

    def inject_fault(self, label):
        """Simulated new-system failure: stop the apphub-api process group (the same
        recorded-pid stop the lifecycle uses). MySQL and the Runner keep running; the fault
        hits the API surface the entrance serves, so the entrance probe afterwards fails on
        the new upstream and would be the signal a withdrawal had switched sides."""
        state, pid = self.pid_state("api")
        self.stop_process("api")
        probe = self.probe_entrance("/api/v1/auth/csrf")
        record = {"atUtc": utc_now(), "label": label,
                  "action": "apphub-api process stopped (simulated failure)",
                  "pidStateBefore": state, "pid": pid, "entranceProbe": probe}
        self.log(f"fault injected: {label} (API stopped; entrance probe -> "
                 f"{probe['status']} upstream {probe['upstream']})")
        return record

    def probe_direct(self, path, timeout_seconds=5):
        """One raw request straight to the API (bypassing the entrance), used where the
        entrance state is not what is under test."""
        url = f"http://127.0.0.1:{self.api_port}{path}"
        try:
            with LOOPBACK_OPENER.open(urllib.request.Request(url),
                                      timeout=timeout_seconds) as response:
                return {"url": url, "status": response.status}
        except urllib.error.HTTPError as error:
            return {"url": url, "status": error.code}
        except (urllib.error.URLError, TimeoutError, ConnectionError, OSError) as error:
            return {"url": url, "status": None, "detail": str(error)[:200]}

    def restart_api(self, label):
        """Controlled restart: stop (idempotently) and start the API again with the recorded
        environment; the JDBC sessions live in MySQL, so sessions survive the restart."""
        self.stop_process("api")
        self.creds = read_creds(self.creds_path)
        self.start_api()
        record = {"atUtc": utc_now(), "label": label,
                  "action": "controlled apphub-api restart",
                  "health": self.probe_direct("/api/v1/auth/csrf")}
        self.log(f"{label}: API restarted (health probe {record['health']['status']})")
        return record

    def watermark(self):
        """One sample of the business watermark plus the liveness diagnostics."""
        business = parse_watermark_rows(self.sql(build_watermark_sql(), database=DB_NAME))
        diagnostic = parse_watermark_rows(self.sql(build_diagnostic_sql(), database=DB_NAME))
        return {"atUtc": utc_now(), "business": business, "diagnostic": diagnostic}

    def heartbeat_age_seconds(self):
        output = self.sql_scalar("SELECT TIMESTAMPDIFF(SECOND, MAX(heartbeat_at), "
                                 "UTC_TIMESTAMP(6)) FROM runner_instances;")
        return int(output) if output else None

    # ------------------------------------------------------------------ session and seed

    def ensure_session(self, username, password):
        """One login per identity per scenario; the session is reused afterwards. Login is
        rate-limited (10 attempts per 60 s per peer, successful attempts included)."""
        if username not in self.sessions:
            session = ApiSession(f"http://127.0.0.1:{self.api_port}")
            session.login(username, password)
            self.sessions[username] = session
        return self.sessions[username]

    def seed(self):
        """The rehearsal scope through the real API: root, the fixture project, one COMMAND
        script, one maintainer membership. Everything the two scenarios write afterwards goes
        through the entrance; these seed rows are the pre-window baseline."""
        self.require("up")
        admin = self.ensure_session(ADMIN_USERNAME, self.creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"])
        status, me, _ = admin.call("GET", "/api/v1/auth/me", expect=200)
        if me["username"] != ADMIN_USERNAME:
            raise SystemExit(f"the admin session belongs to {me['username']}")

        status, roots, _ = admin.call("GET", "/api/v1/roots?page=0&size=50", expect=200)
        root = next((item for item in roots["items"] if item["canonicalPath"] == str(self.workspace)), None)
        if root is None:
            status, root, _ = admin.call("POST", "/api/v1/roots",
                                         {"name": "P7-04 cutover workspace", "path": str(self.workspace)},
                                         expect=201)
        root_id = root["id"]

        # The contract cannot create projects (they arrive from scans/imports), so this one row
        # mirrors ci-e2e-seed.py; every other write goes through the real API.
        self.sql("INSERT INTO projects (root_id, name, relative_path, path_hash, ecosystem, framework, "
                 "description, scan_status) "
                 f"SELECT {int(root_id)}, '{PROJECT_NAME}', '{PROJECT_RELATIVE}', "
                 f"SHA2('{PROJECT_RELATIVE}', 256), 'JAVA', 'Plain', 'P7-04 cutover fixture', 'SUCCEEDED' "
                 f"WHERE NOT EXISTS (SELECT 1 FROM projects WHERE root_id = {int(root_id)} "
                 f"AND path_hash = SHA2('{PROJECT_RELATIVE}', 256))", database=DB_NAME)
        status, projects, _ = admin.call("GET", "/api/v1/projects?size=50&sort=name&direction=asc",
                                         expect=200)
        project = next((item for item in projects["items"] if item["name"] == PROJECT_NAME), None)
        if project is None:
            raise SystemExit("the fixture project row is not visible through the API: "
                             + ", ".join(sorted(item["name"] for item in projects["items"])))
        project_id = project["id"]

        status, created_script, _ = admin.call("POST", f"/api/v1/projects/{project_id}/scripts", {
            "name": SCRIPT_TASK, "displayName": "P7-04: bounded sleep task",
            "definition": {
                "executable": "sleep", "argsTemplate": [str(TASK_SECONDS)],
                "parameterSchema": {"type": "object", "properties": {}, "required": [],
                                    "additionalProperties": False},
                "cwdRelativePath": ".", "kind": "COMMAND", "sensitiveCategory": "GENERAL",
                "timeoutSeconds": 120,
            },
        }, expect=201)
        script = {"id": created_script["id"], "versionId": created_script["currentVersionId"]}

        status, users_view, _ = admin.call("GET", "/api/v1/admin/users?size=100", expect=200)
        by_username = {user["username"]: user for user in users_view["items"]}
        if MAINTAINER_USERNAME not in by_username:
            admin.call("POST", "/api/v1/admin/users",
                       {"username": MAINTAINER_USERNAME, "password": self.creds["P704_USER_PASSWORD"],
                        "displayName": MAINTAINER_USERNAME, "globalRole": "USER"}, expect=201)
            status, users_view, _ = admin.call("GET", "/api/v1/admin/users?size=100", expect=200)
            by_username = {user["username"]: user for user in users_view["items"]}
        maintainer_id = by_username[MAINTAINER_USERNAME]["id"]

        status, members, _ = admin.call("GET", f"/api/v1/projects/{project_id}/members", expect=200)
        created_membership = None
        if not any(member["userId"] == maintainer_id for member in members["items"]):
            status, _, project_etag = admin.call("GET", f"/api/v1/projects/{project_id}", expect=200)
            admin.call("PUT", f"/api/v1/projects/{project_id}/members",
                       {"userId": maintainer_id, "projectRole": "MAINTAINER",
                        "capabilities": list(MAINTAINER_CAPABILITIES)},
                       {"If-Match": project_etag}, expect=200)
            created_membership = {"username": MAINTAINER_USERNAME, "role": "MAINTAINER",
                                  "capabilities": list(MAINTAINER_CAPABILITIES)}

        status, members, _ = admin.call("GET", f"/api/v1/projects/{project_id}/members", expect=200)
        membership_view = [{"userId": member["userId"], "role": member["projectRole"],
                            "capabilities": member.get("capabilities")} for member in members["items"]]
        self.save_step("seed", {
            "rootId": root_id,
            "projectId": project_id,
            "projectName": PROJECT_NAME,
            "projectDirectory": display_path(self.workspace / PROJECT_RELATIVE),
            "script": script,
            "accounts": {"admin": ADMIN_USERNAME, "maintainer": MAINTAINER_USERNAME,
                         "maintainerUserId": maintainer_id},
            "memberships": membership_view,
            "membershipCreatedNow": created_membership,
        })
        self.log(f"rehearsal scope sealed: project #{project_id}, script #{script['id']}, "
                 f"maintainer {MAINTAINER_USERNAME} (#{maintainer_id})")
        return admin

    # ------------------------------------------------------------------ scenario A

    def scenario_a(self):
        """B4-style withdrawal rehearsal: cut over with a provably write-free new system,
        inject the failure, verify the zero-write precondition on the business watermark,
        withdraw the entrance back to the legacy stand-in, and re-verify zero residue."""
        self.require("up")
        self.require("seed")
        seed = self.load_step("seed")
        project_id = seed["projectId"]
        self.creds = read_creds(self.creds_path)

        maintainer = self.ensure_session(MAINTAINER_USERNAME, self.creds["P704_USER_PASSWORD"])
        status, me, _ = maintainer.call("GET", "/api/v1/auth/me", expect=200)
        if me["username"] != MAINTAINER_USERNAME:
            raise SystemExit(f"the maintainer session belongs to {me['username']}")

        # The baseline is taken after the login so the session/audit liveness writes of the
        # probing identity itself stay outside the measured window.
        baseline = self.watermark()

        attempts_before = self.legacy_state()["writeAttempts"]
        probe_status = self.probe_legacy_write()
        attempts_after = self.legacy_state()["writeAttempts"]
        monitor = {"before": attempts_before, "after": attempts_after,
                   "probeStatus": probe_status,
                   "works": probe_status == 423 and attempts_after == attempts_before + 1}
        if not monitor["works"]:
            raise SystemExit(f"the legacy write monitor did not record the self-test attempt: {monitor}")

        cutover = self.entrance_switch(UPSTREAM_NEW,
                                       "scenario A cutover (zero-write abort rehearsal)")
        maintainer.origin = f"http://127.0.0.1:{self.entrance_port}"

        reads = []
        for path, label in (("/api/v1/projects?size=50&sort=name&direction=asc", "project list"),
                            (f"/api/v1/projects/{project_id}", "project detail"),
                            (f"/api/v1/jobs?projectId={project_id}&size=5", "job list")):
            status, payload, _ = maintainer.call("GET", path, expect=200)
            reads.append({"label": label, "method": "GET", "path": path, "status": status,
                          "upstream": maintainer.last_upstream})
        identity_probe = self.probe_entrance("/api/v1/auth/csrf")
        if any(read["upstream"] != UPSTREAM_NEW for read in reads) \
                or identity_probe["upstream"] != UPSTREAM_NEW or identity_probe["status"] != 200:
            raise SystemExit(f"a read through the entrance was not served by the new stack: "
                             f"{reads} / {identity_probe}")

        after_reads = self.watermark()
        zero = {"businessEqual": after_reads["business"] == baseline["business"],
                "changed": business_delta(baseline["business"], after_reads["business"]),
                "diagnosticDelta": business_delta(baseline["diagnostic"], after_reads["diagnostic"])}
        if not zero["businessEqual"]:
            raise SystemExit("the cutover window was meant to be write-free but the business "
                             f"watermark moved: {zero['changed']}")

        fault = self.inject_fault("scenario A simulated failure after a zero-write cutover")
        if fault["entranceProbe"].get("status") != 502 \
                or fault["entranceProbe"].get("upstream") != UPSTREAM_NEW:
            raise SystemExit(f"the entrance did not fail on the new upstream after the fault: "
                             f"{fault['entranceProbe']}")

        allowed, reason = withdrawal_decision(zero["changed"])
        if not allowed:
            raise SystemExit(f"the withdrawal precondition broke before any withdrawal: {reason}")
        withdrawal = self.entrance_switch(UPSTREAM_LEGACY,
                                          "scenario A withdrawal (zero writes verified)")
        withdrawal_probe = self.probe_entrance("/")
        if withdrawal_probe["status"] != 200 or withdrawal_probe["upstream"] != UPSTREAM_LEGACY \
                or not isinstance(withdrawal_probe["body"], dict) \
                or withdrawal_probe["body"].get("system") != "legacy-stand-in":
            raise SystemExit(f"the entrance did not serve the legacy stand-in after the "
                             f"withdrawal: {withdrawal_probe}")

        residue = self.watermark()
        residue_equal = residue["business"] == baseline["business"]
        if not residue_equal:
            raise SystemExit("the withdrawn new system holds residue: "
                             f"{business_delta(baseline['business'], residue['business'])}")

        record = {
            "id": SCENARIO_A_ID,
            "branch": "B4-style withdrawal: cutover while the new system provably held zero "
                      "new writes; failure injected; entrance withdrawn to the legacy "
                      "stand-in; zero residue in the new system",
            "baseline": baseline,
            "monitorSelfTest": monitor,
            "cutover": {"atUtc": cutover["atUtc"], "entrance": cutover,
                        "identityProbe": identity_probe},
            "readTraffic": reads,
            "afterReads": after_reads,
            "zeroWritesVerified": zero,
            "fault": fault,
            "withdrawal": {"atUtc": withdrawal["atUtc"],
                           "decision": {"allowed": allowed, "reason": reason},
                           "entrance": withdrawal, "probe": withdrawal_probe},
            "residue": {"sample": residue, "businessEqual": residue_equal,
                        "changed": business_delta(baseline["business"], residue["business"])},
            "entranceStateAtEnd": self.entrance_state(),
            "legacyMonitorAtEnd": self.legacy_state(),
        }
        self.save_step("scenario-a", record)
        self.log("scenario A complete: zero-write cutover verified, failure injected, entrance "
                 "withdrawn to the legacy stand-in, zero residue in the new system")

    # ------------------------------------------------------------------ scenario B

    def scenario_b(self):
        """B5-style recovery rehearsal: real writes through the cutover entrance, the failure
        injected, the simple withdrawal refused by the boundary, then freeze, reconciliation
        and recovery through the new system with every write intact."""
        self.require("scenario-a")
        seed = self.load_step("seed")
        project_id = seed["projectId"]
        script = seed["script"]
        maintainer_id = seed["accounts"]["maintainerUserId"]
        self.creds = read_creds(self.creds_path)

        housekeeping = self.restart_api("restore the stack after scenario A's fault (between "
                                        "scenarios, not part of either conclusion)")
        if housekeeping["health"]["status"] != 200:
            raise SystemExit(f"the API did not come back for scenario B: {housekeeping['health']}")

        baseline = self.watermark()
        cutover = self.entrance_switch(UPSTREAM_NEW,
                                       "scenario B cutover (writes-present recovery rehearsal)")

        maintainer = self.ensure_session(MAINTAINER_USERNAME, self.creds["P704_USER_PASSWORD"])
        maintainer.origin = f"http://127.0.0.1:{self.entrance_port}"

        writes = []
        # Write 1: tags, the strongest edit the contract offers (project aggregate If-Match).
        status, detail, etag = maintainer.call("GET", f"/api/v1/projects/{project_id}", expect=200)
        tags_before, version_before = detail["tags"], detail["version"]
        status, saved, etag_after = maintainer.call(
            "PUT", f"/api/v1/projects/{project_id}/tags", {"tags": list(TAG_VALUES)},
            {"If-Match": etag}, expect=200)
        writes.append({"kind": "tags", "method": "PUT",
                       "path": f"/api/v1/projects/{project_id}/tags",
                       "request": {"tags": list(TAG_VALUES)}, "ifMatch": etag, "status": status,
                       "tagsBefore": tags_before, "projectVersionBefore": version_before,
                       "tagsAfter": saved["tags"], "etagAfter": etag_after,
                       "upstream": maintainer.last_upstream})

        # Write 2: the current user's favorite flag (idempotent boolean, no If-Match).
        status, favorite, _ = maintainer.call("PUT", f"/api/v1/projects/{project_id}/favorite",
                                              {"favorite": True}, expect=200)
        writes.append({"kind": "favorite", "method": "PUT",
                       "path": f"/api/v1/projects/{project_id}/favorite",
                       "request": {"favorite": True}, "status": status,
                       "favoriteAfter": favorite["favorite"], "upstream": maintainer.last_upstream})

        # Write 3: one COMMAND job to its terminal state with real log output.
        status, accepted, _ = maintainer.call(
            "POST", f"/api/v1/projects/{project_id}/commands",
            {"scriptId": script["id"], "scriptVersionId": script["versionId"],
             "configVersionId": None, "parameters": {}},
            {"Idempotency-Key": COMMAND_IDEMPOTENCY_KEY}, expect=202)
        job_id = accepted["jobId"]
        command_upstream = maintainer.last_upstream
        row = self.wait_job(job_id, "scenario B command", 120)
        if row["status"] != "SUCCEEDED":
            raise SystemExit(f"the scenario B command ended as {row['status']} ({row['errorCode']})")
        logs = self.read_job_logs(maintainer, job_id)
        if logs["bytes"] <= 0:
            raise SystemExit("the scenario B command produced no readable log output")
        writes.append({"kind": "command", "method": "POST",
                       "path": f"/api/v1/projects/{project_id}/commands", "status": status,
                       "jobId": job_id, "jobStatus": row["status"], "traceId": row["traceId"],
                       "logs": logs, "upstream": command_upstream})

        status, detail_after, _ = maintainer.call("GET", f"/api/v1/projects/{project_id}", expect=200)
        read_back = {"tags": detail_after["tags"], "isFavorite": detail_after["isFavorite"],
                     "upstream": maintainer.last_upstream}
        if sorted(read_back["tags"]) != sorted(TAG_VALUES) or not read_back["isFavorite"]:
            raise SystemExit(f"the writes are not visible through the entrance: {read_back}")

        before_fault = self.watermark()
        delta = business_delta(baseline["business"], before_fault["business"])
        total_rows = sum(entry["rows"] for entry in delta.values())
        total_versions = sum(entry["versionSum"] for entry in delta.values())
        if not delta:
            raise SystemExit("scenario B wrote nothing; the writes-present branch needs real writes")
        if any(write["upstream"] != UPSTREAM_NEW for write in writes):
            raise SystemExit(f"a write was not served by the new stack: {writes}")

        fault = self.inject_fault("scenario B simulated failure with new writes present")
        allowed, reason = withdrawal_decision(delta)
        attempt = {"atUtc": utc_now(), "allowed": allowed, "reason": reason, "changed": delta,
                   "entranceProbe": fault["entranceProbe"]}
        if allowed:
            raise SystemExit("the boundary allowed a withdrawal although writes exist; refusing "
                             "to continue")
        # The boundary refusal is fail-closed: no switch is performed. The entrance still names
        # the new upstream, and a served legacy identity at this point would have meant a
        # simple switch-back happened.
        attempt["entranceUpstream"] = self.entrance_state()["upstream"]
        attempt["legacyWriteAttempts"] = self.legacy_state()["writeAttempts"]
        if attempt["entranceUpstream"] != UPSTREAM_NEW:
            raise SystemExit("the entrance was moved although the boundary refused the withdrawal")

        freeze_marker = {
            "atUtc": utc_now(),
            "note": "the drill's own write stream is the freeze boundary in this rehearsal; the "
                    "production freeze (closing the old write face) stays an operational action "
                    "in the window per cutover.md",
        }
        freeze = self.watermark()

        tags_in_db = self.sql_scalar(
            f"SELECT GROUP_CONCAT(t.name ORDER BY t.name) FROM project_tags pt "
            f"JOIN tags t ON t.id = pt.tag_id WHERE pt.project_id = {int(project_id)};")
        favorite_in_db = self.sql_scalar(
            f"SELECT COUNT(*) FROM user_favorites WHERE project_id = {int(project_id)} "
            f"AND user_id = {int(maintainer_id)};")
        job_in_db = self.job_row(job_id)
        if sorted(filter(None, tags_in_db.split(","))) != sorted(TAG_VALUES):
            raise SystemExit(f"reconciliation: tags in the new store are {tags_in_db!r}")
        if favorite_in_db != "1":
            raise SystemExit(f"reconciliation: favorite rows in the new store: {favorite_in_db}")
        if job_in_db["status"] != "SUCCEEDED":
            raise SystemExit(f"reconciliation: job row is {job_in_db}")
        recon = self.watermark()
        if recon["business"] != freeze["business"]:
            raise SystemExit("business writes appeared between freeze and reconciliation: "
                             f"{business_delta(freeze['business'], recon['business'])}")
        reconciliation = {"sample": recon, "equalToFreeze": True, "tagsInDb": tags_in_db,
                          "favoriteRowsInDb": int(favorite_in_db), "jobInDb": job_in_db,
                          "legacyWriteAttempts": self.legacy_state()["writeAttempts"]}

        recovery_record = self.restart_api("scenario B recovery (controlled restart of the new system)")
        if recovery_record["health"]["status"] != 200:
            raise SystemExit(f"the recovered API is not healthy: {recovery_record['health']}")
        status, detail_recovered, _ = maintainer.call("GET", f"/api/v1/projects/{project_id}",
                                                      expect=200)
        logs_recovered = self.read_job_logs(maintainer, job_id)
        heartbeat = self.heartbeat_age_seconds()
        after_recovery = self.watermark()
        read_back_recovered = {"tags": detail_recovered["tags"],
                               "isFavorite": detail_recovered["isFavorite"],
                               "upstream": maintainer.last_upstream}
        if sorted(read_back_recovered["tags"]) != sorted(TAG_VALUES) \
                or not read_back_recovered["isFavorite"]:
            raise SystemExit(f"recovery lost the writes: {read_back_recovered}")
        if logs_recovered["bytes"] <= 0:
            raise SystemExit("recovery lost the job logs")
        if heartbeat is None or not 0 <= heartbeat < HEARTBEAT_FRESH_SECONDS:
            raise SystemExit(f"the runner heartbeat is not fresh after recovery: {heartbeat}")
        if after_recovery["business"] != freeze["business"]:
            raise SystemExit("recovery wrote business rows: "
                             f"{business_delta(freeze['business'], after_recovery['business'])}")

        counterfactual = {
            "statement": "the writes recorded in this scenario exist only in the new system; a "
                         "simple switch back to the legacy side would have routed users to a "
                         "system without them, so the boundary refused the withdrawal",
            "rowDelta": total_rows, "versionDelta": total_versions, "businessDelta": delta,
            # Written live: an aggregate version step was expected here and is not owed. The
            # tags and favorite writes are sub-resource row writes (the project version only
            # guards the If-Match precondition, it is not rewritten - ProjectMetadataService
            # .setTags), and the command is a job row; the row counts carry the evidence.
            "versionNote": "none of the three writes rewrites a versioned aggregate, so the "
                           "watermark's version sum stays flat; the row-count movement is the "
                           "write evidence",
            "legacyHoldsCopy": False,
            "legacyWriteAttemptsInWindow": attempt["legacyWriteAttempts"],
            "boundary": "cutover.md B5: 不满足「无写入」即不得撤销入口",
        }
        record = {
            "id": SCENARIO_B_ID,
            "branch": "B5-style recovery: real writes through the cutover entrance; failure "
                      "injected; the simple withdrawal refused by the boundary; freeze, "
                      "reconciliation and recovery through the new system with every write intact",
            "housekeeping": housekeeping,
            "baseline": baseline,
            "cutover": {"atUtc": cutover["atUtc"], "entrance": cutover},
            "writes": writes,
            "readBackThroughEntrance": read_back,
            "beforeFault": before_fault,
            "writesAtRisk": {"rowDelta": total_rows, "versionDelta": total_versions,
                             "businessDelta": delta},
            "fault": fault,
            "withdrawalAttempt": attempt,
            "freeze": {"marker": freeze_marker, "sample": freeze},
            "reconciliation": reconciliation,
            "recovery": {"record": recovery_record, "readBack": read_back_recovered,
                         "jobLogs": logs_recovered, "heartbeatAgeSeconds": heartbeat,
                         "sample": after_recovery, "equalToFreeze": True},
            "counterfactual": counterfactual,
            "entranceStateAtEnd": self.entrance_state(),
            "legacyMonitorAtEnd": self.legacy_state(),
        }
        self.save_step("scenario-b", record)
        self.log(f"scenario B complete: {total_rows} row writes / {total_versions} version "
                 "steps at risk; withdrawal refused; freeze, reconciliation and recovery all "
                 "verified with every write intact")

    # ------------------------------------------------------------------ evidence

    def evidence(self):
        """The gate record: both branch rehearsals distilled into checks, plus the parameters
        confirmed before execution. The file is never written when a throwaway credential value
        would leak into it; a failing verdict is written as it stands and reported - never
        softened into a pass."""
        self.creds = read_creds(self.creds_path) if self.creds_path.is_file() else {}
        up = self.load_step("up")
        a = self.load_step("scenario-a")
        b = self.load_step("scenario-b")

        cutover_sha = sha256_file(CUTOVER_DOC) if CUTOVER_DOC.is_file() else None
        trial_sha = sha256_file(TRIAL_EVIDENCE) if TRIAL_EVIDENCE.is_file() else None

        cutover_legs = [a["cutover"]["entrance"], a["withdrawal"]["entrance"], b["cutover"]["entrance"]]
        expected_legs = [(UPSTREAM_LEGACY, UPSTREAM_NEW), (UPSTREAM_NEW, UPSTREAM_LEGACY),
                         (UPSTREAM_LEGACY, UPSTREAM_NEW)]
        reads = a["readTraffic"]
        writes = b["writes"]
        monitor = a["monitorSelfTest"]
        attempt = b["withdrawalAttempt"]
        # The counterfactual claim is bound to the effects of the three recorded writes: each
        # must show as a row movement in the new system. Version steps are deliberately not
        # demanded - the tags If-Match precondition reads the project version without
        # rewriting it, so the watermark's version sum is allowed to stay flat here.
        counterfactual = b["counterfactual"]
        counterfactual_delta = counterfactual["businessDelta"]
        write_effects = all(counterfactual_delta.get(table, {}).get("rows", 0) >= 1
                            for table in ("tags", "project_tags", "user_favorites",
                                          "execution_jobs"))
        freeze_equal = (b["freeze"]["sample"]["business"] == b["reconciliation"]["sample"]["business"]
                        == b["recovery"]["sample"]["business"] == b["beforeFault"]["business"])

        checks = [
            {"name": "isolated rehearsal stack on the container engine (mysql:8.4, throwaway "
                     "loopback ports)",
             "passed": bool(up["engine"]) and up["database"]["migration"]["exitCode"] == 0,
             "detail": f"{up['engine']}; {up['mysqlPublished']}; api 127.0.0.1:{up['apiPort']}, "
                       f"entrance 127.0.0.1:{up['entrancePort']} (stand-in proxy), legacy "
                       f"127.0.0.1:{up['legacyPort']} (stand-in stub, never the real service)"},
            {"name": "the entrance rehearsed as one authorized switch per direction (stand-in "
                     "proxy between two real loopback upstreams)",
             "passed": [(leg["from"], leg["to"]) for leg in cutover_legs] == expected_legs
                       and all(leg["reason"] for leg in cutover_legs),
             "detail": "; ".join(f"{leg['atUtc']} {leg['from']} -> {leg['to']} ({leg['reason']})"
                                 for leg in cutover_legs)},
            {"name": "scenario A: read-only traffic through the cutover entrance, served by the "
                     "new system",
             "passed": len(reads) == 3 and all(read["method"] == "GET" and read["status"] == 200
                                               and read["upstream"] == UPSTREAM_NEW for read in reads)
                       and a["cutover"]["identityProbe"]["status"] == 200
                       and a["cutover"]["identityProbe"]["upstream"] == UPSTREAM_NEW,
             "detail": f"{len(reads)} GETs, all 200 from upstream '{UPSTREAM_NEW}'; identity "
                       f"probe {a['cutover']['identityProbe']['url']} -> "
                       f"{a['cutover']['identityProbe']['status']} ({UPSTREAM_NEW})"},
            {"name": "scenario A: zero business writes and zero side effects across the cutover "
                     "window (business watermark identical on every entity table)",
             "passed": a["zeroWritesVerified"]["businessEqual"]
                       and not a["zeroWritesVerified"]["changed"],
             "detail": f"{len(a['baseline']['business'])} business tables identical; liveness-only "
                       f"delta recorded separately: {a['zeroWritesVerified']['diagnosticDelta']}"},
            {"name": "scenario A: the simulated failure was observed on the entrance (new "
                     "upstream answering 502)",
             "passed": a["fault"]["entranceProbe"].get("status") == 502
                       and a["fault"]["entranceProbe"].get("upstream") == UPSTREAM_NEW,
             "detail": f"{a['fault']['atUtc']}: {a['fault']['action']}; entrance probe "
                       f"{a['fault']['entranceProbe'].get('status')} from upstream "
                       f"'{a['fault']['entranceProbe'].get('upstream')}'"},
            {"name": "scenario A: withdrawal executed under the zero-write precondition; the "
                     "entrance serves the legacy stand-in again",
             "passed": a["withdrawal"]["decision"]["allowed"]
                       and a["withdrawal"]["probe"].get("status") == 200
                       and a["withdrawal"]["probe"].get("upstream") == UPSTREAM_LEGACY
                       and a["withdrawal"]["probe"].get("body", {}).get("system") == "legacy-stand-in",
             "detail": f"{a['withdrawal']['atUtc']}: {a['withdrawal']['decision']['reason']}; "
                       f"probe {a['withdrawal']['probe']['url']} -> "
                       f"{a['withdrawal']['probe']['status']} from "
                       f"'{a['withdrawal']['probe']['upstream']}'"},
            {"name": "scenario A: the withdrawn new system kept zero residue (watermark still "
                     "identical)",
             "passed": a["residue"]["businessEqual"] and not a["residue"]["changed"],
             "detail": f"post-withdrawal sample {a['residue']['sample']['atUtc']} equals the "
                       f"pre-cutover baseline on all {len(a['baseline']['business'])} business "
                       "tables"},
            {"name": "scenario B: three real writes through the entrance, visible in the new "
                     "system before the fault",
             "passed": len(writes) == 3
                       and all(write["upstream"] == UPSTREAM_NEW for write in writes)
                       and writes[0]["status"] == 200 and writes[1]["status"] == 200
                       and writes[2]["status"] == 202
                       and writes[2]["jobStatus"] == "SUCCEEDED" and writes[2]["logs"]["bytes"] > 0
                       and sorted(b["readBackThroughEntrance"]["tags"]) == sorted(TAG_VALUES)
                       and b["readBackThroughEntrance"]["isFavorite"],
             "detail": f"tags {writes[0]['tagsBefore']} -> {writes[0]['tagsAfter']} (If-Match "
                       f"{writes[0]['ifMatch']}); favorite -> {writes[1]['favoriteAfter']}; "
                       f"command job {writes[2]['jobId']} SUCCEEDED with "
                       f"{writes[2]['logs']['bytes']} log bytes"},
            {"name": "scenario B: the boundary refused the simple withdrawal once writes existed "
                     "(entrance stayed on the new stack)",
             "passed": attempt["allowed"] is False
                       and attempt["reason"] == WITHDRAWAL_REFUSED_REASON
                       and attempt["entranceUpstream"] == UPSTREAM_NEW
                       and attempt["entranceProbe"].get("upstream") == UPSTREAM_NEW,
             "detail": f"refused at {attempt['atUtc']}: {attempt['reason']}; entrance upstream "
                       f"'{attempt['entranceUpstream']}' and the failure probe answered "
                       f"{attempt['entranceProbe'].get('status')} as '{UPSTREAM_NEW}' - a legacy "
                       "answer would have meant a switch-back happened"},
            {"name": "scenario B: the legacy stand-in monitor stayed clean through both "
                     "scenarios (detector proven live first)",
             "passed": monitor["works"]
                       and attempt["legacyWriteAttempts"] == monitor["after"]
                       and b["legacyMonitorAtEnd"]["writeAttempts"] == monitor["after"],
             "detail": f"self-test {monitor['probeStatus']} recorded "
                       f"({monitor['before']} -> {monitor['after']}); write attempts unchanged "
                       f"through both scenarios"},
            {"name": "scenario B: freeze held - no business writes between freeze, reconciliation "
                     "and recovery",
             "passed": freeze_equal,
             "detail": f"freeze {b['freeze']['sample']['atUtc']}, reconciliation "
                       f"{b['reconciliation']['sample']['atUtc']}, recovery "
                       f"{b['recovery']['sample']['atUtc']}: {len(b['freeze']['sample']['business'])} "
                       "business tables identical"},
            {"name": "scenario B: reconciliation found every recorded write in the new system "
                     "(tags, favorite, job)",
             "passed": sorted(filter(None, b["reconciliation"]["tagsInDb"].split(",")))
                       == sorted(TAG_VALUES)
                       and b["reconciliation"]["favoriteRowsInDb"] == 1
                       and b["reconciliation"]["jobInDb"]["status"] == "SUCCEEDED"
                       and b["reconciliation"]["equalToFreeze"],
             "detail": f"tags in store: {b['reconciliation']['tagsInDb']}; favorite rows: "
                       f"{b['reconciliation']['favoriteRowsInDb']}; job "
                       f"{b['reconciliation']['jobInDb']['id']} "
                       f"{b['reconciliation']['jobInDb']['status']}"},
            {"name": "scenario B: recovery through the new system restored service with every "
                     "write intact",
             "passed": b["recovery"]["record"]["health"]["status"] == 200
                       and sorted(b["recovery"]["readBack"]["tags"]) == sorted(TAG_VALUES)
                       and b["recovery"]["readBack"]["isFavorite"]
                       and b["recovery"]["readBack"]["upstream"] == UPSTREAM_NEW
                       and b["recovery"]["jobLogs"]["bytes"] > 0
                       and b["recovery"]["equalToFreeze"],
             "detail": f"health 200 after the controlled restart; read-back tags "
                       f"{b['recovery']['readBack']['tags']} and favorite "
                       f"{b['recovery']['readBack']['isFavorite']} through the entrance; job logs "
                       f"{b['recovery']['jobLogs']['bytes']} bytes; heartbeat age "
                       f"{b['recovery']['heartbeatAgeSeconds']} s"},
            {"name": "scenario B: the counterfactual is recorded - a simple switch back would "
                     "have orphaned the writes",
             "passed": counterfactual["rowDelta"] >= 3 and write_effects
                       and counterfactual["legacyHoldsCopy"] is False,
             "detail": f"{counterfactual['rowDelta']} row writes exist only in the new system "
                       f"({counterfactual['versionDelta']} version steps - "
                       f"{counterfactual['versionNote']}); {counterfactual['boundary']}"},
            {"name": "the two branch records stay separate steps (reproducible one-command "
                     "rehearsal)",
             "passed": a["id"] == SCENARIO_A_ID and b["id"] == SCENARIO_B_ID
                       and (self.steps / "scenario-a.json").is_file()
                       and (self.steps / "scenario-b.json").is_file(),
             "detail": f"steps {sorted(path.name for path in self.steps.glob('*.json'))}"},
        ]

        payload = {
            "id": "P7-04",
            "title": "cutover abort and writes-present recovery rehearsal (both branches, isolated)",
            "recordedAtUtc": utc_now(),
            "verdict": "pending",
            "confirmedBeforeExecution": {
                "source": "user authorization in this session (isolated rehearsal only)",
                "scope": "loopback stand-ins only: the entrance is a stand-in proxy and the old "
                         "side a stand-in stub; the real legacy service (127.0.0.1:3000), the "
                         "development stack and the shared MySQL (127.0.0.1:3306) are never "
                         "contacted",
                "branchA": "B4-style: entrance cutover with a provably write-free new system; "
                           "failure injected; withdrawal back to the legacy stand-in; zero "
                           "residue verified",
                "branchB": "B5-style: entrance cutover with real writes; failure injected; the "
                           "simple withdrawal refused by the boundary; freeze, reconciliation "
                           "and recovery through the new system",
                "notAuthorization": "this rehearsal is not a production cutover, withdrawal or "
                                    "write-freeze approval; the approval matrix in cutover.md "
                                    "stays as it is",
            },
            "environment": {
                "engine": up["engine"],
                "mysql": up["mysqlPublished"],
                "api": f"127.0.0.1:{up['apiPort']}",
                "entrance": f"127.0.0.1:{up['entrancePort']} (stand-in proxy: legacy -> new "
                            "switch rehearsed as one control call)",
                "legacy": f"127.0.0.1:{up['legacyPort']} (stand-in stub, never the real service)",
                "stateDirectory": up["stateDirectory"],
                "boundary": "loopback only; 127.0.0.1:3000, the development stack "
                            "(127.0.0.1:33306/:8081/:5174) and 127.0.0.1:3306 are never contacted",
            },
            "scenarioA": a,
            "scenarioB": b,
            "checks": checks,
            "references": {
                "steps": sorted(path.name for path in self.steps.glob("*.json")),
                "cutoverChecklist": {"path": "docs/cutover.md", "sha256": cutover_sha},
                "trialObservation": {"path": "docs/evidence/P7/trial-observation.json",
                                     "sha256": trial_sha},
                "reproduce": "env JAVA_HOME=$PWD/.tools/java21 PATH=$PWD/.tools/java21/bin:$PATH "
                             "python3 tools/cutover-abort-drill.py run "
                             "(isolated loopback only; run 'down' afterwards)",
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
        self.log(f"evidence written to {display_path(EVIDENCE_PATH)}: verdict {payload['verdict']} "
                 f"({sum(1 for check in checks if check['passed'])}/{len(checks)} checks passed)")
        if not passed:
            failing = [check["name"] for check in checks if not check["passed"]]
            raise SystemExit("the rehearsal did not pass; failing checks: " + "; ".join(failing))

    # ------------------------------------------------------------------ lifecycle

    def up(self):
        """One bring-up: preflight, throwaway credentials, jars, isolated MySQL, migration
        through the production entry point, two-phase grants, runner registration, then the
        API process and the Runner drive loop."""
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
        self.start_api()
        self.start_runner()
        record = {
            "engine": self.engine,
            "mysqlImage": MYSQL_IMAGE,
            "mysqlPublished": f"127.0.0.1:{self.mysql_port} -> 3306 ({MYSQL_CONTAINER})",
            "apiPort": self.api_port,
            "entrancePort": self.entrance_port,
            "legacyPort": self.legacy_port,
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
        }
        self.save_step("up", record)
        self.log("isolated rehearsal stack is up")
        return record

    def drill(self):
        """Seed, then both branches in order: scenario A (zero-write cutover -> abort ->
        withdrawal, zero residue) and scenario B (writes -> refused simple withdrawal ->
        freeze -> reconciliation -> recovery through the new system)."""
        self.require("up")
        self.creds = read_creds(self.creds_path)
        self.seed()
        self.start_legacy()
        self.start_entrance()
        self.scenario_a()
        self.scenario_b()
        self.log("both branches rehearsed: scenario A (withdrawal) and scenario B "
                 "(writes-present recovery)")

    def run(self):
        """up -> drill -> evidence. Any failure leaves the stack up for inspection; 'down'
        stops it."""
        try:
            self.up()
            self.drill()
            self.evidence()
        except BaseException:
            self.log("the run stopped with an error; the stack is left up for inspection "
                     "(run 'down' to stop it)")
            raise
        self.log("P7-04 rehearsal complete; the stack is left up for inspection "
                 "(run 'down' to stop it)")


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("command", choices=("preflight", "up", "drill", "evidence", "run",
                                            "down", "status"))
    arguments = parser.parse_args()
    drill = CutoverDrill()
    actions = {
        "preflight": drill.preflight,
        "up": drill.up,
        "drill": drill.drill,
        "evidence": drill.evidence,
        "run": drill.run,
        "down": drill.down,
        "status": drill.status,
    }
    actions[arguments.command]()


if __name__ == "__main__":
    main()
