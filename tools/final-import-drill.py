#!/usr/bin/env python3
"""P7-03 final import and delta reconciliation rehearsal (isolated).

cutover.md rehearses the in-window import chain that must hold before the entrance may
move: the planning export first; the freeze of the old write face; the window-final
export; the per-record delta against the planning export; the idempotent batch import;
and the reconciliation of records, differences, the legacy-unverified list and the
unrecoverable items. This tool rehearses that chain on an isolated loopback stack:

  * MySQL 8.4 in a throwaway container plus the real apphub-api jar (Flyway disabled; the
    schema arrives through the production SchemaMigrator entry point, then two-phase
    grants). Schema and account names match production because grants.sql.template bakes
    them in;
  * a legacy stand-in (never the real legacy service): it answers exactly the read-only
    allowlist tools/legacy-export.ts may touch (/api/system/info, /api/deployments),
    refuses every write verb with 423 and records each attempt - the double-write monitor,
    proven live after the freeze marker;
  * the real export tool itself (node tools/legacy-export.ts) run twice - the planning
    export, then the window-final export after a simulated legacy-side state advance - so
    the diff between the two manifests is the real delta that gets imported;
  * the real import API (/api/v1/admin/imports/preview and POST /api/v1/admin/imports)
    against packages staged in the configured APPHUB_IMPORT_PACKAGE_DIRECTORY, including
    idempotent replay, resumeAfter continuation and the fail-closed negatives (digest
    mismatch, request conflict, unknown package, traversal attempt, blocked dry run).

What the rehearsal records, per cutover.md: the records/differences trace; the
legacy-unverified list (every archived row verified=false, a legacy PID flagged for
re-verification); the unrecoverable items (the export manifest's gap areas and the old
in-memory history); and the entries left out for human confirmation (a docker-flavoured
legacy deployment is never guessed into a CONTAINER release, so it is excluded and
listed, not imported).

Ownership boundaries: the real legacy service (127.0.0.1:3000), the development stack
(127.0.0.1:33306 MySQL, :8081 API, :5174 web) and the shared MySQL (127.0.0.1:3306) are
never contacted. Credentials are throwaway, live only in the 0600 creds.env and are
refused in the evidence JSON. This rehearsal is not a production freeze, export or import
authorization; the approval matrix in cutover.md stays as it is, and the real
E/P7/final-import-reconciliation.json can only be produced inside a real maintenance
window. No file outside the isolated state directory and docs/evidence/P7/ is written.

Subcommands (resumable: step JSON under .local/p703-import/steps):
  preflight  fail closed unless the engine, ports, Java 21 and Node >= 22 are ready
  up         clean slate: container, bootstrap accounts/grants, SchemaMigrator migrate,
             full grants, API process
  drill      planning export/import, freeze marker, window-final export, delta import,
             reconciliation
  evidence   judge the rehearsal record and write
             E/P7/final-import-reconciliation-drill.json
  run        preflight -> up -> drill -> evidence; the stack is left up for inspection
  down       stop the API process, remove the MySQL container, reset the runtime tree
  status     print container and process state

Environment knobs:
  APPHUB_P703_STATE_DIR       host state root (default .local/p703-import)
  APPHUB_P703_API_PORT        loopback API port (default 8093)
  APPHUB_P703_MYSQL_PORT      loopback MySQL port (default 33313)
  APPHUB_P703_LEGACY_PORT     legacy stand-in port (default 9199)
  APPHUB_P703_SKIP_BUILD      reuse the existing apphub-api jar instead of running mvnw
  JAVA_HOME                   honoured for mvnw and every process (falls back to .tools/java21)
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
from copy import deepcopy
from datetime import datetime, timezone
from http.cookiejar import CookieJar
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

# Every control-plane call in this tool targets loopback. On macOS urllib honours the
# system-wide proxy configuration even with no proxy environment variables set, and a
# proxied answer (someone else's error page) would replace the stand-in's own answers.
# All loopback traffic goes through an explicit no-proxy opener.
LOOPBACK_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))

MYSQL_IMAGE = "mysql:8.4"
MYSQL_CONTAINER = "apphub-p703-mysql"
# The schema keeps the production name: the provisioning path bakes "apphub" into every
# GRANT of grants.sql.template, and this container is a throwaway on its own loopback port.
DB_NAME = "apphub"
DB_ACCOUNTS = ("apphub_migrate", "apphub_api", "apphub_runner")
ADMIN_USERNAME = "admin"
OWNER_USERNAME = "p703-owner"
PROJECT_NAME = "P7-03 Import Fixture"
PROJECT_RELATIVE = "p703-import-fixture"
# The legacy-side root label: an operator-supplied sourceRoot string, mapped explicitly to
# a registered root when the package is imported - source roots are never auto-inferred.
SOURCE_ROOT = "/legacy/p703-workspace"

DEFAULT_API_PORT = 8093
DEFAULT_MYSQL_PORT = 33313
DEFAULT_LEGACY_PORT = 9199

PACKAGE_PLAN = "p703-plan-export"
PACKAGE_PLAN_NEGATIVE = "p703-plan-negative"
PACKAGE_DELTA = "p703-window-delta"
PACKAGE_FORMAT_VERSION = 1
PLAN_BATCH_SIZE = 3
DELTA_BATCH_SIZE = 10
IMPORT_KEY_PLAN = "p703-plan-batch"
IMPORT_KEY_DELTA = "p703-window-delta"

LEGACY_CONTROL_PATH = "/__legacy__/state"

CRED_KEYS = (
    "MYSQL_ROOT_PASSWORD",
    "APPHUB_MIGRATE_DB_PASSWORD",
    "APPHUB_DB_PASSWORD",
    "APPHUB_RUNNER_DB_PASSWORD",
    "APPHUB_BOOTSTRAP_ADMIN_PASSWORD",
    "APPHUB_SECRET_MASTER_KEY",
    "APPHUB_LOG_CURSOR_KEY",
    "P703_USER_PASSWORD",
)

GRANTS_TEMPLATE = ROOT / "deploy/sql/grants.sql.template"
EXPORT_TOOL = ROOT / "tools/legacy-export.ts"
CUTOVER_DOC = ROOT / "docs/cutover.md"
TRIAL_EVIDENCE = ROOT / "docs/evidence/P7/trial-observation.json"
ABORT_EVIDENCE = ROOT / "docs/evidence/P7/cutover-abort-and-recovery.json"
IMPORT_DRY_RUN_EVIDENCE = ROOT / "docs/evidence/P2/import-dry-run.json"
READ_ONLY_RECON_EVIDENCE = ROOT / "docs/evidence/P2/read-only-reconciliation.json"

# The cutover plan is frozen: its sha256 is pinned by the P7-01 and P7-04 evidence, so a
# rehearsal that finds a different hash must fail rather than silently record it.
CUTOVER_PLAN_SHA256 = "d14f0e04373a55a5267380234e1a629f19fa167ec74e91e927a28df09364c40a"

EVIDENCE_PATH = ROOT / "docs/evidence/P7/final-import-reconciliation-drill.json"

# The legacy stand-in's two states. V1 is what the planning export sees; V2 is what the
# window-final export sees after the legacy side advanced (its own writes before the
# freeze; a stand-in cannot intercept those, so the advance is simulated explicitly and
# recorded). dep-2 is docker-flavoured on purpose: the importer must never guess docker
# intent (P2-05), so it becomes the excluded "awaiting human confirmation" entry. dep-3
# carries the "prod" display abbreviation: mapped to PRODUCTION with a warning, never
# silently.
LEGACY_SYSTEM_V1 = {"system": "legacy-stand-in", "version": "legacy-1.4.0", "uptimeSeconds": 4200,
                    "targetDir": "/srv/legacy",
                    "note": "loopback stand-in; never the real legacy service"}
LEGACY_SYSTEM_V2 = {"system": "legacy-stand-in", "version": "legacy-1.4.0", "uptimeSeconds": 4800,
                    "targetDir": "/srv/legacy",
                    "note": "loopback stand-in; never the real legacy service"}
LEGACY_DEPLOYMENTS_V1 = (
    {"id": "dep-1", "environment": "production", "pid": 4242, "status": "SUCCEEDED"},
    {"id": "dep-2", "environment": "docker", "status": "SUCCEEDED"},
)
LEGACY_DEPLOYMENTS_V2 = LEGACY_DEPLOYMENTS_V1 + (
    {"id": "dep-3", "environment": "prod", "status": "SUCCEEDED"},
)


def legacy_state_v1():
    return {"systemInfo": deepcopy(LEGACY_SYSTEM_V1), "deployments": deepcopy(list(LEGACY_DEPLOYMENTS_V1)),
            "writeAttempts": 0, "getRequests": 0, "attemptLog": []}


def legacy_state_v2():
    return {"systemInfo": deepcopy(LEGACY_SYSTEM_V2), "deployments": deepcopy(list(LEGACY_DEPLOYMENTS_V2)),
            "writeAttempts": 0, "getRequests": 0, "attemptLog": []}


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
    path in logs and records goes through here, so a custom APPHUB_P703_STATE_DIR outside the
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
        "P703_USER_PASSWORD": secrets.token_hex(12),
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


def canonical_records_digest(records):
    """The package digest: sha256 over the canonical JSON of the record array (sorted keys,
    no incidental whitespace). The API carries the algorithm prefix; the database column
    stores bare lowercase hex."""
    canonical = json.dumps(records, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return "sha256:" + hashlib.sha256(canonical.encode()).hexdigest()


def bare_digest(digest):
    return digest[len("sha256:"):] if digest.startswith("sha256:") else digest


def build_package_document(package_id, records):
    return {"formatVersion": PACKAGE_FORMAT_VERSION,
            "packageId": package_id,
            "sourceDigest": canonical_records_digest(records),
            "records": records}


def deployment_record_from_payload(payload):
    """One DEPLOYMENT archive record derived from an exported deployment entry. Only fields
    present in the export are carried; nothing is invented."""
    if not isinstance(payload, dict) or "id" not in payload:
        raise SystemExit(f"deployment payload without id: {payload!r}")
    record = {"kind": "DEPLOYMENT", "sourceRecordId": str(payload["id"]),
              "sourceProjectId": "proj-1"}
    for field in ("environment", "pid", "status"):
        if payload.get(field) is not None:
            record[field] = payload[field]
    return record


def payload_by_id(payload, deployment_id):
    for item in payload:
        if isinstance(item, dict) and str(item.get("id")) == deployment_id:
            return item
    raise SystemExit(f"deployment {deployment_id} is not present in the exported payload")


def derive_delta_deployments(initial, final):
    """The per-record deployment diff between the planning and window-final exports:
    added / removed / changed ids by their exported id, plus the untouched ids."""
    if not isinstance(initial, list) or not isinstance(final, list):
        raise SystemExit("deployment payloads must be arrays to diff")
    def index_of(records):
        indexed = {}
        for item in records:
            if not isinstance(item, dict) or "id" not in item:
                raise SystemExit(f"deployment entry without id: {item!r}")
            indexed[str(item["id"])] = item
        return indexed
    before, after = index_of(initial), index_of(final)
    added = sorted(set(after) - set(before))
    removed = sorted(set(before) - set(after))
    changed = sorted(key for key in (set(before) & set(after)) if before[key] != after[key])
    return {"addedIds": added, "removedIds": removed, "changedIds": changed,
            "untouchedIds": sorted((set(before) & set(after)) - set(changed))}


def endpoint_digest_map(manifest):
    """Per-endpoint sha256/bytes/itemCount from an export manifest, keyed by endpoint path."""
    endpoints = {}
    for record in manifest.get("endpoints", []):
        endpoints[record["path"]] = {"sha256": record["sha256"], "bytes": record["bytes"],
                                     "itemCount": record.get("itemCount"), "status": record["status"]}
    return endpoints


def merge_endpoint_digests(initial_manifest, final_manifest):
    """The per-endpoint diff between the two export manifests: which endpoint content moved
    and by how much, keyed by path."""
    before = endpoint_digest_map(initial_manifest)
    after = endpoint_digest_map(final_manifest)
    if set(before) != set(after):
        raise SystemExit(f"the two exports cover different endpoints: "
                         f"{sorted(set(before) ^ set(after))}")
    changed = {}
    for path in sorted(before):
        if before[path] != after[path]:
            changed[path] = {"sha256Before": before[path]["sha256"],
                             "sha256After": after[path]["sha256"],
                             "bytesBefore": before[path]["bytes"],
                             "bytesAfter": after[path]["bytes"],
                             "itemCountBefore": before[path]["itemCount"],
                             "itemCountAfter": after[path]["itemCount"],
                             "contentChanged": before[path]["sha256"] != after[path]["sha256"]}
    return {"changedEndpoints": changed,
            "unchangedEndpoints": sorted(set(before) - set(changed))}


PROBE_SECRET_FIELD_MARKERS = ("token", "secret", "password", "credential")


def redact_probe_body(value, redacted):
    """Secret-named string fields keep their key and lose their value before any recorded
    body reaches a step or the evidence (same discipline as the P7-04 probe bodies)."""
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
    """The old system as a loopback stand-in: it serves exactly the read-only allowlist the
    export tool is allowed to touch, refuses every write verb with 423 and records each
    attempt - the double-write monitor. The state (system info, deployments, attempts) is
    held in the class attribute so the drill can advance it between the two exports."""

    state = None
    attempts_path = None

    def _answer(self, status, payload):
        data = json.dumps(payload, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _record_write_attempt(self):
        LegacyStandInHandler.state["writeAttempts"] += 1
        entry = {"atUtc": utc_now(), "method": self.command, "path": self.path}
        LegacyStandInHandler.state["attemptLog"].append(entry)
        if LegacyStandInHandler.attempts_path:
            with open(LegacyStandInHandler.attempts_path, "a") as out:
                out.write(json.dumps(entry) + "\n")

    def _refuse_write(self):
        self._record_write_attempt()
        self._answer(423, {"code": "WRITE_FACE_FROZEN",
                           "note": "the legacy write face is closed; this write attempt is "
                                   "recorded by the stand-in monitor"})

    def do_GET(self):  # noqa: N802 - http.server API
        if self.path == LEGACY_CONTROL_PATH:
            self._answer(200, LegacyStandInHandler.state)
            return
        LegacyStandInHandler.state["getRequests"] += 1
        if self.path.startswith("/api/system/info"):
            self._answer(200, LegacyStandInHandler.state["systemInfo"])
            return
        if self.path.startswith("/api/deployments"):
            self._answer(200, LegacyStandInHandler.state["deployments"])
            return
        self._answer(200, {"system": "legacy-stand-in", "path": self.path,
                           "note": "read answered by the loopback stand-in; not the real "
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


class ApiSession:
    """Small cookie-jar client for the real /api/v1 contract (mirrors cutover-abort-drill.py).

    One session per user, used from a single thread only. Login is rate-limited by the
    product (10 attempts per 60 s window per peer, successful attempts included), so the
    drill logs the admin in exactly once and reuses the session.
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
                status, content = response.status, response.read()
            etag = None
        except urllib.error.HTTPError as error:
            status, content = error.code, error.read()
            etag = None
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


