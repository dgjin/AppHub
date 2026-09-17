#!/usr/bin/env python3
"""P7-05 post-cutover single-writer inventory rehearsal (isolated).

acceptance.md P7-05 requires, after the cutover: confirm the new system is the only write
entrance; verify item by item the process ownership / health / active target / audit trail
of every listening service; the old unauthenticated entrance's write access must be isolated
under its own approval - and when any of that cannot be guaranteed the release is refused
(无法保证则不放行). Stopping or retiring the old service is a separate, explicitly approved
action and is never performed by this tool (退役/停止旧服务另需明确批准). cutover.md G9
maps this gate to the item-by-item verification scheme rehearsed here.

The rehearsal runs on an isolated loopback stack:

  * MySQL 8.4 in a throwaway container plus the real apphub-api jar (Flyway disabled; the
    schema arrives through the production SchemaMigrator entry point, then two-phase
    grants). Schema and account names match production because grants.sql.template bakes
    them in;
  * a legacy stand-in (never the real legacy service): answers the old read identity,
    refuses every write verb with 423 and records each attempt - the closed old write face
    and its monitor;
  * an entrance stand-in proxy: one control call moves its upstream between the legacy
    stand-in and the new stack; every response carries X-Apphub-Entrance-Upstream, so the
    serving side is provable from outside. The drill starts with the entrance on the legacy
    side, performs the single authorized switch leg, and then verifies the post-cutover
    state.

The four dimensions, item by item:

  * process ownership - lsof names the listener PID for every port of the inventory; the API
    PID must equal the recorded api.pid (command line corroborated with the recorded jar),
    the two stand-in ports must be owned by this rehearsal process, and the database port
    must be the container engine's loopback-only publication. When lsof is unavailable the
    lookup is unverifiable and the release stays refused - never a silent pass;
  * health - the new API answers directly and through the entrance, the database answers
    mysqladmin ping, the old read surface still answers its identity - and the whole probe
    batch must leave the business watermark untouched (liveness-only deltas are recorded
    separately, never folded in);
  * active target - reads and real writes (tags, favorite) through the entrance are all
    served by the new upstream, land in the new system's store and appear in its audit
    trail (actor-attributed); the old side records zero accepted writes across the whole
    entrance window;
  * audit - the write window's audit rows are read back from the new system for the
    operator actor: the login and the PROJECT_TAGS change, with trace ids.

The legacy write face is proven closed under the monitor discipline: a self-test proves the
monitor live first, the entrance window must then stay silent, and one probe per write verb
is refused 423 and recorded. The release decision is a pure, fail-closed function: the
recorded decision matrix removes every guarantee one at a time and each removal must flip
the decision to refused, so a release can never ride on an unverified assumption.

Ownership boundaries: the real legacy service on host TCP port 3000, the development stack
(host TCP ports 33306/8081/5174) and the shared MySQL on host TCP port 3306 are never
contacted; this tool only binds its own throwaway loopback ports. Credentials are throwaway,
live only in the 0600 creds.env and are refused in the evidence JSON; probe bodies redact
secret-named fields before they can reach the archive. This rehearsal is not a production
post-cutover verification, not a write-isolation approval and not a retirement approval; the
approval matrix in cutover.md stays as it is, and the real E/P7/single-writer-service-
inventory.json can only be produced around a real cutover. No file outside the isolated
state directory and docs/evidence/P7/ is written.

Subcommands (resumable: step JSON under .local/p705-inventory/steps):
  preflight  fail closed unless the engine, ports, Java 21 and lsof are ready
  up         clean slate: container, bootstrap accounts/grants, SchemaMigrator migrate,
             full grants, API process
  drill      seed, monitor self-test, the single switch leg, then the four-dimension
             inventory and the legacy write-face probes
  evidence   judge the inventory record and write
             E/P7/single-writer-service-inventory-drill.json
  run        preflight -> up -> drill -> evidence; the stack is left up for inspection
  down       stop the API process and stand-ins, remove the MySQL container, reset the
             runtime tree
  status     print container and process state

Environment knobs:
  APPHUB_P705_STATE_DIR       host state root (default .local/p705-inventory)
  APPHUB_P705_API_PORT        loopback API port (default 8094)
  APPHUB_P705_MYSQL_PORT      loopback MySQL port (default 33314)
  APPHUB_P705_LEGACY_PORT     legacy stand-in port (default 9200)
  APPHUB_P705_ENTRANCE_PORT   entrance stand-in proxy port (default 8095)
  APPHUB_P705_SKIP_BUILD      reuse the existing apphub-api jar instead of running mvnw
  JAVA_HOME                   honoured for mvnw and every process (falls back to .tools/java21)
"""

import argparse
import base64
import hashlib
import http.server
import json
import os
import re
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
# proxied answer (someone else's error page) would replace the stand-ins' own answers -
# the whole "which side served this" proof rests on those answers being ours. All loopback
# traffic goes through an explicit no-proxy opener.
LOOPBACK_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))

MYSQL_IMAGE = "mysql:8.4"
MYSQL_CONTAINER = "apphub-p705-mysql"
# The schema keeps the production name: the provisioning path bakes "apphub" into every
# GRANT of grants.sql.template, and this container is a throwaway on its own loopback port.
DB_NAME = "apphub"
DB_ACCOUNTS = ("apphub_migrate", "apphub_api", "apphub_runner")
ADMIN_USERNAME = "admin"
OPERATOR_USERNAME = "p705-operator"
PROJECT_NAME = "P7-05 Single Writer Fixture"
PROJECT_RELATIVE = "p705-inventory-fixture"

DEFAULT_API_PORT = 8094
DEFAULT_MYSQL_PORT = 33314
DEFAULT_LEGACY_PORT = 9200
DEFAULT_ENTRANCE_PORT = 8095

UPSTREAM_LEGACY = "legacy"
UPSTREAM_NEW = "new"
ENTRANCE_HEADER = "X-Apphub-Entrance-Upstream"
ENTRANCE_CONTROL_PATH = "/__entrance__/state"
ENTRANCE_SWITCH_PATH = "/__entrance__/upstream"
LEGACY_CONTROL_PATH = "/__legacy__/state"

TAG_VALUES = ("p705-single-writer",)
CUTOVER_SWITCH_REASON = ("P7-05 post-cutover single-writer inventory rehearsal "
                         "(single authorized switch leg)")
MONITOR_SELF_TEST_PATH = "/api/__p705-monitor-self-test__"
# One representative write verb per method against the old unauthenticated entrance: every
# attempt must be refused 423 and recorded by the closed write face.
ISOLATION_PROBES = (
    ("POST", "/api/projects"),
    ("PUT", "/api/projects/1/tags"),
    ("PATCH", "/api/projects/1"),
    ("DELETE", "/api/projects/1"),
)

INVENTORY_ID = "p705-single-writer-inventory"
STEP_NAMES = ("up", "seed", "monitor", "pre-cutover", "ownership", "health",
              "active-target", "isolation", "inventory")

CRED_KEYS = (
    "MYSQL_ROOT_PASSWORD",
    "APPHUB_MIGRATE_DB_PASSWORD",
    "APPHUB_DB_PASSWORD",
    "APPHUB_RUNNER_DB_PASSWORD",
    "APPHUB_BOOTSTRAP_ADMIN_PASSWORD",
    "APPHUB_SECRET_MASTER_KEY",
    "APPHUB_LOG_CURSOR_KEY",
    "P705_USER_PASSWORD",
)

GRANTS_TEMPLATE = ROOT / "deploy/sql/grants.sql.template"
CUTOVER_DOC = ROOT / "docs/cutover.md"
ABORT_EVIDENCE = ROOT / "docs/evidence/P7/cutover-abort-and-recovery.json"
# The cutover plan is frozen: its sha256 is pinned by the P7-01/P7-03/P7-04 evidence, so a
# rehearsal that finds a different hash must fail rather than silently record it.
CUTOVER_PLAN_SHA256 = "d14f0e04373a55a5267380234e1a629f19fa167ec74e91e927a28df09364c40a"

EVIDENCE_PATH = ROOT / "docs/evidence/P7/single-writer-service-inventory-drill.json"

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
    # ".000000" tail (caught live in the P7-04 drill); scaled to epoch microseconds and
    # CAST, the column stays integral and lossless.
    ("runner_instances",
     "COALESCE(CAST(UNIX_TIMESTAMP(MAX(heartbeat_at)) * 1000000 AS SIGNED), 0)"),
    ("audit_events", "COALESCE(MAX(id), 0)"),
)