class FinalImportDrill:
    def __init__(self):
        self.state = Path(os.environ.get("APPHUB_P703_STATE_DIR", str(ROOT / ".local/p703-import")))
        self.steps = self.state / "steps"
        self.workspace = self.state / "workspace"
        self.shared = self.state / "shared"
        self.exports = self.state / "exports"
        self.creds_path = self.state / "creds.env"
        self.api_port = int(os.environ.get("APPHUB_P703_API_PORT", str(DEFAULT_API_PORT)))
        self.mysql_port = int(os.environ.get("APPHUB_P703_MYSQL_PORT", str(DEFAULT_MYSQL_PORT)))
        self.legacy_port = int(os.environ.get("APPHUB_P703_LEGACY_PORT", str(DEFAULT_LEGACY_PORT)))
        self.api_origin = f"http://127.0.0.1:{self.api_port}"
        self.creds = {}
        self.engine = None
        self.api_jar = None
        self._legacy_server = None
        self.sessions = {}

    def log(self, message):
        print(f"[p703-import] {message}", flush=True)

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
        self.steps.mkdir(parents=True, exist_ok=True)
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
                            (self.legacy_port, "legacy stand-in")):
            if not port_is_free(port):
                raise SystemExit(f"port {port} ({label}) is already in use; the drill refuses to "
                                 "share ports with anything")
        java = subprocess.run([self.java_binary(), "-version"], capture_output=True, text=True)
        version_line = (java.stderr or java.stdout).splitlines()[0] if (java.stderr or java.stdout) else ""
        if '"21' not in version_line:
            raise SystemExit(f"Java 21 is required, found: {version_line or 'unknown'}")
        node = subprocess.run(["node", "--version"], capture_output=True, text=True)
        node_line = (node.stdout or node.stderr).strip()
        major = node_line.lstrip("v").split(".")[0]
        if node.returncode != 0 or not major.isdigit() or int(major) < 22:
            raise SystemExit(f"Node >= 22 is required for the export tool "
                             f"(type stripping), found: {node_line or 'none'}")
        self.log(f"preflight ok: engine {self.engine}, ports free, {version_line}, node {node_line}")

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
        if os.environ.get("APPHUB_P703_SKIP_BUILD") != "1":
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
        """Absolute jar path for phases invoked on their own (drill / evidence after a separate
        up): up.json records the name from the bring-up, and the file must exist."""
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
        for relative in ("secrets", "configs", "logs", "artifacts", "imports"):
            (self.shared / relative).mkdir(parents=True, exist_ok=True)
        (self.workspace / PROJECT_RELATIVE).mkdir(parents=True, exist_ok=True)
        self.exports.mkdir(parents=True, exist_ok=True)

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

    def start_legacy(self, state):
        LegacyStandInHandler.state = state
        LegacyStandInHandler.attempts_path = self.state / "legacy-write-attempts.jsonl"
        server = http.server.ThreadingHTTPServer(("127.0.0.1", self.legacy_port),
                                                 LegacyStandInHandler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self._legacy_server = server
        self.wait_http(f"http://127.0.0.1:{self.legacy_port}{LEGACY_CONTROL_PATH}",
                       "legacy stand-in", 15)
        self.log(f"legacy stand-in ready on 127.0.0.1:{self.legacy_port} "
                 "(never the real legacy service)")

    def advance_legacy_state(self, state):
        LegacyStandInHandler.state = state
        self.log("legacy stand-in state advanced (simulated legacy-side writes before the freeze)")

    def stop_stubs(self):
        if self._legacy_server is not None:
            self._legacy_server.shutdown()
            self._legacy_server.server_close()
            self._legacy_server = None
            self.log("legacy stand-in stopped")

    def down(self):
        self.stop_stubs()
        self.stop_process("api")
        self.docker("rm", "-f", MYSQL_CONTAINER, check=False)
        # A fresh 'up' rebuilds the database from zero, so the runtime tree resets with it.
        # Logs, steps and credentials stay for inspection.
        for directory in (self.workspace, self.shared, self.exports):
            if directory.exists():
                shutil.rmtree(directory)
        self.log(f"container removed; runtime state reset (workspace, shared state, exports); "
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
        process. No Runner: the import and reconciliation chain never executes a job."""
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
            "apiPort": self.api_port,
            "legacyPort": self.legacy_port,
            "apiJar": self.api_jar.name,
            "stateDirectory": display_path(self.state),
            "importPackageDirectory": display_path(self.shared / "imports"),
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

    def ensure_session(self, username, password):
        """One login per identity per rehearsal; the session is reused afterwards. Login is
        rate-limited (10 attempts per 60 s per peer, successful attempts included)."""
        if username not in self.sessions:
            session = ApiSession(self.api_origin)
            session.login(username, password)
            self.sessions[username] = session
        return self.sessions[username]

    def seed(self):
        """The rehearsal scope through the real API: the isolated workspace root and the
        designated favorites owner account. The fixture project row is the one exception -
        mirroring ci-e2e-seed.py, since projects are produced by scans or imports, never
        created by the contract."""
        self.require("up")
        self.creds = read_creds(self.creds_path)
        admin = self.ensure_session(ADMIN_USERNAME, self.creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"])
        status, me, _ = admin.call("GET", "/api/v1/auth/me", expect=200)
        if me["username"] != ADMIN_USERNAME:
            raise SystemExit(f"the admin session belongs to {me['username']}")

        status, roots, _ = admin.call("GET", "/api/v1/roots?page=0&size=50", expect=200)
        root = next((item for item in roots["items"]
                     if item["canonicalPath"] == str(self.workspace)), None)
        if root is None:
            status, root, _ = admin.call("POST", "/api/v1/roots",
                                         {"name": "P7-03 import workspace", "path": str(self.workspace)},
                                         expect=201)
        root_id = root["id"]

        # The contract cannot create projects (they arrive from scans or imports), so this row
        # mirrors ci-e2e-seed.py; every other write goes through the real API.
        self.sql("INSERT INTO projects (root_id, name, relative_path, path_hash, ecosystem, "
                 "framework, description, scan_status) "
                 f"SELECT {int(root_id)}, '{PROJECT_NAME}', '{PROJECT_RELATIVE}', "
                 f"SHA2('{PROJECT_RELATIVE}', 256), 'JAVA', 'Plain', 'P7-03 final import fixture', "
                 f"'SUCCEEDED' WHERE NOT EXISTS (SELECT 1 FROM projects WHERE root_id = {int(root_id)} "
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
        if OWNER_USERNAME not in by_username:
            admin.call("POST", "/api/v1/admin/users",
                       {"username": OWNER_USERNAME, "password": self.creds["P703_USER_PASSWORD"],
                        "displayName": OWNER_USERNAME, "globalRole": "USER"}, expect=201)
            status, users_view, _ = admin.call("GET", "/api/v1/admin/users?size=100", expect=200)
            by_username = {user["username"]: user for user in users_view["items"]}
        owner_id = by_username[OWNER_USERNAME]["id"]

        self.save_step("seed", {
            "rootId": root_id,
            "rootCanonicalPath": root["canonicalPath"],
            "projectId": project_id,
            "projectName": PROJECT_NAME,
            "projectRelativePath": PROJECT_RELATIVE,
            "sourceRoot": SOURCE_ROOT,
            "accounts": {"admin": ADMIN_USERNAME, "favoritesOwner": OWNER_USERNAME,
                         "favoritesOwnerUserId": owner_id},
        })
        self.log(f"rehearsal scope sealed: root #{root_id}, project #{project_id} "
                 f"({PROJECT_RELATIVE}), favorites owner {OWNER_USERNAME} (#{owner_id})")
        return admin

    # ------------------------------------------------------------------ export, package, import

    def run_export(self, label, destination):
        """The real export tool (node tools/legacy-export.ts) against the stand-in. Read-only
        by construction: only GET, only loopback, only the side-effect-free allowlist."""
        destination.mkdir(parents=True, exist_ok=True)
        result = subprocess.run(
            ["node", str(EXPORT_TOOL), "--base-url", f"http://127.0.0.1:{self.legacy_port}",
             "--out", str(destination)],
            cwd=ROOT, capture_output=True, text=True, timeout=120, env=self.environment())
        if result.returncode != 0:
            raise SystemExit(f"the {label} refused: "
                             f"{(result.stderr or result.stdout or '').strip()[:400]}")
        manifest = json.loads((destination / "legacy-export-manifest.json").read_text())
        payload_file = json.loads((destination / "legacy-export.json").read_text())
        if manifest["methodsUsed"] != ["GET"]:
            raise SystemExit(f"the {label} used methods {manifest['methodsUsed']}")
        not_ok = [record["path"] for record in manifest["endpoints"] if record["status"] != 200]
        if not_ok:
            raise SystemExit(f"the {label} saw non-200 endpoints: {not_ok}")
        return {"label": label, "atUtc": utc_now(),
                "payloads": payload_file["payloads"],
                "manifest": manifest,
                "payloadSha256": sha256_file(destination / "legacy-export.json"),
                "manifestSha256": sha256_file(destination / "legacy-export-manifest.json"),
                "files": [display_path(destination / "legacy-export.json"),
                          display_path(destination / "legacy-export-manifest.json")]}

    def stand_in_snapshot(self):
        return {"getRequests": LegacyStandInHandler.state["getRequests"],
                "writeAttempts": LegacyStandInHandler.state["writeAttempts"]}

    def export_record(self, exported, stand_in):
        """The trimmed export record kept in the steps and the evidence: the manifest facts
        that matter for reconciliation plus the stand-in's own counters."""
        manifest = exported["manifest"]
        return {"label": exported["label"], "atUtc": exported["atUtc"],
                "sourceDigest": manifest["sourceDigest"],
                "methodsUsed": manifest["methodsUsed"],
                "payloadSha256": exported["payloadSha256"],
                "manifestSha256": exported["manifestSha256"],
                "files": exported["files"],
                "endpoints": [{"path": record["path"], "status": record["status"],
                               "sha256": record["sha256"], "bytes": record["bytes"],
                               "itemCount": record["itemCount"],
                               "topLevelKeys": record["topLevelKeys"]}
                              for record in manifest["endpoints"]],
                "gaps": manifest["gaps"],
                "refusedPathCount": len(manifest["refusedPaths"]),
                "standInGetRequests": stand_in["getRequests"],
                "standInWriteAttempts": stand_in["writeAttempts"]}

    def stage_package(self, package_id, records):
        """Writes one staged import package (format version 1) into the configured package
        directory. The digest covers the canonical records array - exactly what the package
        store serves back and the import service compares."""
        document = build_package_document(package_id, records)
        path = self.shared / "imports" / f"{package_id}.json"
        path.write_text(json.dumps(document, ensure_ascii=False, indent=2) + "\n")
        return document, path

    def import_request(self, package_id, document, batch_size):
        seed = self.require("seed")
        return {"packageId": package_id, "sourceDigest": document["sourceDigest"],
                "rootMappings": [{"sourceRoot": SOURCE_ROOT, "rootId": seed["rootId"]}],
                "favoritesOwnerId": seed["accounts"]["favoritesOwnerUserId"],
                "batchSize": batch_size}

    def preview(self, admin, package_id, document, batch_size):
        request = self.import_request(package_id, document, batch_size)
        status, payload, _ = admin.call("POST", "/api/v1/admin/imports/preview", request, expect=200)
        return payload

    def submit_import(self, admin, package_id, document, batch_size, idempotency_key,
                      resume_after=None):
        request = self.import_request(package_id, document, batch_size)
        if resume_after is not None:
            request["resumeAfter"] = resume_after
        status, payload, _ = admin.call("POST", "/api/v1/admin/imports", request,
                                        {"Idempotency-Key": idempotency_key}, expect=201)
        return payload

    def import_negative(self, admin, label, request, expected_status, expected_code):
        """One fail-closed import attempt: the HTTP status and the ProblemDetail code must
        match exactly; a mismatch is a failure, never a softened pass."""
        status, payload, _ = admin.call("POST", "/api/v1/admin/imports", request,
                                        {"Idempotency-Key": "p703-negative"})
        code = (payload or {}).get("code")
        if status != expected_status or code != expected_code:
            raise SystemExit(f"{label}: expected {expected_status}/{expected_code}, "
                             f"got {status}/{code}: {str(payload)[:300]}")
        return {"label": label, "status": status, "code": code,
                "detail": (payload or {}).get("detail")}

    def probe_legacy_write(self, label, path, payload):
        """One write attempt against the frozen legacy face. The stand-in answers 423 and its
        monitor records the attempt; that recorded refusal is the double-write evidence."""
        redacted = []
        record = {"label": label, "method": "POST", "path": path, "atUtc": utc_now(),
                  "requestBody": redact_probe_body(payload, redacted)}
        data = json.dumps(payload).encode()
        request = urllib.request.Request(f"http://127.0.0.1:{self.legacy_port}{path}", data=data,
                                         method="POST",
                                         headers={"Content-Type": "application/json"})
        try:
            with LOOPBACK_OPENER.open(request, timeout=10) as response:
                status, content = response.status, response.read()
        except urllib.error.HTTPError as error:
            status, content = error.code, error.read()
        body = json.loads(content) if content else None
        record.update({"status": status, "code": (body or {}).get("code"),
                       "answer": redact_probe_body(body, redacted),
                       "redactedFields": sorted(set(redacted))})
        self.log(f"write probe '{label}' -> {status} {(body or {}).get('code')} "
                 "(recorded by the stand-in monitor)")
        return record

    # ------------------------------------------------------------------ the rehearsal chain

    def drill(self):
        """The cutover.md import chain on the isolated stack: the planning export while the
        legacy write face is still open; the bounded planning import (PARTIAL, resumed,
        replayed); the fail-closed negatives; the freeze marker with the live double-write
        monitor; the window-final export; the per-record delta; the delta import; and the
        SQL reconciliation of records, differences, the legacy-unverified list and the
        unrecoverable items."""
        self.require("up")
        self.creds = read_creds(self.creds_path)
        admin = self.seed()

        # --- the planning export, taken while the legacy write face is still open ----------
        self.start_legacy(legacy_state_v1())
        planning = self.run_export("planning export", self.exports / "planning")
        deploy_plan = planning["payloads"]["/api/deployments"]
        if [str(item.get("id")) for item in deploy_plan if isinstance(item, dict)] \
                != ["dep-1", "dep-2"]:
            raise SystemExit(f"the planning export saw unexpected deployments: {deploy_plan}")
        stand_in_plan = self.stand_in_snapshot()

        # dep-2 reports environment "docker": the importer never guesses docker intent, it
        # blocks the batch (AMBIGUOUS_ENVIRONMENT), so the entry is excluded from the batch
        # import and listed for human confirmation - never silently mapped into a release.
        excluded_entries = [{
            "sourceRecordId": "dep-2",
            "exportedPayload": payload_by_id(deploy_plan, "dep-2"),
            "reason": "environment 'docker' cannot be mapped automatically: the importer blocks "
                      "the whole batch (AMBIGUOUS_ENVIRONMENT) instead of guessing, so this "
                      "entry is excluded and awaits human confirmation",
        }]
        plan_records = [baseline_project_record(), baseline_script_record(),
                        deployment_record_from_payload(payload_by_id(deploy_plan, "dep-1")),
                        baseline_favorite_record()]
        plan_document, plan_path = self.stage_package(PACKAGE_PLAN, plan_records)
        plan_preview = self.preview(admin, PACKAGE_PLAN, plan_document, PLAN_BATCH_SIZE)
        if not plan_preview["valid"] or plan_preview["counts"]["rejected"] != 0:
            raise SystemExit(f"the planning package did not preview as valid: {plan_preview}")

        first = self.submit_import(admin, PACKAGE_PLAN, plan_document, PLAN_BATCH_SIZE,
                                   IMPORT_KEY_PLAN)
        first_counts = {"projects": 1, "scripts": 1, "favorites": 0, "legacyRecords": 1,
                        "rejected": 0}
        if first["status"] != "PARTIAL" or first["nextCheckpoint"] != "2:dep-1" \
                or first["counts"] != first_counts:
            raise SystemExit(f"the bounded first batch was not PARTIAL at 2:dep-1: {first}")
        resumed = self.submit_import(admin, PACKAGE_PLAN, plan_document, PLAN_BATCH_SIZE,
                                     IMPORT_KEY_PLAN, resume_after=first["nextCheckpoint"])
        final_counts = {"projects": 1, "scripts": 1, "favorites": 1, "legacyRecords": 1,
                        "rejected": 0}
        if resumed["status"] != "SUCCEEDED" or resumed["nextCheckpoint"] is not None \
                or resumed["counts"] != final_counts:
            raise SystemExit(f"the resumed planning import did not succeed: {resumed}")
        plan_warnings = sorted({issue["code"] for issue in resumed["issues"]
                                if issue["severity"] == "WARNING"})
        if "PID_REQUIRES_VERIFICATION" not in plan_warnings:
            raise SystemExit(f"the legacy PID was not flagged for re-verification: "
                             f"{resumed['issues']}")
        replay = self.submit_import(admin, PACKAGE_PLAN, plan_document, PLAN_BATCH_SIZE,
                                    IMPORT_KEY_PLAN)
        if replay["id"] != resumed["id"] or replay["status"] != resumed["status"] \
                or replay["counts"] != resumed["counts"]:
            raise SystemExit(f"the idempotent replay diverged from the stored batch: {replay}")

        # --- the fail-closed negatives, against the real import endpoint -------------------
        mismatch_request = self.import_request(PACKAGE_PLAN, plan_document, PLAN_BATCH_SIZE)
        mismatch_request["sourceDigest"] = "sha256:" + "0" * 64
        negatives = [
            self.import_negative(admin, "same digest with a different request",
                                 self.import_request(PACKAGE_PLAN, plan_document, 5),
                                 409, "CONFLICT"),
            self.import_negative(admin, "wrong digest", mismatch_request, 409, "DIGEST_MISMATCH"),
            self.import_negative(admin, "unknown package",
                                 self.import_request("p703-missing-volume", plan_document,
                                                     PLAN_BATCH_SIZE),
                                 404, "PACKAGE_NOT_FOUND"),
            self.import_negative(admin, "traversal in packageId",
                                 self.import_request("p703-plan-export/../etc/passwd",
                                                     plan_document, PLAN_BATCH_SIZE),
                                 400, "INVALID_REQUEST"),
        ]

        # --- the excluded entry, demonstrated as fail-closed --------------------------------
        negative_records = [baseline_project_record(),
                            deployment_record_from_payload(payload_by_id(deploy_plan, "dep-2"))]
        negative_document, _ = self.stage_package(PACKAGE_PLAN_NEGATIVE, negative_records)
        negative_preview = self.preview(admin, PACKAGE_PLAN_NEGATIVE, negative_document,
                                        PLAN_BATCH_SIZE)
        negative_errors = sorted({issue["code"] for issue in negative_preview["issues"]
                                  if issue["severity"] == "ERROR"})
        if negative_preview["valid"] or "AMBIGUOUS_ENVIRONMENT" not in negative_errors:
            raise SystemExit(f"the docker-flavoured package did not fail closed in preview: "
                             f"{negative_preview}")
        negative_result = self.submit_import(admin, PACKAGE_PLAN_NEGATIVE, negative_document,
                                             PLAN_BATCH_SIZE, "p703-plan-negative")
        if negative_result["status"] != "FAILED" or negative_result["counts"]["rejected"] != 1:
            raise SystemExit(f"the docker-flavoured package import was not FAILED: "
                             f"{negative_result}")

        # --- the maintenance window: the legacy side advances, then the freeze marker -------
        # The legacy side completed dep-3 before the window: a stand-in cannot produce its own
        # writes, so the advance is simulated explicitly and recorded as such. The freeze
        # marker then closes the write face; both write probes must meet 423 and the monitor
        # must record them.
        self.advance_legacy_state(legacy_state_v2())
        freeze_at = utc_now()
        attempts_before = LegacyStandInHandler.state["writeAttempts"]
        probes = [
            self.probe_legacy_write("self test after the freeze marker", "/api/projects/favorite",
                                    {"path": str(self.workspace)}),
            self.probe_legacy_write("simulated double write attempt", "/api/projects/stop",
                                    {"path": str(self.workspace)}),
        ]
        attempts_after = LegacyStandInHandler.state["writeAttempts"]
        if any(probe["status"] != 423 for probe in probes) \
                or attempts_after != attempts_before + len(probes):
            raise SystemExit(f"the freeze monitor did not record both probes as refused: {probes}")

        # --- the window-final export and the per-record delta --------------------------------
        final = self.run_export("window-final export", self.exports / "window-final")
        deploy_final = final["payloads"]["/api/deployments"]
        if [str(item.get("id")) for item in deploy_final if isinstance(item, dict)] \
                != ["dep-1", "dep-2", "dep-3"]:
            raise SystemExit(f"the window-final export saw unexpected deployments: {deploy_final}")
        stand_in_final = self.stand_in_snapshot()
        if stand_in_final["writeAttempts"] != attempts_after:
            raise SystemExit("the window-final export attempted a write against the frozen face")

        delta = derive_delta_deployments(deploy_plan, deploy_final)
        endpoint_diff = merge_endpoint_digests(planning["manifest"], final["manifest"])
        if delta != {"addedIds": ["dep-3"], "removedIds": [], "changedIds": [],
                     "untouchedIds": ["dep-1", "dep-2"]}:
            raise SystemExit(f"the deployment delta is not exactly +dep-3: {delta}")

        # --- the delta import ----------------------------------------------------------------
        # Prior mappings are read back only from the batch with the same digest, so a delta
        # package must carry the project records its dependent records resolve against. The
        # bare form is previewed first to record the finding, then the real delta package
        # (the project record plus dep-3) is imported.
        minimal_document, _ = self.stage_package(
            "p703-delta-minimal",
            [deployment_record_from_payload(payload_by_id(deploy_final, "dep-3"))])
        minimal_preview = self.preview(admin, "p703-delta-minimal", minimal_document,
                                       DELTA_BATCH_SIZE)
        minimal_errors = sorted({issue["code"] for issue in minimal_preview["issues"]
                                 if issue["severity"] == "ERROR"})
        if minimal_preview["valid"] or "UNRESOLVED_PROJECT" not in minimal_errors:
            raise SystemExit(f"the bare delta record was not blocked: {minimal_preview}")

        delta_records = [baseline_project_record(),
                         deployment_record_from_payload(payload_by_id(deploy_final, "dep-3"))]
        delta_document, delta_path = self.stage_package(PACKAGE_DELTA, delta_records)
        delta_result = self.submit_import(admin, PACKAGE_DELTA, delta_document, DELTA_BATCH_SIZE,
                                          IMPORT_KEY_DELTA)
        delta_counts = {"projects": 1, "scripts": 0, "favorites": 0, "legacyRecords": 1,
                        "rejected": 0}
        if delta_result["status"] != "SUCCEEDED" or delta_result["nextCheckpoint"] is not None \
                or delta_result["counts"] != delta_counts:
            raise SystemExit(f"the delta import did not succeed: {delta_result}")
        delta_warnings = sorted({issue["code"] for issue in delta_result["issues"]
                                 if issue["severity"] == "WARNING"})
        if "ABBREVIATED_ENVIRONMENT" not in delta_warnings:
            raise SystemExit(f"the abbreviated environment was not flagged: "
                             f"{delta_result['issues']}")
        delta_replay = self.submit_import(admin, PACKAGE_DELTA, delta_document, DELTA_BATCH_SIZE,
                                          IMPORT_KEY_DELTA)
        if delta_replay["id"] != delta_result["id"]:
            raise SystemExit(f"the delta replay created a second batch: {delta_replay}")

        record = {
            "planningExport": self.export_record(planning, stand_in_plan),
            "windowFinalExport": self.export_record(final, stand_in_final),
            "planPackage": {"id": PACKAGE_PLAN, "stagedPath": display_path(plan_path),
                            "sourceDigest": plan_document["sourceDigest"],
                            "recordCount": len(plan_records), "records": plan_records,
                            "preview": plan_preview},
            "planImport": {"batchId": resumed["id"], "first": first, "resumed": resumed,
                           "replay": replay, "warnings": plan_warnings},
            "negatives": negatives,
            "negativePackage": {"id": PACKAGE_PLAN_NEGATIVE, "records": negative_records,
                                "preview": negative_preview, "result": negative_result},
            "freeze": {"atUtc": freeze_at, "legacyStateAdvanced": "v2 (+dep-3 before the freeze)",
                       "probes": probes,
                       "writeAttempts": {"before": attempts_before, "after": attempts_after},
                       "note": "the stand-in models the frozen write face; freezing the real "
                               "legacy service requires the approved maintenance window and is "
                               "not performed by this drill"},
            "delta": {"deployments": delta, "endpoints": endpoint_diff},
            "minimalDeltaFinding": {"id": "p703-delta-minimal", "preview": minimal_preview,
                                    "note": "prior mappings are read only from the batch with "
                                            "the same digest, so a bare dep-3 record blocks with "
                                            "UNRESOLVED_PROJECT; the delta package must carry "
                                            "its project record"},
            "deltaPackage": {"id": PACKAGE_DELTA, "stagedPath": display_path(delta_path),
                             "sourceDigest": delta_document["sourceDigest"],
                             "recordCount": len(delta_records), "records": delta_records},
            "deltaImport": {"batchId": delta_result["id"], "result": delta_result,
                            "replay": delta_replay, "warnings": delta_warnings},
            "excluded": excluded_entries,
        }
        record["reconciliation"] = self.reconcile()
        self.save_step("drill", record)
        self.log("rehearsal chain complete: planning import, negatives, freeze, window-final "
                 "delta, delta import, reconciliation")
        return record

    # ------------------------------------------------------------------ reconciliation

    def reconcile(self):
        """The database facts, read straight from SQL: batches with their statuses and digests,
        archived records (all legacy-unverified), mappings, the designated favorite, the audit
        trail, and the zero counts on every table that would imply an execution happened."""
        def table_rows(statement):
            return [line.split("\t")
                    for line in self.sql(statement, database=DB_NAME).splitlines() if line]

        batches = [{"id": fields[0], "status": fields[1], "sourceDigest": fields[2]}
                   for fields in table_rows("SELECT id, status, source_digest FROM legacy_imports "
                                            "ORDER BY id;")]
        records = [{"importId": fields[0], "kind": fields[1], "sourceRecordId": fields[2],
                    "verified": fields[3] == "1"}
                   for fields in table_rows("SELECT import_id, kind, source_record_id, "
                                            "verified + 0 FROM legacy_records ORDER BY id;")]
        mappings = [{"importId": fields[0], "sourceProjectId": fields[1], "projectId": fields[2]}
                    for fields in table_rows("SELECT import_id, source_project_id, project_id "
                                             "FROM legacy_project_mappings ORDER BY id;")]
        favorites = [{"username": fields[0], "projectName": fields[1],
                      "projectRelativePath": fields[2]}
                     for fields in table_rows("SELECT u.username, p.name, p.relative_path "
                                              "FROM user_favorites f "
                                              "JOIN app_users u ON u.id = f.user_id "
                                              "JOIN projects p ON p.id = f.project_id "
                                              "ORDER BY u.username;")]
        audits = [{"batchTargetId": fields[0], "outcome": fields[1], "details": fields[2]}
                  for fields in table_rows("SELECT target_id, outcome, details FROM audit_events "
                                           "WHERE action = 'LEGACY_IMPORT' ORDER BY id;")]
        counts = {
            "legacyImports": int(self.sql_scalar("SELECT COUNT(*) FROM legacy_imports;")),
            "legacyRecords": int(self.sql_scalar("SELECT COUNT(*) FROM legacy_records;")),
            "legacyRecordsUnverified": int(self.sql_scalar(
                "SELECT COUNT(*) FROM legacy_records WHERE verified = b'0';")),
            "legacyProjectMappings": int(self.sql_scalar(
                "SELECT COUNT(*) FROM legacy_project_mappings;")),
            "orphanMappings": int(self.sql_scalar(
                "SELECT COUNT(*) FROM legacy_project_mappings m LEFT JOIN projects p "
                "ON p.id = m.project_id WHERE p.id IS NULL;")),
            "userFavorites": int(self.sql_scalar("SELECT COUNT(*) FROM user_favorites;")),
            "auditLegacyImportEvents": int(self.sql_scalar(
                "SELECT COUNT(*) FROM audit_events WHERE action = 'LEGACY_IMPORT';")),
            "deployments": int(self.sql_scalar("SELECT COUNT(*) FROM deployments;")),
            "executionJobs": int(self.sql_scalar("SELECT COUNT(*) FROM execution_jobs;")),
            "serviceInstances": int(self.sql_scalar("SELECT COUNT(*) FROM service_instances;")),
            "projectScripts": int(self.sql_scalar("SELECT COUNT(*) FROM project_scripts;")),
        }
        facts = {"atUtc": utc_now(), "batches": batches, "records": records, "mappings": mappings,
                 "favorites": favorites, "audit": audits, "counts": counts,
                 "dep1ArchivedPid": self.sql_scalar(
                     "SELECT JSON_UNQUOTE(JSON_EXTRACT(payload, '$.pid')) FROM legacy_records "
                     "WHERE source_record_id = 'dep-1';"),
                 "dep1ArchivedEnvironment": self.sql_scalar(
                     "SELECT JSON_UNQUOTE(JSON_EXTRACT(payload, '$.environment')) "
                     "FROM legacy_records WHERE source_record_id = 'dep-1';")}
        self.save_step("reconciliation", facts)
        self.log(f"reconciliation: {counts['legacyImports']} batches, "
                 f"{counts['legacyRecords']} archived records (all legacy-unverified), "
                 f"{counts['userFavorites']} favorite, {counts['auditLegacyImportEvents']} audits")
        return facts

    # ------------------------------------------------------------------ evidence

    def evidence(self):
        """Judge the rehearsal record and write E/P7/final-import-reconciliation-drill.json.
        The record stays a rehearsal: the production file without the -drill suffix is
        produced only inside a real maintenance window. A failing check is never softened."""
        up = self.require("up")
        self.require("seed")
        drill = self.require("drill")
        reconciliation = self.require("reconciliation")
        self.creds = read_creds(self.creds_path)
        cutover_sha = sha256_file(CUTOVER_DOC)

        planning = drill["planningExport"]
        final_export = drill["windowFinalExport"]
        plan_import = drill["planImport"]
        negative_package = drill["negativePackage"]
        delta_import = drill["deltaImport"]
        freeze = drill["freeze"]
        counts = reconciliation["counts"]
        plan_digest = drill["planPackage"]["sourceDigest"]
        delta_digest = drill["deltaPackage"]["sourceDigest"]
        negative_digest = negative_package["preview"]["sourceDigest"]
        owner = self.require("seed")["accounts"]["favoritesOwner"]

        checks = [
            {"name": "the cutover plan is the frozen revision (sha256 pin)",
             "passed": cutover_sha == CUTOVER_PLAN_SHA256,
             "detail": f"docs/cutover.md sha256 {cutover_sha}"},

            {"name": "the planning export is read-only (GET only) and complete",
             "passed": planning["methodsUsed"] == ["GET"]
                       and [e["path"] for e in planning["endpoints"]]
                           == ["/api/system/info", "/api/deployments"]
                       and all(e["status"] == 200 for e in planning["endpoints"])
                       and planning["endpoints"][1]["itemCount"] == 2,
             "detail": f"sourceDigest {planning['sourceDigest']}; deployments seen "
                       f"{planning['endpoints'][1]['itemCount']}; stand-in GETs "
                       f"{planning['standInGetRequests']}"},

            {"name": "the planning package stages the four archive records and previews valid",
             "passed": drill["planPackage"]["recordCount"] == 4
                       and drill["planPackage"]["preview"]["valid"]
                       and drill["planPackage"]["preview"]["counts"]
                           == {"projects": 1, "scripts": 1, "favorites": 1, "legacyRecords": 1,
                               "rejected": 0},
             "detail": f"digest {plan_digest}; records "
                       f"{[r['kind'] for r in drill['planPackage']['records']]}"},

            {"name": "the bounded first batch is PARTIAL at checkpoint 2:dep-1",
             "passed": plan_import["first"]["status"] == "PARTIAL"
                       and plan_import["first"]["nextCheckpoint"] == "2:dep-1"
                       and plan_import["first"]["counts"]["favorites"] == 0
                       and plan_import["first"]["counts"]["legacyRecords"] == 1,
             "detail": f"batch #{plan_import['batchId']} stopped at "
                       f"{plan_import['first']['nextCheckpoint']} with "
                       f"{plan_import['first']['counts']}"},

            {"name": "the resumed batch completes SUCCEEDED with the cumulative counts",
             "passed": plan_import["resumed"]["status"] == "SUCCEEDED"
                       and plan_import["resumed"]["nextCheckpoint"] is None
                       and plan_import["resumed"]["counts"] == {"projects": 1, "scripts": 1,
                                                                "favorites": 1, "legacyRecords": 1,
                                                                "rejected": 0},
             "detail": f"counts {plan_import['resumed']['counts']}"},

            {"name": "the replay returns the stored batch unchanged (idempotent)",
             "passed": plan_import["replay"]["id"] == plan_import["batchId"]
                       and plan_import["replay"]["status"] == plan_import["resumed"]["status"]
                       and plan_import["replay"]["counts"] == plan_import["resumed"]["counts"],
             "detail": f"replay of batch #{plan_import['batchId']} returned "
                       f"{plan_import['replay']['status']} without a new batch"},

            {"name": "every fail-closed negative answers its exact status and code",
             "passed": [(n["label"], n["status"], n["code"]) for n in drill["negatives"]]
                       == [("same digest with a different request", 409, "CONFLICT"),
                           ("wrong digest", 409, "DIGEST_MISMATCH"),
                           ("unknown package", 404, "PACKAGE_NOT_FOUND"),
                           ("traversal in packageId", 400, "INVALID_REQUEST")],
             "detail": "; ".join(f"{n['label']} -> {n['status']} {n['code']}"
                                 for n in drill["negatives"])},

            {"name": "the docker-flavoured entry fails closed: preview invalid, import FAILED, "
                     "nothing written",
             "passed": not negative_package["preview"]["valid"]
                       and any(issue["code"] == "AMBIGUOUS_ENVIRONMENT"
                               and issue["severity"] == "ERROR"
                               for issue in negative_package["preview"]["issues"])
                       and negative_package["result"]["status"] == "FAILED"
                       and negative_package["result"]["counts"]["rejected"] == 1,
             "detail": "dep-2 (environment 'docker'): preview valid=false, import FAILED with "
                       "rejected=1; the batch is fail-closed, never a guess"},

            {"name": "the freeze marker holds: both write probes refused 423 and recorded",
             "passed": all(probe["status"] == 423 and probe["code"] == "WRITE_FACE_FROZEN"
                           for probe in freeze["probes"])
                       and freeze["writeAttempts"]["after"]
                           == freeze["writeAttempts"]["before"] + len(freeze["probes"]),
             "detail": f"write attempts {freeze['writeAttempts']['before']} -> "
                       f"{freeze['writeAttempts']['after']} at {freeze['atUtc']}"},

            {"name": "the window-final export is read-only and sees the legacy-side advance",
             "passed": final_export["methodsUsed"] == ["GET"]
                       and all(e["status"] == 200 for e in final_export["endpoints"])
                       and final_export["endpoints"][1]["itemCount"] == 3
                       and final_export["standInWriteAttempts"]
                           == freeze["writeAttempts"]["after"],
             "detail": f"deployments {final_export['endpoints'][1]['itemCount']} items; write "
                       f"attempts still {final_export['standInWriteAttempts']} after the export"},

            {"name": "the deployment delta between the two exports is exactly +dep-3",
             "passed": drill["delta"]["deployments"] == {"addedIds": ["dep-3"], "removedIds": [],
                                                         "changedIds": [],
                                                         "untouchedIds": ["dep-1", "dep-2"]}
                       and set(drill["delta"]["endpoints"]["changedEndpoints"])
                           == {"/api/system/info", "/api/deployments"},
             "detail": f"added {drill['delta']['deployments']['addedIds']}; endpoints changed "
                       f"{sorted(drill['delta']['endpoints']['changedEndpoints'])}"},

            {"name": "the bare delta record is blocked (UNRESOLVED_PROJECT): a delta must carry "
                     "its project",
             "passed": not drill["minimalDeltaFinding"]["preview"]["valid"]
                       and any(issue["code"] == "UNRESOLVED_PROJECT"
                               and issue["severity"] == "ERROR"
                               for issue in drill["minimalDeltaFinding"]["preview"]["issues"]),
             "detail": "prior mappings are read only from the batch with the same digest; the "
                       "minimal form is recorded as a finding, the real delta carries the "
                       "project record"},

            {"name": "the delta import succeeds, replays to the same batch and warns on the "
                     "abbreviation",
             "passed": delta_import["result"]["status"] == "SUCCEEDED"
                       and delta_import["replay"]["id"] == delta_import["batchId"]
                       and "ABBREVIATED_ENVIRONMENT" in delta_import["warnings"]
                       and delta_import["result"]["counts"] == {"projects": 1, "scripts": 0,
                                                                "favorites": 0, "legacyRecords": 1,
                                                                "rejected": 0},
             "detail": f"batch #{delta_import['batchId']}: "
                       f"{delta_import['result']['counts']}; warnings {delta_import['warnings']}"},

            {"name": "the legacy PID is archived unverified and flagged for re-verification",
             "passed": "PID_REQUIRES_VERIFICATION" in plan_import["warnings"]
                       and reconciliation["dep1ArchivedPid"] == "4242"
                       and reconciliation["dep1ArchivedEnvironment"] == "production",
             "detail": f"dep-1 archived with pid {reconciliation['dep1ArchivedPid']} in "
                       f"{reconciliation['dep1ArchivedEnvironment']}; the warning list carries "
                       f"PID_REQUIRES_VERIFICATION"},

            {"name": "the database holds three batches with the exact digests and statuses",
             "passed": [batch["status"] for batch in reconciliation["batches"]]
                           == ["SUCCEEDED", "FAILED", "SUCCEEDED"]
                       and reconciliation["batches"][0]["sourceDigest"] == bare_digest(plan_digest)
                       and reconciliation["batches"][1]["sourceDigest"]
                           == bare_digest(negative_digest)
                       and reconciliation["batches"][2]["sourceDigest"] == bare_digest(delta_digest),
             "detail": "; ".join(f"#{b['id']} {b['status']} {b['sourceDigest'][:12]}..."
                                 for b in reconciliation["batches"])},

            {"name": "every archived record is legacy-unverified (verified=false)",
             "passed": sorted(record["sourceRecordId"] for record in reconciliation["records"])
                           == ["dep-1", "dep-3", "script-1"]
                       and all(not record["verified"] for record in reconciliation["records"])
                       and counts["legacyRecords"] == 3
                       and counts["legacyRecordsUnverified"] == 3,
             "detail": f"{counts['legacyRecords']} records, "
                       f"{counts['legacyRecordsUnverified']} unverified"},

            {"name": "the mappings resolve to the fixture project and the favorite belongs to "
                     "the designated owner",
             "passed": counts["legacyProjectMappings"] == 2 and counts["orphanMappings"] == 0
                       and counts["userFavorites"] == 1
                       and reconciliation["favorites"] == [{"username": owner,
                                                            "projectName": PROJECT_NAME,
                                                            "projectRelativePath": PROJECT_RELATIVE}],
             "detail": f"mappings {reconciliation['mappings']}; favorites "
                       f"{reconciliation['favorites']}"},

            {"name": "the audit trail covers every import call and stays silent on replay",
             "passed": [audit["outcome"] for audit in reconciliation["audit"]]
                           == ["PARTIAL", "SUCCEEDED", "FAILED", "SUCCEEDED"]
                       and counts["auditLegacyImportEvents"] == 4
                       and {audit["batchTargetId"] for audit in reconciliation["audit"]}
                           == {batch["id"] for batch in reconciliation["batches"]},
             "detail": f"{counts['auditLegacyImportEvents']} LEGACY_IMPORT events over "
                       f"{len(reconciliation['batches'])} batches; both replays wrote no audit"},

            {"name": "no execution residue on the isolated stack",
             "passed": counts["deployments"] == 0 and counts["executionJobs"] == 0
                       and counts["serviceInstances"] == 0 and counts["projectScripts"] == 0,
             "detail": f"deployments {counts['deployments']}, execution_jobs "
                       f"{counts['executionJobs']}, service_instances "
                       f"{counts['serviceInstances']}, project_scripts "
                       f"{counts['projectScripts']}"},

            {"name": "the unrecoverable items are recorded from the export manifest",
             "passed": len(planning["gaps"]) == 5 and planning["refusedPathCount"] == 16,
             "detail": "gap areas: " + "; ".join(gap["area"] for gap in planning["gaps"])},

            {"name": "the excluded entry awaits human confirmation and was never imported",
             "passed": [entry["sourceRecordId"] for entry in drill["excluded"]] == ["dep-2"]
                       and all(record["sourceRecordId"] != "dep-2"
                               for record in reconciliation["records"]),
             "detail": "dep-2 (docker) is listed with its exported payload and excluded; no "
                       "archive record for it exists"},
        ]

        payload = {
            "id": "P7-03",
            "title": "final import and delta reconciliation rehearsal (isolated)",
            "recordedAtUtc": utc_now(),
            "verdict": "pending",
            "confirmedBeforeExecution": {
                "source": "user authorization in this session (isolated rehearsal only)",
                "scope": "loopback stand-ins only: the legacy side is a stand-in stub and every "
                         "package is staged locally for this run",
                "notAuthorization": "this rehearsal is not a production freeze, export or import "
                                    "authorization; producing the real "
                                    "E/P7/final-import-reconciliation.json inside a maintenance "
                                    "window still needs the approval matrix in cutover.md",
            },
            "environment": {
                "engine": up["engine"],
                "mysql": up["mysqlPublished"],
                "api": f"127.0.0.1:{up['apiPort']} (apphub-api jar, Flyway disabled)",
                "legacy": f"127.0.0.1:{up['legacyPort']} (stand-in stub, never the real service)",
                "apiJar": up["apiJar"],
                "stateDirectory": up["stateDirectory"],
                "importPackageDirectory": up["importPackageDirectory"],
                "boundary": "loopback only; the real legacy service (127.0.0.1:3000), the "
                            "development stack (127.0.0.1:33306/:8081/:5174) and the shared "
                            "MySQL (127.0.0.1:3306) are never contacted",
            },
            "scenario": drill,
            "reconciliation": reconciliation,
            "unrecoverable": {
                "exportGaps": planning["gaps"],
                "refusedRouteCount": planning["refusedPathCount"],
                "inMemoryHistory": "the legacy service's in-memory history (uptime, transient "
                                   "state) is visible only in the exports and never restorable",
                "note": "the export tool's gap areas are recorded here instead of being assumed "
                        "empty",
            },
            "awaitingHumanConfirmation": {
                "excludedEntries": drill["excluded"],
                "note": "the docker-flavoured dep-2 is excluded and not imported: a docker "
                        "deployment needs a human decision, and no guess is made in its place",
            },
            "checks": checks,
            "references": {
                "steps": sorted(path.name for path in self.steps.glob("*.json")),
                "cutoverChecklist": {"path": "docs/cutover.md", "sha256": cutover_sha},
                "trialObservation": {"path": "docs/evidence/P7/trial-observation.json",
                                     "sha256": sha256_file(TRIAL_EVIDENCE)},
                "cutoverAbortAndRecovery": {
                    "path": "docs/evidence/P7/cutover-abort-and-recovery.json",
                    "sha256": sha256_file(ABORT_EVIDENCE)},
                "importDryRun": {"path": "docs/evidence/P2/import-dry-run.json",
                                 "sha256": sha256_file(IMPORT_DRY_RUN_EVIDENCE)},
                "readOnlyReconciliation": {
                    "path": "docs/evidence/P2/read-only-reconciliation.json",
                    "sha256": sha256_file(READ_ONLY_RECON_EVIDENCE)},
                "reproduce": "env JAVA_HOME=$PWD/.tools/java21 PATH=$PWD/.tools/java21/bin:$PATH "
                             "python3 tools/final-import-drill.py run "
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
        EVIDENCE_PATH.write_text(json.dumps(payload, ensure_ascii=False, indent=2,
                                            sort_keys=True) + "\n")
        self.log(f"evidence written to {display_path(EVIDENCE_PATH)}: verdict {payload['verdict']} "
                 f"({sum(1 for check in checks if check['passed'])}/{len(checks)} checks passed)")
        if not passed:
            failing = [check["name"] for check in checks if not check["passed"]]
            raise SystemExit("the rehearsal did not pass; failing checks: " + "; ".join(failing))

    def run(self):
        """up -> drill (which reconciles) -> evidence. Any failure leaves the stack up for
        inspection; 'down' stops it."""
        try:
            self.up()
            self.drill()
            self.evidence()
        except BaseException:
            self.log("the run stopped with an error; the stack is left up for inspection "
                     "(run 'down' to stop it)")
            raise
        self.log("P7-03 rehearsal complete; the stack is left up for inspection "
                 "(run 'down' to stop it)")


# ---------------------------------------------------------------------- fixture records

def baseline_project_record():
    """The PROJECT record the import maps onto the fixture row: the relative path is the
    string the seed hashed, and the source root is mapped explicitly - roots are never
    inferred."""
    return {"kind": "PROJECT", "sourceRecordId": "proj-1", "sourceProjectId": "proj-1",
            "sourceRoot": SOURCE_ROOT, "relativePath": PROJECT_RELATIVE}


def baseline_script_record():
    """One SCRIPT record: counted and archived as a legacy-unverified row like every other
    non-PROJECT record - never turned into an executable script or a project_scripts row."""
    return {"kind": "SCRIPT", "sourceRecordId": "script-1", "sourceProjectId": "proj-1",
            "name": "p703-fixture-script", "command": "echo p703"}


def baseline_favorite_record():
    """One FAVORITE record: it becomes a real favorite for the designated owner - explicitly
    owned, never anonymous archive filler."""
    return {"kind": "FAVORITE", "sourceRecordId": "fav-1", "sourceProjectId": "proj-1"}


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("command", choices=("preflight", "up", "drill", "evidence", "run",
                                            "down", "status"))
    arguments = parser.parse_args()
    drill = FinalImportDrill()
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