# The release guarantees (P7-05): each is verified live in the drill and each is required to
# be an explicit True for the release to be recordable. The mapping to the gate text:
# process ownership / health / active target (entrance + writes) / audit / old write-face
# isolation, with "无法保证则不放行" enforced by release_decision below.
RELEASE_REQUIREMENTS = (
    ("processOwnershipVerified",
     "process ownership of every listening port is verified (lsof available and every "
     "listener matches its expected owner)"),
    ("healthAllGreen",
     "the new system, the entrance, the database and the old read surface answer their "
     "health probes"),
    ("entranceServesNew",
     "the entrance actively serves the new stack for every read and write"),
    ("writesLandedInNewSystem",
     "the post-cutover writes exist in the new system's store and nowhere else"),
    ("auditTrailPresent",
     "the new system's audit trail carries the post-cutover write window, actor-attributed"),
    ("legacyWriteFaceClosed",
     "the old unauthenticated write face is isolated (monitor proven live, entrance window "
     "silent, every write probe refused 423 and recorded)"),
)

RELEASE_REFUSED_REASON = ("release refused: not every single-writer guarantee is verified - "
                          "无法保证则不放行 (cutover.md G9 / P7-05)")
RELEASE_ALLOWED_REASON = ("every single-writer guarantee is verified; the release decision "
                          "itself still belongs to the human approval matrix")

RETIREMENT_NOTE = ("the old service is not stopped, retired or decommissioned by this "
                   "rehearsal; retirement requires its own explicit approval "
                   "(退役/停止旧服务另需明确批准)")

SINGLE_WRITER_BOUNDARY = ("cutover.md: 同一时间只允许一个系统接受写入 (one writer at a time)")


def utc_now():
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        for chunk in iter(lambda: stream.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def display_path(path):
    """Relative display when the path is under the repository root, absolute otherwise:
    every path in logs and records goes through here, so a custom APPHUB_P705_STATE_DIR
    outside the tree cannot crash the formatting."""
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
        "P705_USER_PASSWORD": secrets.token_hex(12),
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
    """Tables whose row count or version sum moved, with the signed delta; empty means the
    two samples are write-identical."""
    if set(before) != set(after):
        raise SystemExit(f"watermark table sets differ: {sorted(set(before) ^ set(after))}")
    return {table: {"rows": after[table]["rows"] - before[table]["rows"],
                    "versionSum": after[table]["versionSum"] - before[table]["versionSum"]}
            for table in before if before[table] != after[table]}


LOOPBACK_PORT_PATTERN = re.compile(r"127\.0\.0\.1:(\d+)")


def loopback_ports(text):
    """Every loopback port named in a text: the record is scanned wholesale so a connection
    to anything but the rehearsal's own stand-ins cannot hide in a nested field."""
    return sorted({int(match) for match in LOOPBACK_PORT_PATTERN.findall(text)})


def lsof_listeners(port, runner=None):
    """(pid, command) listener pairs for one loopback port, from the OS.

    Returns a list of {"pid", "command"} pairs, or None when the lookup itself could not be
    trusted (tool missing, non-lookup exit status, timeout). None must never read as "no
    listener" or as a pass - an unavailable lookup is an unverifiable guarantee.
    """
    runner = runner or subprocess.run
    try:
        result = runner(["lsof", "-nP", f"-iTCP:{int(port)}", "-sTCP:LISTEN", "-Fpc"],
                        capture_output=True, text=True, timeout=30)
    except FileNotFoundError:
        return None
    except subprocess.TimeoutExpired:
        return None
    if result.returncode not in (0, 1):
        return None
    entries = []
    pid = None
    for line in (result.stdout or "").splitlines():
        if line.startswith("p") and line[1:].isdigit():
            pid = int(line[1:])
        elif line.startswith("c") and pid is not None:
            pair = {"pid": pid, "command": line[1:]}
            if pair not in entries:
                entries.append(pair)
    return entries


def judge_listener_ownership(listeners, expected_pids, expected_label):
    """Fail-closed verdict for one inventory item. listeners is what lsof reported (a list
    of pid/command pairs) or None when the lookup itself was unavailable. Every reported
    listener must belong to one of the expected PIDs - an unexpected extra listener on the
    same port is a second writer candidate and fails the item, never a pass."""
    if listeners is None:
        return {"verified": False,
                "reason": "the process-ownership lookup (lsof) is unavailable on this host; "
                          "ownership cannot be guaranteed, so the release stays refused"}
    if not listeners:
        return {"verified": False,
                "reason": "no listening process was reported for this port"}
    foreign = [entry for entry in listeners if entry["pid"] not in expected_pids]
    if foreign:
        return {"verified": False,
                "reason": "unexpected listener(s) on the port: "
                          + ", ".join(f"pid {entry['pid']} ({entry['command']})"
                                      for entry in foreign)}
    return {"verified": True,
            "reason": f"every listener matches the expected owner ({expected_label})"}


def release_decision(facts):
    """The P7-05 release boundary, fail-closed: the single-writer release may be recorded
    only when every guarantee is an explicit True. A missing or non-true fact is unmet -
    never assumed, never softened (无法保证则不放行)."""
    unmet = [label for key, label in RELEASE_REQUIREMENTS if facts.get(key) is not True]
    return {"allowed": not unmet,
            "reason": RELEASE_ALLOWED_REASON if not unmet else RELEASE_REFUSED_REASON,
            "unmet": unmet}


def decision_matrix(facts):
    """The fail-closed matrix recorded with the evidence: the live fact set plus every
    single guarantee removed, one at a time. Each removal must flip the decision to
    refused; a row that stayed allowed would be a hole in the boundary."""
    rows = [{"case": "all guarantees as verified live", **release_decision(facts)}]
    for key, _ in RELEASE_REQUIREMENTS:
        degraded = dict(facts)
        degraded[key] = False
        rows.append({"case": f"guarantee removed: {key}", **release_decision(degraded)})
    return rows


PROBE_SECRET_FIELD_MARKERS = ("token", "secret", "password", "credential")


def redact_probe_body(value, redacted):
    """Secret-named string fields keep their key and lose their value before any probe body
    reaches a step or the evidence (a live CSRF token in the archive was a blocking finding
    for the repository security scan in the P7-04 drill). Values become "[redacted]" -
    deliberately the scanner's own placeholder vocabulary, so the redaction itself can never
    read as a credential either."""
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
    """The old system's loopback stand-in (never the real legacy service): reads answer the
    legacy identity, every write attempt is refused 423 and recorded - the closed old write
    face and the monitor that proves the rehearsal never wrote to the legacy side."""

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
                           "note": "loopback stand-in for the old system; not the real "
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
    X-Apphub-Entrance-Upstream, so which side served is provable from outside."""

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
    drill logs every identity in exactly once and reuses the sessions; the jar is
    host-scoped, not port-scoped, so a session logged in through the entrance keeps working
    against the entrance for every later call.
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


class SingleWriterInventory:
    def __init__(self):
        self.state = Path(os.environ.get("APPHUB_P705_STATE_DIR", ".local/p705-inventory"))
        if not self.state.is_absolute():
            self.state = ROOT / self.state
        self.shared = self.state / "state"
        self.workspace = self.state / "workspace"
        self.steps = self.state / "steps"
        self.api_port = int(os.environ.get("APPHUB_P705_API_PORT", str(DEFAULT_API_PORT)))
        self.mysql_port = int(os.environ.get("APPHUB_P705_MYSQL_PORT", str(DEFAULT_MYSQL_PORT)))
        self.legacy_port = int(os.environ.get("APPHUB_P705_LEGACY_PORT",
                                              str(DEFAULT_LEGACY_PORT)))
        self.entrance_port = int(os.environ.get("APPHUB_P705_ENTRANCE_PORT",
                                                str(DEFAULT_ENTRANCE_PORT)))
        self.creds_path = self.state / "creds.env"
        self.creds = None
        self.api_jar = None
        self.engine = None
        self.lsof_path = None
        self.sessions = {}
        for directory in (self.state, self.shared, self.workspace, self.steps):
            directory.mkdir(parents=True, exist_ok=True)

    def log(self, message):
        print(f"[p705-inventory] {message}", flush=True)

    @property
    def api_origin(self):
        return f"http://127.0.0.1:{self.api_port}"

    @property
    def entrance_origin(self):
        return f"http://127.0.0.1:{self.entrance_port}"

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

    def tail(self, path, lines=25):
        if not Path(path).is_file():
            return "(no log)"
        return "\n".join(Path(path).read_text(errors="replace").splitlines()[-lines:])

    def pid_state(self, name):
        """alive / zombie / gone / no-pid-file for a recorded process. os.kill(pid, 0) is not
        enough: a process started by this very drill run that died is a zombie until reaped
        and still answers signal 0, so the state must come from ps. 'zombie' counts as not
        usable."""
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

    def ps_command(self, pid):
        """The command line of one PID (truncated): the corroborating record next to the
        lsof listener attribution - the PID says who owns the port, the command line says
        which program that PID is."""
        result = subprocess.run(["ps", "-p", str(pid), "-o", "command="],
                                capture_output=True, text=True)
        return result.stdout.strip()[:300]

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

    # ------------------------------------------------------------------ lifecycle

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
                raise SystemExit(f"port {port} ({label}) is already in use; the drill refuses "
                                 "to share ports with anything")
        java = subprocess.run([self.java_binary(), "-version"], capture_output=True, text=True)
        version_line = (java.stderr or java.stdout).splitlines()[0] if (java.stderr or java.stdout) else ""
        if '"21' not in version_line:
            raise SystemExit(f"Java 21 is required, found: {version_line or 'unknown'}")
        # The whole process-ownership dimension rests on lsof: without it the ownership of
        # every listening port is unverifiable, and 无法保证则不放行 - the rehearsal must
        # fail closed here instead of degrading into a no-ownership inventory.
        self.lsof_path = shutil.which("lsof")
        if not self.lsof_path:
            raise SystemExit(
                "the process-ownership inventory needs 'lsof' and this host has none: "
                "ownership of every listening port cannot be guaranteed, so the release "
                "would have to stay refused - failing closed before anything starts")
        self.log(f"preflight ok: engine {self.engine}, ports free, {version_line}, "
                 f"lsof {self.lsof_path}")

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

    def build_api_jar(self):
        api_jars = sorted((ROOT / "backend/apphub-api/target").glob("apphub-api-*.jar"),
                          key=lambda path: path.stat().st_mtime)
        if os.environ.get("APPHUB_P705_SKIP_BUILD") != "1":
            log_path = self.state / "maven-build.log"
            self.log("building apphub-api (skipping tests)")
            with open(log_path, "w") as out:
                result = subprocess.run(
                    [str(ROOT / "backend/mvnw"), "-B", "-ntp", "-f", str(ROOT / "backend/pom.xml"),
                     "-pl", "apphub-api", "-am", "package", "-DskipTests"],
                    cwd=ROOT, stdout=out, stderr=subprocess.STDOUT, env=self.environment())
            if result.returncode != 0:
                raise SystemExit(f"the maven build failed; see {log_path}")
            api_jars = sorted((ROOT / "backend/apphub-api/target").glob("apphub-api-*.jar"),
                              key=lambda path: path.stat().st_mtime)
        if not api_jars:
            raise SystemExit("no apphub-api jar found under backend/apphub-api/target")
        return api_jars[-1]

    def resolve_jar(self):
        """Absolute jar path for phases invoked on their own (drill / evidence after a
        separate up): up.json records the name from the bring-up, and the file must exist."""
        if self.api_jar is not None:
            return
        up = self.load_step("up")
        name = up.get("apiJar")
        if not name:
            raise SystemExit("the up step records no apiJar; rerun 'up' before this phase")
        api = ROOT / "backend/apphub-api/target" / name
        if not api.is_file():
            raise SystemExit(f"the jar recorded by 'up' is missing: {api} "
                             "(rerun 'up' or rebuild apphub-api)")
        self.api_jar = api

    def migrate(self):
        self.resolve_jar()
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
        for relative in ("secrets", "configs", "logs", "artifacts"):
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

    def start_process(self, name, command, environment):
        log_path = self.state / f"{name}.log"
        with open(log_path, "w") as sink:
            process = subprocess.Popen(command, cwd=ROOT, env={**self.environment(), **environment},
                                       stdout=sink, stderr=subprocess.STDOUT, start_new_session=True)
        (self.state / f"{name}.pid").write_text(f"{process.pid}\n")
        return process, log_path

    def start_api(self):
        self.resolve_jar()
        process, log_path = self.start_process("api", [self.java_binary(), "-jar", str(self.api_jar)],
                                               self.api_environment())
        self.wait_http(f"{self.api_origin}/api/v1/auth/csrf", "apphub-api", 180, process=process)
        if process.poll() is not None:
            raise SystemExit(f"apphub-api exited ({process.returncode}) right after answering:\n"
                             + self.tail(log_path))
        self.log(f"apphub-api ready on 127.0.0.1:{self.api_port} (pid {process.pid})")

    def start_legacy(self):
        LegacyStandInHandler.state = {"getRequests": 0, "writeAttempts": 0, "startedAtUtc": utc_now()}
        LegacyStandInHandler.attempts_path = self.state / "legacy-write-attempts.jsonl"
        Path(LegacyStandInHandler.attempts_path).write_text("")
        server = http.server.ThreadingHTTPServer(("127.0.0.1", self.legacy_port),
                                                 LegacyStandInHandler)
        threading.Thread(target=server.serve_forever, name="p705-legacy-stand-in",
                         daemon=True).start()
        self._legacy_server = server
        self.wait_http(f"http://127.0.0.1:{self.legacy_port}{LEGACY_CONTROL_PATH}",
                       "legacy stand-in", 15)
        self.log(f"legacy stand-in listening on 127.0.0.1:{self.legacy_port} "
                 "(never the real legacy service)")

    def start_entrance(self):
        EntranceHandler.upstreams = {"legacy": f"http://127.0.0.1:{self.legacy_port}",
                                     "new": f"http://127.0.0.1:{self.api_port}"}
        # The entrance starts on the legacy side: the switch leg is part of the rehearsal.
        EntranceHandler.state = {"upstream": UPSTREAM_LEGACY, "switches": [],
                                 "requests": {UPSTREAM_LEGACY: 0, UPSTREAM_NEW: 0}}
        server = http.server.ThreadingHTTPServer(("127.0.0.1", self.entrance_port),
                                                 EntranceHandler)
        threading.Thread(target=server.serve_forever, name="p705-entrance", daemon=True).start()
        self._entrance_server = server
        self.log(f"entrance stand-in proxy listening on 127.0.0.1:{self.entrance_port} "
                 f"(upstreams: legacy {self.legacy_port}, new {self.api_port})")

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
        state_name, pid = self.pid_state("api")
        if pid is not None:
            self.log(f"api: pid {pid} {state_name}")

    def up(self):
        """One bring-up: preflight, throwaway credentials, the API jar, isolated MySQL,
        migration through the production entry point, two-phase grants, then the API
        process. No Runner: the single-writer inventory never executes a job."""
        self.preflight()
        self.state.mkdir(parents=True, exist_ok=True)
        if not self.creds_path.is_file():
            write_creds(self.creds_path, generate_creds())
            self.log(f"throwaway credentials written to {display_path(self.creds_path)} (mode 0600)")
        self.creds = read_creds(self.creds_path)
        self.api_jar = self.build_api_jar()
        self.prepare_directories()
        self.mysql_up()
        self.apply_accounts(scope="bootstrap")
        migration = self.migrate()
        self.apply_accounts(scope="full")
        self.start_api()
        record = {
            "engine": self.engine,
            "mysqlImage": MYSQL_IMAGE,
            "mysqlPublished": f"127.0.0.1:{self.mysql_port} -> 3306 ({MYSQL_CONTAINER})",
            "mysqlPort": self.mysql_port,
            "apiPort": self.api_port,
            "legacyPort": self.legacy_port,
            "entrancePort": self.entrance_port,
            "apiJar": self.api_jar.name,
            "stateDirectory": display_path(self.state),
            "ownershipTool": {"lsof": self.lsof_path},
            "database": {
                "migration": migration,
                "grants": "two-phase from deploy/sql/grants.sql.template (bootstrap before the "
                          "first migration, full after)",
                "flywayInApi": "disabled (APPHUB_FLYWAY_ENABLED=false); the schema arrives "
                               "through SchemaMigrator",
            },
        }
        self.save_step("up", record)
        self.log("isolated rehearsal stack is up")
        return record

    # ------------------------------------------------------------------ session and seed

    def ensure_session(self, username, password, origin=None):
        """One login per identity per rehearsal; the session is reused afterwards. Login is
        rate-limited (10 attempts per 60 s per peer, successful attempts included). The
        origin decides which side serves the login: the operator logs in through the
        entrance, exactly as post-cutover traffic does."""
        if username not in self.sessions:
            session = ApiSession(origin or self.api_origin)
            session.login(username, password)
            self.sessions[username] = session
        return self.sessions[username]

    def seed(self):
        """The rehearsal scope through the real API: the isolated workspace root, the fixture
        project and the operator account with its MAINTAINER membership. The fixture project
        row is the one exception - mirroring ci-e2e-seed.py, since projects are produced by
        scans or imports, never created through the contract. These seed rows are the
        pre-window baseline: everything the inventory observes afterwards is written post-
        cutover."""
        self.require("up")
        admin = self.ensure_session(ADMIN_USERNAME, self.creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"])
        status, me, _ = admin.call("GET", "/api/v1/auth/me", expect=200)
        if me["username"] != ADMIN_USERNAME:
            raise SystemExit(f"the admin session belongs to {me['username']}")

        status, roots, _ = admin.call("GET", "/api/v1/roots?page=0&size=50", expect=200)
        root = next((item for item in roots["items"] if item["canonicalPath"] == str(self.workspace)), None)
        if root is None:
            status, root, _ = admin.call("POST", "/api/v1/roots",
                                         {"name": "P7-05 inventory workspace", "path": str(self.workspace)},
                                         expect=201)
        root_id = root["id"]

        # The contract cannot create projects (they arrive from scans/imports), so this one
        # row mirrors ci-e2e-seed.py; every other write goes through the real API.
        self.sql("INSERT INTO projects (root_id, name, relative_path, path_hash, ecosystem, framework, "
                 "description, scan_status) "
                 f"SELECT {int(root_id)}, '{PROJECT_NAME}', '{PROJECT_RELATIVE}', "
                 f"SHA2('{PROJECT_RELATIVE}', 256), 'JAVA', 'Plain', 'P7-05 single-writer fixture', 'SUCCEEDED' "
                 f"WHERE NOT EXISTS (SELECT 1 FROM projects WHERE root_id = {int(root_id)} "
                 f"AND path_hash = SHA2('{PROJECT_RELATIVE}', 256))", database=DB_NAME)
        status, projects, _ = admin.call("GET", "/api/v1/projects?size=50&sort=name&direction=asc",
                                         expect=200)
        project = next((item for item in projects["items"] if item["name"] == PROJECT_NAME), None)
        if project is None:
            raise SystemExit("the fixture project row is not visible through the API: "
                             + ", ".join(sorted(item["name"] for item in projects["items"])))
        project_id = project["id"]

        status, users_view, _ = admin.call("GET", "/api/v1/admin/users?size=100", expect=200)
        by_username = {user["username"]: user for user in users_view["items"]}
        if OPERATOR_USERNAME not in by_username:
            admin.call("POST", "/api/v1/admin/users",
                       {"username": OPERATOR_USERNAME, "password": self.creds["P705_USER_PASSWORD"],
                        "displayName": OPERATOR_USERNAME, "globalRole": "USER"}, expect=201)
            status, users_view, _ = admin.call("GET", "/api/v1/admin/users?size=100", expect=200)
            by_username = {user["username"]: user for user in users_view["items"]}
        operator_id = by_username[OPERATOR_USERNAME]["id"]

        status, members, _ = admin.call("GET", f"/api/v1/projects/{project_id}/members", expect=200)
        created_membership = None
        if not any(member["userId"] == operator_id for member in members["items"]):
            status, _, project_etag = admin.call("GET", f"/api/v1/projects/{project_id}", expect=200)
            admin.call("PUT", f"/api/v1/projects/{project_id}/members",
                       {"userId": operator_id, "projectRole": "MAINTAINER", "capabilities": []},
                       {"If-Match": project_etag}, expect=200)
            created_membership = {"username": OPERATOR_USERNAME, "role": "MAINTAINER",
                                  "capabilities": []}

        status, members, _ = admin.call("GET", f"/api/v1/projects/{project_id}/members", expect=200)
        membership_view = [{"userId": member["userId"], "role": member["projectRole"],
                            "capabilities": member.get("capabilities")} for member in members["items"]]
        self.save_step("seed", {
            "rootId": root_id,
            "projectId": project_id,
            "projectName": PROJECT_NAME,
            "projectDirectory": display_path(self.workspace / PROJECT_RELATIVE),
            "accounts": {"admin": ADMIN_USERNAME, "operator": OPERATOR_USERNAME,
                         "operatorUserId": operator_id},
            "memberships": membership_view,
            "membershipCreatedNow": created_membership,
        })
        self.log(f"rehearsal scope sealed: project #{project_id}, operator "
                 f"{OPERATOR_USERNAME} (#{operator_id})")
        return admin

    # ------------------------------------------------------------------ stand-ins and probes

    def entrance_state(self):
        with LOOPBACK_OPENER.open(urllib.request.Request(
                f"{self.entrance_origin}{ENTRANCE_CONTROL_PATH}"), timeout=5) as response:
            return json.loads(response.read())

    def entrance_switch(self, target, reason):
        request = urllib.request.Request(
            f"{self.entrance_origin}{ENTRANCE_SWITCH_PATH}",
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

    def legacy_attempts_file(self):
        """The stand-in's append-only attempt log: one JSON line per refused write attempt."""
        path = self.state / "legacy-write-attempts.jsonl"
        if not path.is_file():
            return []
        return [json.loads(line) for line in path.read_text().splitlines() if line.strip()]

    def raw_probe(self, url, timeout_seconds=5):
        """One raw request: status, the entrance upstream named by the response header (None
        for non-entrance URLs) and the payload (parsed JSON or a truncated string).
        Secret-named string fields (a CSRF token, say) are redacted before the body can
        reach a step or the evidence."""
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

    def probe_entrance(self, path):
        """One raw request through the entrance; the response header names the upstream that
        served it, on success and on refusal alike."""
        return self.raw_probe(f"{self.entrance_origin}{path}")

    def probe_legacy(self, path):
        """One raw read straight at the legacy stand-in (its read identity must keep
        answering while the write face is closed)."""
        return self.raw_probe(f"http://127.0.0.1:{self.legacy_port}{path}")

    def probe_direct(self, path, timeout_seconds=5):
        """One raw request straight to the API (bypassing the entrance), used where the
        entrance state is not what is under test."""
        url = f"{self.api_origin}{path}"
        try:
            with LOOPBACK_OPENER.open(urllib.request.Request(url),
                                      timeout=timeout_seconds) as response:
                return {"url": url, "status": response.status}
        except urllib.error.HTTPError as error:
            return {"url": url, "status": error.code}
        except (urllib.error.URLError, TimeoutError, ConnectionError, OSError) as error:
            return {"url": url, "status": None, "detail": str(error)[:200]}

    def probe_legacy_write(self, method, path):
        """One deliberate write attempt straight at the legacy stand-in: the isolation self-
        test. The closed face must refuse 423 (WRITE_FACE_FROZEN) and record the attempt."""
        url = f"http://127.0.0.1:{self.legacy_port}{path}"
        request = urllib.request.Request(url, data=b'{"probe": true}', method=method,
                                         headers={"Content-Type": "application/json"})
        status, code = None, None
        try:
            with LOOPBACK_OPENER.open(request, timeout=5) as response:
                status = response.status
                code = json.loads(response.read()).get("code")
        except urllib.error.HTTPError as error:
            status = error.code
            try:
                code = json.loads(error.read()).get("code")
            except ValueError:
                code = None
        except (urllib.error.URLError, TimeoutError, ConnectionError, OSError) as error:
            return {"method": method, "path": path, "status": None, "code": None,
                    "detail": str(error)[:200]}
        return {"method": method, "path": path, "status": status, "code": code}

    # ------------------------------------------------------------------ watermarks

    def watermark(self):
        """One sample of the business watermark plus the liveness diagnostics."""
        business = parse_watermark_rows(self.sql(build_watermark_sql(), database=DB_NAME))
        diagnostic = parse_watermark_rows(self.sql(build_diagnostic_sql(), database=DB_NAME))
        return {"atUtc": utc_now(), "business": business, "diagnostic": diagnostic}

    # ------------------------------------------------------------------ dimension 1: process ownership

    def process_ownership(self):
        """The process-ownership inventory (P7-05, first dimension), item by item: lsof names
        the listening PID for every port and the answer is matched against the recorded
        expectation. The API PID must equal the recorded api.pid and its command line must
        carry the recorded jar; the two stand-in ports must be owned by this very rehearsal
        process; the database port is a container publication, so the engine's own loopback-
        only mapping is the authoritative record and lsof the host-side observation. When
        lsof is unavailable the item is unverifiable and the release stays refused - an
        unverified guarantee never reads as a pass."""
        up = self.load_step("up")
        state_name, api_pid = self.pid_state("api")
        if state_name != "alive" or api_pid is None:
            raise SystemExit(f"the recorded apphub-api process is not alive: {state_name}")
        own_pid = os.getpid()

        items = []
        for key, port, expected, label in (
                ("new-api", self.api_port, {api_pid},
                 "the recorded apphub-api process (api.pid)"),
                ("entrance", self.entrance_port, {own_pid},
                 "this rehearsal process (entrance stand-in proxy)"),
                ("legacy", self.legacy_port, {own_pid},
                 "this rehearsal process (legacy stand-in)")):
            listeners = lsof_listeners(port)
            item = {"item": key, "port": port, "expectedOwner": label,
                    "expectedPids": sorted(expected), "listeners": listeners,
                    **judge_listener_ownership(listeners, expected, label)}
            if key == "new-api":
                item["commandLine"] = self.ps_command(api_pid)
                item["corroborated"] = up["apiJar"] in item["commandLine"]
            items.append(item)

        mapping = self.docker("port", MYSQL_CONTAINER, check=False).stdout.strip().replace("\n", "; ")
        running = self.docker("inspect", "-f", "{{.State.Running}}", MYSQL_CONTAINER,
                              check=False).stdout.strip()
        host_listeners = lsof_listeners(self.mysql_port)
        expected_mapping = f"3306/tcp -> 127.0.0.1:{self.mysql_port}"
        app_pids = {api_pid, own_pid}
        app_owned = [entry for entry in (host_listeners or []) if entry["pid"] in app_pids]
        if host_listeners is None:
            db_reason = ("the process-ownership lookup (lsof) is unavailable; the database "
                         "port ownership cannot be guaranteed")
        elif not host_listeners:
            db_reason = "no host-side listener was reported for the database port"
        elif running != "true":
            db_reason = f"the container is not running ({running or 'absent'})"
        elif mapping != expected_mapping:
            db_reason = f"the published mapping is not the loopback-only one: {mapping!r}"
        elif app_owned:
            db_reason = ("an application process of this inventory owns the database port: "
                         + ", ".join(f"pid {entry['pid']}" for entry in app_owned))
        else:
            db_reason = ("the engine publishes the database port on loopback only and no "
                         "application process of this inventory owns it")
        items.append({
            "item": "database", "port": self.mysql_port,
            "expectedOwner": f"the container engine publishing {MYSQL_CONTAINER} on loopback only",
            "listeners": host_listeners, "containerMapping": mapping,
            "containerRunning": running == "true",
            "verified": (host_listeners is not None and bool(host_listeners)
                         and running == "true" and mapping == expected_mapping
                         and not app_owned),
            "reason": db_reason,
        })

        record = {"checkedAtUtc": utc_now(),
                  "lsof": {"available": self.lsof_path is not None, "path": self.lsof_path},
                  "apiPid": api_pid, "rehearsalPid": own_pid, "items": items}
        record["verified"] = all(item["verified"] for item in items)
        self.save_step("ownership", record)
        self.log(f"process ownership: {'verified' if record['verified'] else 'NOT verified'} "
                 f"across {len(items)} items")
        return record

    # ------------------------------------------------------------------ monitor and pre-cutover

    def monitor_self_test(self):
        """The double-write monitor discipline (P7-04): the monitor must be proven live
        before its silence is trusted."""
        before = self.legacy_state()["writeAttempts"]
        probe = self.probe_legacy_write("POST", MONITOR_SELF_TEST_PATH)
        after = self.legacy_state()["writeAttempts"]
        record = {"atUtc": utc_now(), "before": before, "after": after,
                  "probeStatus": probe["status"], "probeCode": probe["code"],
                  "works": probe["status"] == 423 and probe["code"] == "WRITE_FACE_FROZEN"
                           and after == before + 1}
        if not record["works"]:
            raise SystemExit(f"the legacy write monitor did not record the self-test attempt: {record}")
        self.save_step("monitor", record)
        return record

    def pre_cutover_probe(self):
        """The active target before the switch: the entrance must serve the legacy side (its
        read identity), so the recorded switch afterwards is a real change of target."""
        record = {"atUtc": utc_now(), "entranceState": self.entrance_state(),
                  "probe": self.probe_entrance("/")}
        body = record["probe"]["body"]
        record["servesLegacy"] = (record["probe"]["status"] == 200
                                  and record["probe"]["upstream"] == UPSTREAM_LEGACY
                                  and isinstance(body, dict)
                                  and body.get("system") == "legacy-stand-in")
        if record["entranceState"]["upstream"] != UPSTREAM_LEGACY or not record["servesLegacy"]:
            raise SystemExit(f"the entrance did not start on the legacy side: {record}")
        self.save_step("pre-cutover", record)
        return record

    # ------------------------------------------------------------------ dimension 2: health

    def health_batch(self):
        """The health dimension (P7-05, second), with the write-free proof: every service
        answers its probe - and the whole batch must leave the business watermark untouched.
        Liveness-only deltas are recorded separately, never folded in and never hidden."""
        self.require("up")
        self.creds = read_creds(self.creds_path)
        before = self.watermark()
        direct = self.probe_direct("/api/v1/auth/csrf")
        through_entrance = self.probe_entrance("/api/v1/auth/csrf")
        legacy_read = self.probe_legacy("/")
        ping = self.docker("exec", "-e", "MYSQL_PWD", MYSQL_CONTAINER, "mysqladmin", "ping",
                           "--silent", check=False,
                           env_extra={"MYSQL_PWD": self.creds["MYSQL_ROOT_PASSWORD"]})
        after = self.watermark()
        zero = {"businessEqual": after["business"] == before["business"],
                "changed": business_delta(before["business"], after["business"]),
                "diagnosticDelta": business_delta(before["diagnostic"], after["diagnostic"])}
        legacy_body = legacy_read["body"]
        record = {
            "atUtc": utc_now(),
            "direct": direct,
            "throughEntrance": through_entrance,
            "legacyRead": {"status": legacy_read["status"],
                           "identity": legacy_body.get("system")
                           if isinstance(legacy_body, dict) else None},
            "mysql": {"ping": ping.returncode == 0, "exitCode": ping.returncode},
            "zeroWrites": zero,
            "before": before, "after": after,
        }
        record["allGreen"] = (direct["status"] == 200
                              and through_entrance["status"] == 200
                              and through_entrance["upstream"] == UPSTREAM_NEW
                              and record["legacyRead"]["identity"] == "legacy-stand-in"
                              and record["mysql"]["ping"])
        if not record["allGreen"]:
            raise SystemExit(f"a health probe did not answer as expected: {record}")
        if not zero["businessEqual"]:
            raise SystemExit(f"the health probe batch wrote business rows: {zero['changed']}")
        self.save_step("health", record)
        return record

    # ------------------------------------------------------------ dimension 3+4: target, audit

    def audit_high_water(self):
        return int(self.sql_scalar("SELECT COALESCE(MAX(id), 0) FROM audit_events;"))

    def audit_window(self, after_id, actor_id):
        """The new system's audit rows for one actor after a high-water mark, read back row
        by row. A '--' placeholder keeps every column non-empty through the tab-split."""
        # The schema must be selected explicitly here: the first live rehearsal ran this raw
        # read without '-D' and MySQL answered "No database selected" (ERROR 1046).
        output = self.sql(
            "SELECT id, action, COALESCE(target_type, '--'), COALESCE(target_id, '--'), outcome, "
            "COALESCE(trace_id, '--'), COALESCE(details, '--') FROM audit_events "
            f"WHERE id > {int(after_id)} AND actor_id = {int(actor_id)} ORDER BY id;",
            database=DB_NAME)
        rows = []
        for line in output.splitlines():
            fields = line.split("\t")
            if len(fields) != 7:
                raise SystemExit(f"audit row is not seven columns: {line!r}")
            rows.append({"id": fields[0], "action": fields[1], "targetType": fields[2],
                         "targetId": fields[3], "outcome": fields[4],
                         "traceId": "" if fields[5] == "--" else fields[5],
                         "details": "" if fields[6] == "--" else fields[6]})
        return {"afterId": int(after_id), "actorId": str(actor_id), "rows": rows}

    def active_target(self):
        """The active-target dimension (P7-05, third) together with the audit dimension
        (fourth): the entrance must serve the new stack for every read and every write, the
        writes must land in the new store only, and the audit window must open exactly at
        the operator's login - the high-water mark is captured BEFORE the login so the
        window is provably complete."""
        self.require("seed")
        seed = self.load_step("seed")
        project_id = seed["projectId"]
        operator_id = seed["accounts"]["operatorUserId"]
        self.creds = read_creds(self.creds_path)

        baseline = self.watermark()
        audit_baseline_id = self.audit_high_water()

        operator = self.ensure_session(OPERATOR_USERNAME, self.creds["P705_USER_PASSWORD"],
                                       origin=self.entrance_origin)
        status, me, _ = operator.call("GET", "/api/v1/auth/me", expect=200)
        if me["username"] != OPERATOR_USERNAME:
            raise SystemExit(f"the operator session belongs to {me['username']}")
        login = {"username": me["username"], "status": status, "upstream": operator.last_upstream}

        reads = []
        for path, label in (("/api/v1/projects?size=50&sort=name&direction=asc", "project list"),
                            (f"/api/v1/projects/{project_id}", "project detail")):
            status, payload, _ = operator.call("GET", path, expect=200)
            reads.append({"label": label, "method": "GET", "path": path, "status": status,
                          "upstream": operator.last_upstream})
        if any(read["upstream"] != UPSTREAM_NEW for read in reads):
            raise SystemExit(f"a read through the entrance was not served by the new stack: {reads}")

        status, detail, etag = operator.call("GET", f"/api/v1/projects/{project_id}", expect=200)
        tags_before = detail["tags"]
        status, saved, etag_after = operator.call(
            "PUT", f"/api/v1/projects/{project_id}/tags", {"tags": list(TAG_VALUES)},
            {"If-Match": etag}, expect=200)
        tags_write = {"kind": "tags", "method": "PUT",
                      "path": f"/api/v1/projects/{project_id}/tags",
                      "request": {"tags": list(TAG_VALUES)}, "ifMatch": etag, "status": status,
                      "tagsBefore": tags_before, "tagsAfter": saved["tags"],
                      "etagAfter": etag_after, "upstream": operator.last_upstream}
        status, favorite, _ = operator.call("PUT", f"/api/v1/projects/{project_id}/favorite",
                                            {"favorite": True}, expect=200)
        favorite_write = {"kind": "favorite", "method": "PUT",
                          "path": f"/api/v1/projects/{project_id}/favorite",
                          "request": {"favorite": True}, "status": status,
                          "favoriteAfter": favorite["favorite"],
                          "upstream": operator.last_upstream}
        writes = [tags_write, favorite_write]
        if any(write["upstream"] != UPSTREAM_NEW for write in writes):
            raise SystemExit(f"a write was not served by the new stack: {writes}")

        status, detail_after, _ = operator.call("GET", f"/api/v1/projects/{project_id}", expect=200)
        read_back = {"tags": detail_after["tags"], "isFavorite": detail_after["isFavorite"],
                     "upstream": operator.last_upstream}
        if sorted(read_back["tags"]) != sorted(TAG_VALUES) or not read_back["isFavorite"]:
            raise SystemExit(f"the writes are not visible through the entrance: {read_back}")

        tags_in_db = self.sql_scalar(
            f"SELECT GROUP_CONCAT(t.name ORDER BY t.name) FROM project_tags pt "
            f"JOIN tags t ON t.id = pt.tag_id WHERE pt.project_id = {int(project_id)};")
        favorite_in_db = self.sql_scalar(
            f"SELECT COUNT(*) FROM user_favorites WHERE project_id = {int(project_id)} "
            f"AND user_id = {int(operator_id)};")
        store = {"tagsInDb": tags_in_db, "favoriteRowsInDb": int(favorite_in_db)}
        if sorted(filter(None, tags_in_db.split(","))) != sorted(TAG_VALUES) \
                or favorite_in_db != "1":
            raise SystemExit(f"the writes are not in the new system's store: {store}")

        after = self.watermark()
        effects = business_delta(baseline["business"], after["business"])
        writes_landed = (all(effects.get(table, {}).get("rows", 0) >= 1
                             for table in ("tags", "project_tags", "user_favorites"))
                         and sorted(read_back["tags"]) == sorted(TAG_VALUES)
                         and read_back["isFavorite"])
        if not writes_landed:
            raise SystemExit(f"the write effects are not visible in the business watermark: {effects}")

        audit = self.audit_window(audit_baseline_id, operator_id)
        tags_row = next((row for row in audit["rows"] if row["action"] == "PROJECT_TAGS"), None)
        audit["matches"] = (
            [row["action"] for row in audit["rows"]] == ["AUTH_LOGIN", "PROJECT_TAGS"]
            and all(row["outcome"] == "SUCCESS" for row in audit["rows"])
            and tags_row is not None
            and tags_row["targetType"] == "PROJECT"
            and tags_row["targetId"] == str(project_id)
            and tags_row["details"] == "Replaced project tags."
            and all(row["traceId"] for row in audit["rows"]))
        if not audit["matches"]:
            raise SystemExit(f"the audit window does not match the post-cutover writes: {audit}")

        record = {
            "atUtc": utc_now(),
            "operator": {"username": OPERATOR_USERNAME, "userId": operator_id,
                         "loggedInThrough": "entrance"},
            "login": login,
            "reads": reads,
            "writes": writes,
            "readBack": read_back,
            "store": store,
            "writeEffects": effects,
            "writesLanded": writes_landed,
            "auditBaseline": {"maxId": audit_baseline_id,
                              "note": "captured before the operator's login row, so the "
                                      "window is provably complete"},
            "audit": audit,
            "afterSample": after,
            "favoriteFlagNote": "the favorite flag emits no audit row in the current "
                                "implementation; the window is exactly the login and the "
                                "PROJECT_TAGS change",
        }
        self.save_step("active-target", record)
        return record

    # ------------------------------------------------------------------ write-face isolation

    def legacy_isolation(self):
        """The old unauthenticated entrance's write face: the entrance window must have been
        silent (only the monitor self-test recorded) BEFORE any further attempt is made - a
        non-silent window would mean a write reached the old side, a second writer - then one
        probe per write verb must be refused 423 and recorded."""
        self.require("monitor")
        monitor = self.load_step("monitor")
        before = self.legacy_state()["writeAttempts"]
        window_silent = before == monitor["after"]
        if not window_silent:
            raise SystemExit(f"a write reached the old side during the entrance window "
                             f"(attempts {before} vs self-test {monitor['after']}); refusing "
                             "to continue")
        probes = [self.probe_legacy_write(method, path) for method, path in ISOLATION_PROBES]
        after = self.legacy_state()["writeAttempts"]
        attempts = self.legacy_attempts_file()
        record = {
            "atUtc": utc_now(), "monitor": monitor,
            "windowWriteAttempts": before, "windowSilent": window_silent,
            "probes": probes,
            "refusedAll": all(probe["status"] == 423 and probe["code"] == "WRITE_FACE_FROZEN"
                              for probe in probes),
            "attemptsAfterProbes": after,
            "expectedAfterProbes": monitor["after"] + len(ISOLATION_PROBES),
            "attemptsFile": attempts,
            "attemptsFileMethods": [entry["method"] for entry in attempts],
        }
        if not record["refusedAll"] or after != record["expectedAfterProbes"]:
            raise SystemExit(f"the closed write face did not refuse/record every probe: {record}")
        expected_methods = ["POST"] + [method for method, _ in ISOLATION_PROBES]
        if record["attemptsFileMethods"] != expected_methods:
            raise SystemExit(f"the stand-in attempt log does not match the probes: "
                             f"{record['attemptsFileMethods']}")
        self.save_step("isolation", record)
        return record

    # ------------------------------------------------------------------ drill

    def drill(self):
        """The P7-05 rehearsal order: seed, stand-ins, monitor self-test, the pre-cutover
        observation, the single switch leg, then the four dimensions (ownership, health,
        active target with its audit window, legacy write-face isolation) and the recorded
        release decision."""
        self.require("up")
        self.creds = read_creds(self.creds_path)
        self.seed()
        self.start_legacy()
        self.start_entrance()
        monitor = self.monitor_self_test()
        pre_cutover = self.pre_cutover_probe()
        cutover = self.entrance_switch(UPSTREAM_NEW, CUTOVER_SWITCH_REASON)
        ownership = self.process_ownership()
        health = self.health_batch()
        active = self.active_target()
        isolation = self.legacy_isolation()
        facts = {
            "processOwnershipVerified": ownership["verified"],
            "healthAllGreen": health["allGreen"],
            "entranceServesNew": (cutover["to"] == UPSTREAM_NEW
                                  and bool(active["reads"]) and bool(active["writes"])
                                  and all(read["upstream"] == UPSTREAM_NEW
                                          for read in active["reads"])
                                  and all(write["upstream"] == UPSTREAM_NEW
                                          for write in active["writes"])),
            "writesLandedInNewSystem": active["writesLanded"],
            "auditTrailPresent": active["audit"]["matches"],
            "legacyWriteFaceClosed": (isolation["windowSilent"] and isolation["refusedAll"]
                                      and isolation["attemptsAfterProbes"]
                                      == isolation["expectedAfterProbes"]),
        }
        decision = release_decision(facts)
        matrix = decision_matrix(facts)
        retirement = {
            "executed": False,
            "statement": RETIREMENT_NOTE,
            "requires": "the explicit approval of the 旧服务停止退役 action in the cutover.md "
                        "approval matrix; this rehearsal stops only its own loopback stand-ins",
        }
        counterfactual = {
            "statement": "the post-cutover writes of this rehearsal exist only in the new "
                         "system's store; the old side recorded zero accepted writes across "
                         "the whole entrance window and refused every direct write probe 423 "
                         "- had the old write face been open, the same attempts would have "
                         "created a second writer and diverged the two stores",
            "writeEffects": active["writeEffects"],
            "legacyRefusedAttempts": isolation["attemptsAfterProbes"],
            "legacyAcceptedWrites": 0,
            "legacyHoldsCopy": False,
            "boundary": SINGLE_WRITER_BOUNDARY,
        }
        record = {
            "id": INVENTORY_ID,
            "atUtc": utc_now(),
            "preCutover": pre_cutover,
            "cutover": cutover,
            "monitor": monitor,
            "ownership": ownership,
            "health": health,
            "activeTarget": active,
            "isolation": isolation,
            "releaseFacts": facts,
            "releaseDecision": decision,
            "releaseMatrix": matrix,
            "retirement": retirement,
            "counterfactual": counterfactual,
            "entranceStateAtEnd": self.entrance_state(),
            "legacyMonitorAtEnd": self.legacy_state(),
        }
        self.save_step("inventory", record)
        self.log(f"four-dimension inventory complete: release decision "
                 f"{'allowed' if decision['allowed'] else 'REFUSED'} "
                 f"({len(decision['unmet'])} unmet guarantee(s))")
        return record

    # ------------------------------------------------------------------ evidence

    def evidence(self):
        """The gate record: the inventory distilled into checks, plus the parameters
        confirmed before execution. The file is never written when a throwaway credential
        value would leak into it; a failing verdict is written as it stands and reported -
        never softened into a pass."""
        self.creds = read_creds(self.creds_path) if self.creds_path.is_file() else {}
        up = self.load_step("up")
        seed = self.load_step("seed")
        inventory = self.load_step("inventory")
        ownership = inventory["ownership"]
        health = inventory["health"]
        active = inventory["activeTarget"]
        isolation = inventory["isolation"]
        decision = inventory["releaseDecision"]
        matrix = inventory["releaseMatrix"]
        # The switch leg lives in the inventory step; the first live run reached this point
        # with the reference unbound (NameError) - the binding is part of the record now.
        cutover = inventory["cutover"]

        cutover_sha = sha256_file(CUTOVER_DOC) if CUTOVER_DOC.is_file() else None
        abort_sha = sha256_file(ABORT_EVIDENCE) if ABORT_EVIDENCE.is_file() else None

        api_item = next(item for item in ownership["items"] if item["item"] == "new-api")
        db_item = next(item for item in ownership["items"] if item["item"] == "database")
        expected_matrix = 1 + len(RELEASE_REQUIREMENTS)
        matrix_sound = (len(matrix) == expected_matrix and matrix[0]["allowed"] is True
                        and all(matrix[1 + index]["case"] == f"guarantee removed: {key}"
                                and matrix[1 + index]["allowed"] is False
                                and matrix[1 + index]["unmet"] == [label]
                                for index, (key, label) in enumerate(RELEASE_REQUIREMENTS)))

        checks = [
            {"name": "isolated rehearsal stack on the container engine (mysql:8.4, throwaway "
                     "loopback ports)",
             "passed": bool(up["engine"]) and up["database"]["migration"]["exitCode"] == 0
                       and up["ownershipTool"]["lsof"] == ownership["lsof"]["path"],
             "detail": f"{up['engine']}; {up['mysqlPublished']}; api 127.0.0.1:{up['apiPort']}, "
                       f"entrance 127.0.0.1:{up['entrancePort']} (stand-in proxy), legacy "
                       f"127.0.0.1:{up['legacyPort']} (stand-in stub, never the real service); "
                       f"ownership tool lsof {up['ownershipTool']['lsof']}"},
            {"name": "process ownership, item by item: every listener belongs to the expected "
                     "process (lsof; the database port via the engine's loopback-only mapping)",
             "passed": ownership["verified"] and ownership["lsof"]["available"]
                       and api_item["verified"] and api_item["corroborated"] and db_item["verified"],
             "detail": "; ".join(
                 f"{item['item']} :{item['port']} -> "
                 + (", ".join(f"pid {entry['pid']} ({entry['command']})"
                              for entry in item["listeners"] or []) or "no listener")
                 + f" [{item['reason']}]"
                 for item in ownership["items"])},
            {"name": "health: the new system, the entrance, the database and the old read "
                     "surface answer their probes",
             "passed": health["allGreen"],
             "detail": f"direct csrf {health['direct']['status']}; through the entrance "
                       f"{health['throughEntrance']['status']}/"
                       f"{health['throughEntrance']['upstream']}; mysql ping exit "
                       f"{health['mysql']['exitCode']}; legacy read "
                       f"{health['legacyRead']['status']} identity "
                       f"{health['legacyRead']['identity']}"},
            {"name": "the health/read probe batch itself wrote nothing (business watermark "
                     "identical; liveness-only delta recorded separately)",
             "passed": health["zeroWrites"]["businessEqual"]
                       and not health["zeroWrites"]["changed"],
             "detail": f"{len(health['before']['business'])} business tables identical; "
                       f"liveness-only delta recorded separately: "
                       f"{health['zeroWrites']['diagnosticDelta']}"},
            {"name": "the entrance performed exactly one switch leg and actively serves the "
                     "new stack",
             "passed": cutover["from"] == UPSTREAM_LEGACY and cutover["to"] == UPSTREAM_NEW
                       and bool(cutover["reason"])
                       and inventory["preCutover"]["servesLegacy"]
                       and inventory["entranceStateAtEnd"]["upstream"] == UPSTREAM_NEW,
             "detail": f"pre-cutover probe {inventory['preCutover']['probe']['status']} from "
                       f"'{inventory['preCutover']['probe']['upstream']}' (legacy identity); "
                       f"{cutover['atUtc']} {cutover['from']} -> {cutover['to']} "
                       f"({cutover['reason']}); at the end upstream "
                       f"{inventory['entranceStateAtEnd']['upstream']}"},
            {"name": "reads through the entrance are served by the new stack",
             "passed": len(active["reads"]) >= 2
                       and all(read["status"] == 200 and read["upstream"] == UPSTREAM_NEW
                               for read in active["reads"])
                       and active["login"]["upstream"] == UPSTREAM_NEW,
             "detail": f"login {active['login']['username']} through the entrance served by "
                       f"'{active['login']['upstream']}'; "
                       + "; ".join(f"{read['label']} {read['status']}" for read in active["reads"])},
            {"name": "the operator's writes through the entrance are served by the new stack",
             "passed": len(active["writes"]) == 2
                       and all(write["status"] == 200 and write["upstream"] == UPSTREAM_NEW
                               for write in active["writes"])
                       and sorted(active["readBack"]["tags"]) == sorted(TAG_VALUES)
                       and active["readBack"]["isFavorite"],
             "detail": f"tags {active['writes'][0]['tagsBefore']} -> "
                       f"{active['writes'][0]['tagsAfter']} (If-Match "
                       f"{active['writes'][0]['ifMatch']}); favorite -> "
                       f"{active['writes'][1]['favoriteAfter']}; read-back through the "
                       "entrance matches"},
            {"name": "the post-cutover writes exist in the new system's store only",
             "passed": active["writesLanded"]
                       and sorted(filter(None, active["store"]["tagsInDb"].split(",")))
                       == sorted(TAG_VALUES)
                       and active["store"]["favoriteRowsInDb"] == 1
                       and inventory["counterfactual"]["legacyHoldsCopy"] is False,
             "detail": f"store tags {active['store']['tagsInDb']}; favorite rows "
                       f"{active['store']['favoriteRowsInDb']}; watermark effects "
                       f"{active['writeEffects']}; the old side holds no copy"},
            {"name": "the audit trail carries the post-cutover window, actor-attributed",
             "passed": active["audit"]["matches"],
             "detail": f"actor {active['audit']['actorId']} since id "
                       f"{active['audit']['afterId']}: "
                       + "; ".join(f"#{row['id']} {row['action']} {row['outcome']} "
                                   f"({row['targetType']}"
                                   + (f" {row['targetId']}" if row["targetId"] else "")
                                   + ")" for row in active["audit"]["rows"])},
            {"name": "the old unauthenticated write face is isolated: monitor proven live, "
                     "entrance window silent, every write probe refused 423 and recorded",
             "passed": isolation["monitor"]["works"] and isolation["windowSilent"]
                       and isolation["refusedAll"]
                       and isolation["attemptsAfterProbes"] == isolation["expectedAfterProbes"]
                       and isolation["attemptsFileMethods"]
                       == ["POST"] + [method for method, _ in ISOLATION_PROBES],
             "detail": f"self-test {isolation['monitor']['probeStatus']} recorded "
                       f"({isolation['monitor']['before']} -> "
                       f"{isolation['monitor']['after']}); window attempts stayed at "
                       f"{isolation['windowWriteAttempts']}; probes "
                       + ", ".join(f"{probe['method']} {probe['status']}"
                                   for probe in isolation["probes"])},
            {"name": "the release decision is fail-closed and allowed here: every guarantee "
                     "verified (无法保证则不放行的正例)",
             "passed": decision["allowed"] is True and decision["unmet"] == []
                       and all(inventory["releaseFacts"].get(key) is True
                               for key, _ in RELEASE_REQUIREMENTS),
             "detail": decision["reason"]},
            {"name": "the fail-closed matrix: removing any single guarantee flips the "
                     "decision to refused",
             "passed": matrix_sound,
             "detail": f"{len(matrix)} rows; "
                       + "; ".join(f"{row['case']} -> "
                                   f"{'allowed' if row['allowed'] else 'refused'} "
                                   f"({len(row['unmet'])} unmet)" for row in matrix)},
            {"name": "retirement/stopping the old service is not executed and recorded as "
                     "needing its own approval",
             "passed": inventory["retirement"]["executed"] is False
                       and "退役" in inventory["retirement"]["statement"],
             "detail": inventory["retirement"]["statement"]},
            {"name": "the phase records stay separate steps (one-command reproducible "
                     "rehearsal)",
             "passed": all((self.steps / f"{name}.json").is_file() for name in STEP_NAMES),
             "detail": f"steps {sorted(path.name for path in self.steps.glob('*.json'))}"},
            {"name": "the cutover plan is still the frozen revision (sha256 pin)",
             "passed": cutover_sha == CUTOVER_PLAN_SHA256,
             "detail": f"docs/cutover.md sha256 {cutover_sha}"},
        ]

        payload = {
            "id": "P7-05",
            "title": "post-cutover single-writer service inventory rehearsal (isolated)",
            "recordedAtUtc": utc_now(),
            "gate": "acceptance.md P7-05 / cutover.md G9: confirm the new system as the only "
                    "write entrance and verify process ownership / health / active target / "
                    "audit item by item; the old write access must be isolated under its own "
                    "approval and the release is refused when any guarantee cannot be "
                    "established (无法保证则不放行); stopping/retiring the old service needs "
                    "its own explicit approval",
            "confirmedBeforeExecution": {
                "source": "user authorization in this session (isolated rehearsal only)",
                "scope": "loopback stand-ins only: the entrance is a stand-in proxy and the "
                         "old side a stand-in stub; the real legacy service on host port 3000, "
                         "the development stack on host ports 33306/8081/5174 and the shared "
                         "MySQL on host port 3306 are never contacted",
                "rehearsed": "seed, monitor self-test, one authorized switch leg, then the "
                             "four-dimension inventory (ownership, health, active target, "
                             "audit) and the legacy write-face probes",
                "notAuthorization": "this rehearsal is not a production post-cutover "
                                    "verification, not a write-isolation approval and not a "
                                    "retirement approval; the approval matrix in cutover.md "
                                    "stays as it is",
            },
            "environment": {
                "engine": up["engine"],
                "mysql": up["mysqlPublished"],
                "api": f"127.0.0.1:{up['apiPort']}",
                "entrance": f"127.0.0.1:{up['entrancePort']} (stand-in proxy: legacy -> new "
                            "switch rehearsed as one control call)",
                "legacy": f"127.0.0.1:{up['legacyPort']} (stand-in stub, never the real "
                          "service)",
                "stateDirectory": up["stateDirectory"],
                "boundary": "loopback only; host ports 3000 (real legacy service), "
                            "33306/8081/5174 (development stack) and 3306 (shared MySQL) are "
                            "never contacted",
                "seed": {"projectId": seed["projectId"],
                         "operator": seed["accounts"]["operator"],
                         "operatorUserId": seed["accounts"]["operatorUserId"],
                         "memberships": seed["memberships"]},
            },
            "preCutover": inventory["preCutover"],
            "cutover": inventory["cutover"],
            "monitor": inventory["monitor"],
            "ownership": ownership,
            "health": health,
            "activeTarget": active,
            "isolation": isolation,
            "releaseFacts": inventory["releaseFacts"],
            "releaseDecision": decision,
            "releaseMatrix": matrix,
            "retirement": inventory["retirement"],
            "counterfactual": inventory["counterfactual"],
            "awaitingHumanConfirmation": [
                "the single-writer release decision (GO) is a human approval; this record "
                "only verifies the technical guarantees",
                "in production the old write access is isolated through the approved "
                "operational action; the rehearsal proves only the stand-in's closed face "
                "and its monitor",
                "retirement / stopping the old service requires its own explicit approval "
                "and is not executed here",
            ],
            "humanApproval": None,
            "externalAcceptance": None,
            "checks": checks,
            "references": {
                "steps": sorted(path.name for path in self.steps.glob("*.json")),
                "cutoverChecklist": {"path": "docs/cutover.md", "sha256": cutover_sha},
                "abortRecoveryRehearsal": {
                    "path": "docs/evidence/P7/cutover-abort-and-recovery.json",
                    "sha256": abort_sha},
                "reproduce": "env JAVA_HOME=$PWD/.tools/java21 PATH=$PWD/.tools/java21/bin:$PATH "
                             "python3 tools/single-writer-inventory.py run "
                             "(isolated loopback only; run 'down' afterwards)",
            },
        }
        named_ports = loopback_ports(json.dumps(payload, ensure_ascii=False))
        allowed_ports = {up["apiPort"], up["entrancePort"], up["legacyPort"], up["mysqlPort"]}
        checks.append({"name": "the record names no connection beyond the rehearsal's own "
                               "loopback stand-ins",
                       "passed": set(named_ports) <= allowed_ports,
                       "detail": f"loopback ports named in this record: {named_ports} "
                                 f"(the rehearsal's own: {sorted(allowed_ports)})"})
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
        self.log(f"evidence written to {display_path(EVIDENCE_PATH)}: verdict "
                 f"{payload['verdict']} "
                 f"({sum(1 for check in checks if check['passed'])}/{len(checks)} checks passed)")
        if not passed:
            failing = [check["name"] for check in checks if not check["passed"]]
            raise SystemExit("the rehearsal did not pass; failing checks: " + "; ".join(failing))

    # ------------------------------------------------------------------ lifecycle commands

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
        self.log("P7-05 rehearsal complete; the stack is left up for inspection "
                 "(run 'down' to stop it)")


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("command", choices=("preflight", "up", "drill", "evidence", "run",
                                            "down", "status"))
    arguments = parser.parse_args()
    drill = SingleWriterInventory()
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
