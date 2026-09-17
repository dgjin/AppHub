#!/usr/bin/env python3
"""P6-04 controlled alert-delivery drill driver.

Drives the shipped monitoring configuration through a real Prometheus 3.0.1 and
Alertmanager 0.28.1 (official darwin-arm64 binaries under .tools/monitoring) in
front of an isolated API + MySQL, so "alerts are delivered, have handling steps
and a recovery confirmation" is recorded evidence instead of a claim:

  * Prometheus scrapes a loopback API on an isolated port. The only edit to the
    shipped deploy/monitoring/prometheus.yml is that target port (unified diff
    kept in the evidence); apphub-alerts.yml and alertmanager.yml are used
    byte-identical to the repository copies.
  * promtool and amtool validate the configurations before anything starts.
  * Alertmanager routes to the local webhook receiver the shipped config names
    (127.0.0.1:9095, the loopback-relay contract), and every delivery is kept
    verbatim.

Phases:
  backup-missing
      The configured backup directory starts empty -> apphub_backup_present=0 ->
      ApphubBackupMissing fires -> the runbook action runs for real (consistent
      mysqldump into the backup directory plus a checksum) -> delivered resolved.
  database-then-observation
      MySQL is stopped -> the refused read plays out on the refresh thread while every
      scrape keeps answering inside the bounded wait window, so Prometheus never loses
      the target -> apphub_db_up=0 fires ApphubDatabaseUnreachable, and the frozen
      observation ages out: NaN readings plus apphub_observation_fresh=0 fires
      ApphubObservationStale, while the backup signals stay real (they do not depend
      on the database) -> MySQL is restarted -> both resolved.

Structured logs: ECS samples are asserted from the production-profile API log (the
snapshot-failure warning carries the triggering request's traceId, checked against the
drill's own outage scrapes and otherwise recorded as collector-triggered) and from a
one-shot production-profile Runner start.

Isolated ports (the running development stack is never touched):
  api 8091, mysql 33308, prometheus 9090, alertmanager 9093, webhook 9095.

State, raw logs and the webhook stream stay under .local/monitor-drill/ (mode
600 credentials, never part of the evidence); the evidence file is
docs/evidence/P6/monitor-alert-drill.json.

Subcommands:
  run     full drill (~20-30 minutes; Alertmanager's shipped group_interval of 5m sets the pace
          between a firing delivery and its resolved confirmation); writes the evidence file
  down    stop the drill processes and remove the container (logs kept)
  status  print process and container state

Run: JAVA_HOME="$PWD/.tools/java21" python3 -B tools/monitor-alert-drill.py run
     (preflight verifies that java is 21+ and fails closed otherwise; the drill's
     java is $JAVA_HOME/bin/java, so a stale shell default can never be used)
"""

import argparse
import difflib
import hashlib
import json
import os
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
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

PROMETHEUS_DIR = ROOT / ".tools/monitoring/prometheus-3.0.1.darwin-arm64"
ALERTMANAGER_DIR = ROOT / ".tools/monitoring/alertmanager-0.28.1.darwin-arm64"

# Pins for the exact binaries this drill executes (verified against the official
# release checksums when downloaded; now must match on every run, fail closed).
BINARY_PINS = {
    PROMETHEUS_DIR / "prometheus": "709a34e7723a8985e6e2fde10d2bc679f23e4a85732e0e88475a1e45b118cbc7",
    PROMETHEUS_DIR / "promtool": "2ecbe2c70b97b502006e038134b2cb71435eac05957f51d0e2b6381cb73abef6",
    ALERTMANAGER_DIR / "alertmanager": "f8a3adfe1793e86faa7a3c19a5c98097f196f2479ff245e3d9411e24c03e5c2d",
    ALERTMANAGER_DIR / "amtool": "44f9a7cf0f42a67c87e046edaa6bff6324b7970cb923f47f10863e7cc288ea57",
}

SHIPPED_FILES = ("prometheus.yml", "apphub-alerts.yml", "alertmanager.yml")

# Metrics recorded in every evidence scrape; NaN is a value, never skipped.
RECORDED_METRICS = (
    "apphub_db_up",
    "apphub_observation_fresh",
    "apphub_observation_age_seconds",
    "apphub_jobs_queued",
    "apphub_jobs_oldest_queued_age_seconds",
    "apphub_jobs_expired_leases",
    "apphub_runners_registered",
    "apphub_service_instances_health_unknown",
    "apphub_backup_present",
    "apphub_backup_age_seconds",
)


def utc_now():
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        for chunk in iter(lambda: stream.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


class DrillFailure(Exception):
    """A drill assertion failed; the evidence is still written and the run fails."""


def metric_value(text, name):
    match = re.search(rf"^{re.escape(name)}\s+(\S+)$", text, re.MULTILINE)
    return match.group(1) if match else None


class WebhookReceiver(BaseHTTPRequestHandler):
    """The loopback relay the shipped alertmanager.yml posts to; records verbatim."""

    protocol_version = "HTTP/1.1"
    drill = None

    def do_POST(self):  # noqa: N802 (http.server API)
        length = int(self.headers.get("Content-Length", 0))
        body = self.rfile.read(length)
        try:
            payload = json.loads(body)
        except ValueError:
            payload = {"unparsable": body.decode(errors="replace")}
        WebhookReceiver.drill.deliveries.append(payload)
        with open(WebhookReceiver.drill.state / "webhook-received.jsonl", "a", encoding="utf-8") as out:
            out.write(json.dumps(payload, sort_keys=True) + "\n")
        self.send_response(200)
        self.send_header("Content-Length", "2")
        self.end_headers()
        self.wfile.write(b"ok")

    def log_message(self, *args):
        pass


class Drill:
    def __init__(self):
        self.state = ROOT / ".local/monitor-drill"
        self.api_port = int(os.environ.get("APPHUB_DRILL_API_PORT", "8091"))
        self.mysql_port = int(os.environ.get("APPHUB_DRILL_MYSQL_PORT", "33308"))
        self.prom_port = int(os.environ.get("APPHUB_DRILL_PROM_PORT", "9090"))
        self.am_port = int(os.environ.get("APPHUB_DRILL_AM_PORT", "9093"))
        self.hook_port = int(os.environ.get("APPHUB_DRILL_HOOK_PORT", "9095"))
        self.container = "apphub-monitor-drill-mysql"
        self.db_name = "apphub_drill"
        self.db_user = "apphub_api"
        self.events = []
        self.checks = []
        self.deliveries = []
        self.scrapes = {}
        self.phases = {}
        self.logs = {}
        self.configuration = {}
        self.isolation = {"devStack": {}}

    # ------------------------------------------------------------ reporting

    def log(self, message):
        print(f"[drill] {message}", flush=True)

    def event(self, what, detail=""):
        self.events.append({"at": utc_now(), "event": what, "detail": detail})
        self.log(f"{what}{' - ' + detail if detail else ''}")

    def check(self, name, passed, detail=""):
        self.checks.append({"name": name, "result": "passed" if passed else "failed", "detail": detail})
        if not passed:
            raise DrillFailure(f"{name}: {detail}")

    # -------------------------------------------------------------- runtime

    @property
    def environment(self):
        environment = dict(os.environ)
        environment.pop("DOCKER_CONTEXT", None)
        java_home = environment.get("JAVA_HOME")
        if java_home:
            environment["PATH"] = str(Path(java_home) / "bin") + os.pathsep + environment.get("PATH", "")
        return environment

    def java_binary(self):
        """The exact java the drill starts the API and Runner with; preflight checks its version."""
        java_home = self.environment.get("JAVA_HOME")
        return str(Path(java_home) / "bin/java") if java_home else "java"

    def docker(self, *arguments, check=True):
        return subprocess.run(["docker", *arguments], check=check, capture_output=True,
                              text=True, timeout=600, env=self.environment)

    def wait_http(self, url, label, timeout_seconds, expect=200):
        deadline = time.monotonic() + timeout_seconds
        last = None
        while time.monotonic() < deadline:
            try:
                with urllib.request.urlopen(urllib.request.Request(url), timeout=3) as response:
                    if expect is None or response.status == expect:
                        return response
            except (urllib.error.URLError, urllib.error.HTTPError, TimeoutError, ConnectionError) as error:
                last = error
            time.sleep(1)
        raise DrillFailure(f"{label} did not answer {url} within {timeout_seconds}s (last error: {last})")

    def http_get(self, url, timeout=15):
        with urllib.request.urlopen(urllib.request.Request(url), timeout=timeout) as response:
            return response.read().decode(), dict(response.headers)

    def prometheus_query(self, expression):
        # Prometheus answers 503 on /api/v1/* until it is fully ready; the
        # polling callers treat that as "not yet", never as a value.
        try:
            text, _ = self.http_get(
                f"http://127.0.0.1:{self.prom_port}/api/v1/query?query=" + urllib.parse.quote(expression))
        except urllib.error.HTTPError as error:
            if error.code == 503:
                return None
            raise
        result = json.loads(text)["data"]["result"]
        return result[0]["value"][1] if result else None

    def load_creds(self):
        path = self.state / "creds.env"
        creds = {}
        for line in path.read_text(encoding="utf-8").splitlines():
            if "=" in line and not line.startswith("#"):
                key, value = line.split("=", 1)
                creds[key] = value
        return creds

    def ensure_creds(self):
        path = self.state / "creds.env"
        if path.exists():
            return self.load_creds()
        creds = {
            "MYSQL_ROOT_PASSWORD": secrets.token_urlsafe(24),
            "MYSQL_PASSWORD": secrets.token_urlsafe(24),
            "APPHUB_SECRET_MASTER_KEY": secrets.token_urlsafe(32),
            "APPHUB_LOG_CURSOR_KEY": secrets.token_urlsafe(32),
        }
        descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(descriptor, "w") as out:
            for key, value in creds.items():
                out.write(f"{key}={value}\n")
        self.log(f"generated throwaway credentials {path} (mode 600, never evidence)")
        return creds

    def jar(self, module):
        jars = sorted((ROOT / f"backend/{module}/target").glob(f"{module}-*.jar"),
                      key=lambda path: path.stat().st_mtime)
        return jars[-1] if jars else None

    # ------------------------------------------------------------ preflight

    def preflight(self):
        self.state.mkdir(parents=True, exist_ok=True)
        try:
            version = self.docker("info", "--format", "{{.ServerVersion}}").stdout.strip()
        except (subprocess.CalledProcessError, FileNotFoundError, subprocess.TimeoutExpired) as error:
            raise DrillFailure(f"no reachable Docker engine: {error}")
        self.log(f"docker server {version}")
        self.configuration["dockerServer"] = version
        for path, pinned in BINARY_PINS.items():
            if not path.is_file():
                raise DrillFailure(f"missing drill binary {path}")
            actual = sha256_file(path)
            self.check(f"binary pin {path.name}", actual == pinned, f"sha256 {actual}")
        # The jars are compiled for Java 21; a stale JAVA_HOME would otherwise only
        # surface as an UnsupportedClassVersionError deep into the run, so verify here.
        java = self.java_binary()
        try:
            probe = subprocess.run([java, "-version"], capture_output=True, text=True,
                                   timeout=30, env=self.environment)
        except (FileNotFoundError, OSError, subprocess.TimeoutExpired) as error:
            raise DrillFailure(f"java not runnable at {java}: {error}")
        version_text = (probe.stderr or probe.stdout).strip()
        match = re.search(r'version "(\d+)', version_text)
        major = int(match.group(1)) if match else 0
        first_line = version_text.splitlines()[0] if version_text else "no output"
        self.check("the api and runner jars need java 21+", major >= 21, f"{java}: {first_line}")
        self.configuration["java"] = first_line
        for module in ("apphub-api", "apphub-runner"):
            jar = self.jar(module)
            if jar is None:
                raise DrillFailure(f"{module} jar missing; build it first "
                                   f"(./backend/mvnw -f backend/pom.xml -pl {module} -am package -DskipTests)")
            self.configuration.setdefault("jars", {})[module] = {
                "file": str(jar.relative_to(ROOT)), "sha256": sha256_file(jar)}
        # Record (never claim) the state of the known development-stack ports.
        for label, port in (("api", 8081), ("web", 5174), ("mysql", 33306)):
            reachable = self.port_open(port)
            self.isolation["devStack"][f"{label}:{port}"] = "listening" if reachable else "free"

    @staticmethod
    def port_open(port, host="127.0.0.1"):
        try:
            with socket.create_connection((host, port), timeout=2):
                return True
        except OSError:
            return False

    # -------------------------------------------------------------- prepare

    def prepare(self):
        self.ensure_creds()
        for name in ("api.log", "prometheus.log", "alertmanager.log", "webhook-received.jsonl",
                     "runner.log", "prometheus-copy.yml"):
            (self.state / name).unlink(missing_ok=True)
        for directory in ("prometheus-data", "alertmanager-data"):
            shutil.rmtree(self.state / directory, ignore_errors=True)
        # Phase 1 needs the configured backup directory to start empty; the
        # preflight check below fails closed if a previous run left a backup.
        backups = self.state / "backups"
        backups.mkdir(parents=True, exist_ok=True)
        for stale in backups.iterdir():
            stale.unlink()
        self.check("backup directory starts empty", not any(backups.iterdir()), str(backups))

        copies = self.state / "drill-config"
        copies.mkdir(exist_ok=True)
        shipped = {}
        for name in SHIPPED_FILES:
            source = ROOT / "deploy/monitoring" / name
            if not source.is_file():
                raise DrillFailure(f"shipped config deploy/monitoring/{name} is missing")
            shipped[name] = sha256_file(source)
            shutil.copy2(source, copies / name)
        self.configuration["shippedConfig"] = shipped

        # The single sanctioned edit: the scrape target moves to the drill port.
        original = (copies / "prometheus.yml").read_text(encoding="utf-8")
        edited = original.replace("127.0.0.1:8081", f"127.0.0.1:{self.api_port}")
        if edited == original:
            raise DrillFailure("prometheus.yml copy: target 127.0.0.1:8081 not found; refusing an unverified copy")
        (copies / "prometheus.yml").write_text(edited, encoding="utf-8")
        diff = list(difflib.unified_diff(original.splitlines(), edited.splitlines(),
                                         "deploy/monitoring/prometheus.yml", "drill/prometheus.yml", lineterm=""))
        (self.state / "prometheus-config.diff").write_text("\n".join(diff) + "\n", encoding="utf-8")
        self.configuration["prometheusCopyDiff"] = diff[2:] if len(diff) > 2 else diff
        for name in ("apphub-alerts.yml", "alertmanager.yml"):
            identical = sha256_file(copies / name) == shipped[name]
            self.check(f"{name} drill copy byte-identical", identical)
        self.configuration["alertmanagerConfigHash"] = shipped["alertmanager.yml"]
        self.configuration["alertRulesHash"] = shipped["apphub-alerts.yml"]

        # Official validators, on the exact files the tools will load.
        validations = {}
        commands = (
            ("promtool check config", [str(PROMETHEUS_DIR / "promtool"), "check", "config",
                                       str(copies / "prometheus.yml")]),
            ("promtool check rules", [str(PROMETHEUS_DIR / "promtool"), "check", "rules",
                                      str(copies / "apphub-alerts.yml")]),
            ("amtool check-config", [str(ALERTMANAGER_DIR / "amtool"), "check-config",
                                     str(copies / "alertmanager.yml")]),
        )
        for label, command in commands:
            result = subprocess.run(command, capture_output=True, text=True, check=False)
            output = (result.stdout + result.stderr).strip()
            validations[label] = {"exitCode": result.returncode, "output": output.splitlines()[:4]}
            self.check(f"{label}", result.returncode == 0, output.splitlines()[0] if output else "")
        self.configuration["staticValidation"] = validations

    # ------------------------------------------------------------ lifecycle

    def mysql_up(self):
        creds = self.load_creds()
        self.docker("rm", "-f", self.container, check=False)
        self.docker("run", "-d", "--name", self.container,
                    "-e", f"MYSQL_ROOT_PASSWORD={creds['MYSQL_ROOT_PASSWORD']}",
                    "-e", f"MYSQL_DATABASE={self.db_name}",
                    "-e", f"MYSQL_USER={self.db_user}",
                    "-e", f"MYSQL_PASSWORD={creds['MYSQL_PASSWORD']}",
                    "-p", f"127.0.0.1:{self.mysql_port}:3306",
                    "mysql:8.4", "--log-bin-trust-function-creators=1")
        self.event("mysql container started", f"mysql:8.4 on 127.0.0.1:{self.mysql_port}")

    def mysql_wait(self, timeout_seconds=240):
        creds = self.load_creds()
        deadline = time.monotonic() + timeout_seconds
        while time.monotonic() < deadline:
            ping = self.docker("exec", "-e", f"MYSQL_PWD={creds['MYSQL_ROOT_PASSWORD']}", self.container,
                               "mysqladmin", "ping", "--silent", check=False)
            if ping.returncode == 0:
                return
            time.sleep(2)
        raise DrillFailure("MySQL did not become ready")

    def mysql_status(self):
        return self.docker("inspect", "-f", "{{.State.Status}}", self.container, check=False).stdout.strip()

    def api_up(self):
        creds = self.load_creds()
        jar = ROOT / self.configuration["jars"]["apphub-api"]["file"]
        log_path = self.state / "api.log"
        environment = self.environment
        environment.update({
            "APPHUB_DB_URL": f"jdbc:mysql://127.0.0.1:{self.mysql_port}/{self.db_name}?connectionTimeZone=UTC",
            "APPHUB_DB_USERNAME": self.db_user,
            "APPHUB_DB_PASSWORD": creds["MYSQL_PASSWORD"],
            "APPHUB_BOOTSTRAP_ADMIN_USERNAME": "admin",
            "APPHUB_BOOTSTRAP_ADMIN_PASSWORD": secrets.token_urlsafe(24),
            "APPHUB_API_ADDRESS": "127.0.0.1",
            "APPHUB_API_PORT": str(self.api_port),
            "APPHUB_CONFIG_STORE_DIRECTORY": str(self.state / "api-state/configs"),
            "APPHUB_SECRET_STORE_DIRECTORY": str(self.state / "api-state/secrets"),
            "APPHUB_SECRET_MASTER_KEY": creds["APPHUB_SECRET_MASTER_KEY"],
            "APPHUB_LOG_DIRECTORY": str(self.state / "api-state/logs"),
            "APPHUB_LOG_CURSOR_KEY": creds["APPHUB_LOG_CURSOR_KEY"],
            "APPHUB_SECURITY_METRICS_ALLOW": "127.0.0.1",
            "APPHUB_OPS_STALENESS_SECONDS": "60",
            "APPHUB_OPS_REFRESH_SECONDS": "5",
            "APPHUB_OPS_BACKUP_DIRECTORY": str(self.state / "backups"),
            "APPHUB_OPS_DISK_PATHS": str(self.state),
        })
        for directory in ("api-state/configs", "api-state/secrets", "api-state/logs", "backups"):
            (self.state / directory).mkdir(parents=True, exist_ok=True)
        java = self.java_binary()
        with open(log_path, "w") as log_file:
            process = subprocess.Popen(
                [java, "-jar", str(jar), "--spring.profiles.active=production",
                 "--spring.flyway.enabled=true"],
                cwd=ROOT, env=environment, stdout=log_file, stderr=subprocess.STDOUT,
                start_new_session=True)
        (self.state / "api.pid").write_text(f"{process.pid}\n")
        deadline = time.monotonic() + 180
        while time.monotonic() < deadline:
            try:
                text, _ = self.http_get(f"http://127.0.0.1:{self.api_port}/actuator/prometheus", timeout=3)
                if "apphub_backup_present" in text:
                    self.event("apphub-api ready (production profile)",
                               f"127.0.0.1:{self.api_port}, flyway overridden on for the empty drill schema")
                    return
            except (urllib.error.URLError, TimeoutError, ConnectionError):
                pass
            time.sleep(2)
        raise DrillFailure(f"apphub-api did not expose metrics; see {log_path}")

    def receiver_start(self):
        WebhookReceiver.drill = self
        server = ThreadingHTTPServer(("127.0.0.1", self.hook_port), WebhookReceiver)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.event("webhook receiver listening", f"127.0.0.1:{self.hook_port}/apphub-alerts")

    def alertmanager_up(self):
        log_path = self.state / "alertmanager.log"
        with open(log_path, "w") as log_file:
            process = subprocess.Popen(
                [str(ALERTMANAGER_DIR / "alertmanager"),
                 "--config.file=" + str(self.state / "drill-config/alertmanager.yml"),
                 "--storage.path=" + str(self.state / "alertmanager-data"),
                 "--web.listen-address=127.0.0.1:" + str(self.am_port)],
                cwd=ROOT, stdout=log_file, stderr=subprocess.STDOUT, start_new_session=True)
        (self.state / "alertmanager.pid").write_text(f"{process.pid}\n")
        self.wait_http(f"http://127.0.0.1:{self.am_port}/-/ready", "alertmanager", 60)

    def prometheus_up(self):
        log_path = self.state / "prometheus.log"
        with open(log_path, "w") as log_file:
            process = subprocess.Popen(
                [str(PROMETHEUS_DIR / "prometheus"),
                 "--config.file=" + str(self.state / "drill-config/prometheus.yml"),
                 "--storage.tsdb.path=" + str(self.state / "prometheus-data"),
                 "--web.listen-address=127.0.0.1:" + str(self.prom_port)],
                cwd=ROOT, stdout=log_file, stderr=subprocess.STDOUT, start_new_session=True)
        (self.state / "prometheus.pid").write_text(f"{process.pid}\n")
        self.wait_http(f"http://127.0.0.1:{self.prom_port}/-/healthy", "prometheus", 60)

    def wait_first_scrape(self, timeout_seconds=90):
        deadline = time.monotonic() + timeout_seconds
        while time.monotonic() < deadline:
            if self.prometheus_query('up{job="apphub-api"}') == "1":
                self.event("prometheus scraping apphub-api", f"up{{job=apphub-api}} == 1")
                return
            time.sleep(3)
        raise DrillFailure("prometheus never reported up{job=apphub-api} == 1")

    # ------------------------------------------------------------------ http

    def scrape(self, label):
        started = time.monotonic()
        text, headers = self.http_get(f"http://127.0.0.1:{self.api_port}/actuator/prometheus")
        elapsed_ms = int((time.monotonic() - started) * 1000)
        snapshot = {"at": utc_now(), "traceId": headers.get("X-Trace-Id"), "elapsedMs": elapsed_ms}
        for name in RECORDED_METRICS:
            snapshot[name] = metric_value(text, name)
        self.scrapes[label] = snapshot
        return snapshot

    def expect_metric(self, label, snapshot, name, expected):
        actual = snapshot.get(name)
        self.check(f"{label}: {name} == {expected}", actual == expected, f"observed {actual}")

    # ------------------------------------------------------------- delivery

    def wait_delivery(self, alertname, status, timeout_seconds, label):
        deadline = time.monotonic() + timeout_seconds
        while time.monotonic() < deadline:
            for payload in list(self.deliveries):
                for alert in payload.get("alerts", []):
                    if alert.get("labels", {}).get("alertname") == alertname \
                            and alert.get("status") == status:
                        self.event(f"{label}: {alertname} {status} delivered", alert.get("startsAt", ""))
                        return payload, alert
            time.sleep(5)
        raise DrillFailure(f"{label}: no {status} delivery for {alertname} within {timeout_seconds}s")

    @staticmethod
    def delivery_digest(payload, alert):
        labels = alert.get("labels", {})
        annotations = alert.get("annotations", {})
        return {
            "receiver": payload.get("receiver"),
            "status": alert.get("status"),
            "alertname": labels.get("alertname"),
            "severity": labels.get("severity"),
            "startsAt": alert.get("startsAt"),
            "endsAt": alert.get("endsAt"),
            "summary": annotations.get("summary"),
            "runbook": annotations.get("runbook"),
            "fingerprint": alert.get("fingerprint"),
        }

    # --------------------------------------------------------------- phases

    def phase_backup(self):
        phase = self.phases["backup-missing"] = {"signal": "apphub_backup_present", "runbook": "docs/operations.md#apphubbackupmissing"}
        snapshot = self.scrape("backup-before")
        self.expect_metric("backup-before", snapshot, "apphub_backup_present", "0.0")
        snapshot_prom = self.prometheus_query("apphub_backup_present")
        self.check("prometheus sees apphub_backup_present == 0", snapshot_prom in ("0", "0.0"),
                   f"observed {snapshot_prom}")
        phase["firing"] = {"scrape": snapshot, "prometheusValue": snapshot_prom}

        payload, alert = self.wait_delivery("ApphubBackupMissing", "firing", 330, "backup-missing")
        phase["firing"]["delivery"] = self.delivery_digest(payload, alert)

        # Runbook action, executed for real: a consistent-point dump into the
        # configured backup directory plus its checksum. The password travels
        # in MYSQL_PWD, never on a command line that reaches the evidence.
        creds = self.load_creds()
        stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
        dump = self.state / "backups" / f"apphub-drill-{stamp}.sql"
        with open(dump, "wb") as out:
            result = subprocess.run(
                ["docker", "exec", "-e", f"MYSQL_PWD={creds['MYSQL_ROOT_PASSWORD']}", self.container,
                 "mysqldump", "-u", "root", "--single-transaction", "--databases", self.db_name],
                stdout=out, stderr=subprocess.PIPE, env=self.environment, check=False)
        digest = sha256_file(dump)
        (dump.parent / (dump.name + ".sha256")).write_text(f"{digest}  {dump.name}\n", encoding="utf-8")
        phase["response"] = {
            "runbook": "docs/operations.md#apphubbackupmissing",
            "action": "consistent-point dump into the configured backup directory with checksum",
            "evidence": {
                "mysqldumpExitCode": result.returncode,
                "mysqldumpStderr": result.stderr.decode(errors="replace").strip()[:200],
                "backupFile": str(dump.relative_to(ROOT)),
                "backupBytes": dump.stat().st_size,
                "backupSha256": digest,
                "checksumFile": str((dump.parent / (dump.name + ".sha256")).relative_to(ROOT)),
            },
        }
        self.check("backup produced non-empty dump", result.returncode == 0 and dump.stat().st_size > 10_000,
                   f"{dump.stat().st_size} bytes, exit {result.returncode}")
        self.event("runbook action: consistent backup written", f"{dump.name} ({dump.stat().st_size} bytes)")

        deadline = time.monotonic() + 120
        while time.monotonic() < deadline:
            snapshot_after = self.scrape("backup-after")
            if snapshot_after.get("apphub_backup_present") == "1.0":
                break
            time.sleep(5)
        else:
            raise DrillFailure("apphub_backup_present never returned to 1.0 after the backup")
        self.expect_metric("backup-after", self.scrapes["backup-after"], "apphub_backup_present", "1.0")
        age = self.scrapes["backup-after"].get("apphub_backup_age_seconds")
        self.check("backup-after: apphub_backup_age_seconds is real", age not in (None, "NaN"), f"observed {age}")

        payload, alert = self.wait_delivery("ApphubBackupMissing", "resolved", 420, "backup-missing")
        phase["recovery"] = {"scrape": self.scrapes["backup-after"], "delivery": self.delivery_digest(payload, alert)}

    def phase_database(self):
        phase = self.phases["database-then-observation"] = {
            "signals": ["apphub_db_up", "apphub_observation_fresh"],
            "runbook": ["docs/operations.md#apphubdatabaseunreachable", "docs/operations.md#apphubobservationstale"]}

        stopped_at = time.monotonic()
        self.docker("stop", self.container)
        self.event("mysql stopped (fault injected)", f"container state {self.mysql_status()}")

        # The metrics endpoint must survive its database: the refused read plays out on the
        # refresh thread and every scrape below answers inside the bounded wait window,
        # well under Prometheus's 15s scrape timeout. The signals that describe the outage
        # are never the ones lost to it.
        time.sleep(max(0, 20 - (time.monotonic() - stopped_at)))
        early = self.scrape("database-outage-early")
        self.check("database-outage-early: scrape answered inside the wait window",
                   early["elapsedMs"] < 10_000,
                   f"answered in {early['elapsedMs']}ms; db_up={early.get('apphub_db_up')}")
        self.check("database-outage-early: prometheus still reports the target up",
                   self.prometheus_query('up{job="apphub-api"}') == "1", "")
        phase["firing"] = {"earlyScrape": early}

        # db_up flips to 0 only when the failed background refresh lands (a pool burning its
        # whole connection timeout on a database that is gone), so poll for the truth instead
        # of guessing when it arrives; sample prometheus up{} on the way.
        up_samples = []
        deadline = time.monotonic() + 180
        unreachable = None
        while time.monotonic() < deadline:
            snapshot = self.scrape("database-outage-polling")
            up_samples.append(self.prometheus_query('up{job="apphub-api"}'))
            if snapshot.get("apphub_db_up") == "0.0":
                unreachable = dict(snapshot)
                break
            time.sleep(5)
        if unreachable is None:
            raise DrillFailure("apphub_db_up never reported 0.0 after the database was stopped")
        phase["firing"]["unreachableScrape"] = unreachable
        self.event("apphub_db_up reports the refusal", f"{int(time.monotonic() - stopped_at)}s after the stop")

        # Past the staleness window the frozen reading reports unknown instead of its last
        # value, while the filesystem signal stays measured (it never needed the database).
        deadline = time.monotonic() + 150
        aged = None
        while time.monotonic() < deadline:
            snapshot = self.scrape("database-outage-aged")
            up_samples.append(self.prometheus_query('up{job="apphub-api"}'))
            if snapshot.get("apphub_observation_fresh") == "0.0":
                aged = dict(snapshot)
                break
            time.sleep(5)
        if aged is None:
            raise DrillFailure("apphub_observation_fresh never reported 0.0 while the database was down")
        self.expect_metric("database-outage-aged", aged, "apphub_jobs_queued", "NaN")
        self.expect_metric("database-outage-aged", aged, "apphub_backup_present", "1.0")
        phase["firing"]["agedScrape"] = aged
        # up==1 on every sample means the scrape timeout was never hit while the database
        # was down: the outage never took the signals that describe it with it.
        self.check("prometheus never lost the api target during the outage",
                   all(sample == "1" for sample in up_samples), f"up samples {up_samples}")

        status = self.mysql_status()
        self.check("mysql container reports exited", status == "exited", f"observed {status}")
        phase["response"] = {
            "runbook": ["docs/operations.md#apphubdatabaseunreachable",
                        "docs/operations.md#apphubobservationstale"],
            "action": "confirmed the database really is down (container state + refused TCP connect)",
            "evidence": {"containerState": status, "connectError": self.connect_error(self.mysql_port)},
        }

        payload, alert = self.wait_delivery("ApphubDatabaseUnreachable", "firing", 330, "database-outage")
        phase["firing"]["databaseDelivery"] = self.delivery_digest(payload, alert)
        payload, alert = self.wait_delivery("ApphubObservationStale", "firing", 330, "database-outage")
        phase["firing"]["observationDelivery"] = self.delivery_digest(payload, alert)

        # Recovery: bring the database back; the observation refreshes on the next
        # scrape-driven export and both alerts resolve. Polled, not guessed.
        started_at = time.monotonic()
        self.docker("start", self.container)
        self.mysql_wait()
        self.event("mysql restarted", "recovery action")
        deadline = time.monotonic() + 150
        recovered = None
        while time.monotonic() < deadline:
            snapshot = self.scrape("database-recovered")
            if snapshot.get("apphub_db_up") == "1.0" and snapshot.get("apphub_observation_fresh") == "1.0":
                recovered = dict(snapshot)
                break
            time.sleep(5)
        if recovered is None:
            raise DrillFailure("apphub_db_up never returned to 1.0 after the database was restarted")
        self.event("recovery confirmed", f"{int(time.monotonic() - started_at)}s after the restart")
        self.expect_metric("database-recovered", recovered, "apphub_db_up", "1.0")
        self.expect_metric("database-recovered", recovered, "apphub_observation_fresh", "1.0")
        self.expect_metric("database-recovered", recovered, "apphub_jobs_queued", "0.0")
        self.expect_metric("database-recovered", recovered, "apphub_backup_present", "1.0")

        payload, alert = self.wait_delivery("ApphubDatabaseUnreachable", "resolved", 450, "database-outage")
        phase["recovery"] = {"scrape": recovered, "databaseDelivery": self.delivery_digest(payload, alert)}
        payload, alert = self.wait_delivery("ApphubObservationStale", "resolved", 450, "database-outage")
        phase["recovery"]["observationDelivery"] = self.delivery_digest(payload, alert)

    @staticmethod
    def connect_error(port):
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=3):
                return "connected (unexpected during an outage)"
        except OSError as error:
            return f"{type(error).__name__}: {error}"

    # ---------------------------------------------------------------- logs

    def structured_logs(self):
        records = []
        for line in (self.state / "api.log").read_text(encoding="utf-8", errors="replace").splitlines():
            try:
                records.append(json.loads(line))
            except ValueError:
                pass
        levels = {}
        for record in records:
            level = record.get("log", {}).get("level", "?")
            levels[level] = levels.get(level, 0) + 1
        startup = next((record for record in records
                        if "Starting AppHubApiApplication" in str(record.get("message"))), None)
        self.check("api log has the ECS startup line", startup is not None, f"{len(records)} JSON lines")
        self.check("api startup line names the service", startup.get("service", {}).get("name") == "apphub-api",
                   json.dumps(startup.get("service", {}), sort_keys=True))
        self.check("api startup line carries service.environment=production",
                   startup.get("service", {}).get("environment") == "production", "")
        self.check("api startup line carries ecs.version",
                   startup.get("ecs", {}).get("version") not in (None, ""), "")

        failing = next((record for record in records
                        if "database read failed" in str(record.get("message"))), None)
        recovered = next((record for record in records
                          if "database read recovered" in str(record.get("message"))), None)
        self.check("api log carries the snapshot-failure warning", failing is not None, "")
        self.check("api log carries the snapshot-recovered line", recovered is not None, "")
        # The warning is written on the refresh thread with the triggering request's MDC, so
        # its traceId must be a real request id. The collector scrapes the same endpoint, so
        # the attempt may have been started by either client: a match with one of the drill's
        # outage scrapes is recorded as such, and otherwise the id is recorded as belonging
        # to the collector's scrape instead of being asserted to be the drill's.
        outage_trace_ids = {snapshot.get("traceId") for label, snapshot in self.scrapes.items()
                            if label.startswith("database-outage") and snapshot.get("traceId")}
        failure_trace_id = failing.get("traceId") if failing else None
        drill_started = failure_trace_id in outage_trace_ids
        self.check("the snapshot-failure warning carries the triggering request's traceId",
                   failure_trace_id not in (None, ""),
                   f"{failure_trace_id} ({'a drill scrape' if drill_started else 'a collector scrape'})")
        redact = ("stack_trace",)

        def sample(record):
            trimmed = {key: value for key, value in record.items() if key not in redact}
            if isinstance(trimmed.get("error"), dict):
                trimmed["error"] = {key: value for key, value in trimmed["error"].items() if key not in redact}
            return trimmed

        self.logs["api"] = {
            "jsonLines": len(records),
            "levels": levels,
            "startupSample": sample(startup),
            "snapshotFailureSample": sample(failing),
            "snapshotRecoveredSample": sample(recovered),
            "failureTraceId": failure_trace_id,
            "failureTraceIdWasDrillScrape": drill_started,
        }

        # One-shot production Runner: reconcile, then the disabled drive loop ends it.
        creds = self.load_creds()
        runner_jar = ROOT / self.configuration["jars"]["apphub-runner"]["file"]
        environment = self.environment
        environment.update({
            "APPHUB_DB_URL": f"jdbc:mysql://127.0.0.1:{self.mysql_port}/{self.db_name}?connectionTimeZone=UTC",
            "APPHUB_RUNNER_DB_USERNAME": self.db_user,
            "APPHUB_RUNNER_DB_PASSWORD": creds["MYSQL_PASSWORD"],
            "APPHUB_RUNNER_IDENTITY": "drill-runner",
            "APPHUB_RUNNER_LOG_DIRECTORY": str(self.state / "runner-logs"),
            "APPHUB_RUNNER_DRIVE_LOOP": "false",
        })
        (self.state / "runner-logs").mkdir(exist_ok=True)
        java = self.java_binary()
        runner_log = self.state / "runner.log"
        with open(runner_log, "w") as log_file:
            process = subprocess.Popen(
                [java, "-jar", str(runner_jar), "--spring.profiles.active=production"],
                cwd=ROOT, env=environment, stdout=log_file, stderr=subprocess.STDOUT)
            try:
                exit_code = process.wait(timeout=120)
            except subprocess.TimeoutExpired:
                process.kill()
                exit_code = -9
        self.check("runner one-shot exited cleanly", exit_code == 0, f"exit code {exit_code}")
        runner_records = []
        for line in runner_log.read_text(encoding="utf-8", errors="replace").splitlines():
            try:
                runner_records.append(json.loads(line))
            except ValueError:
                pass
        reconciled = next((record for record in runner_records
                           if "reconciled" in str(record.get("message"))), None)
        self.check("runner log has the reconcile line", reconciled is not None,
                   f"{len(runner_records)} JSON lines, exit {exit_code}")
        self.check("runner line names the runner service",
                   reconciled.get("service", {}).get("name") == "apphub-runner",
                   json.dumps(reconciled.get("service", {}), sort_keys=True))
        self.check("runner line carries service.environment=production",
                   reconciled.get("service", {}).get("environment") == "production", "")
        self.logs["runner"] = {
            "jsonLines": len(runner_records),
            "exitCode": exit_code,
            "reconcileSample": {key: value for key, value in reconciled.items() if key != "tags"},
        }

    # ------------------------------------------------------------- evidence

    def evidence(self):
        passed = [check for check in self.checks if check["result"] == "passed"]
        delivered = []
        for phase in self.phases.values():
            for section in ("firing", "recovery"):
                for value in (phase.get(section) or {}).values():
                    if isinstance(value, dict) and value.get("alertname"):
                        delivered.append(f"{value['alertname']}:{value['status']}")
        return {
            "ticket": "P6-04",
            "title": "Monitoring and alerting: alert delivery, handling steps and recovery "
                     "confirmation exercised with real Prometheus and Alertmanager",
            "date": utc_now()[:10],
            "status": "passed" if len(passed) == len(self.checks) else "failed",
            "summary": {
                "checks": len(self.checks),
                "passed": len(passed),
                "deliveries": delivered,
                "note": "The shipped alertmanager.yml routes to the loopback relay 127.0.0.1:9095; "
                        "this drill is that relay. Real pager/chat egress is a deployment-side "
                        "substitution and stays out of scope (see notCovered).",
            },
            "isolation": {
                "ports": {"api": self.api_port, "mysql": self.mysql_port, "prometheus": self.prom_port,
                          "alertmanager": self.am_port, "webhook": self.hook_port},
                **self.isolation,
            },
            "configuration": self.configuration,
            "scrapes": self.scrapes,
            "phases": self.phases,
            "deliveries": [{"receivedAlerts": [alert.get("labels", {}).get("alertname") + ":" + alert.get("status")
                                               for alert in payload.get("alerts", [])],
                            "status": payload.get("status"), "groupKey": payload.get("groupKey"),
                            "commonAnnotations": payload.get("commonAnnotations")}
                           for payload in self.deliveries],
            "structuredLogs": self.logs,
            "timeline": self.events,
            "checks": self.checks,
            "notCovered": [
                "Production Linux host deployment of Prometheus/Alertmanager (P6-03 decision: docs and "
                "configuration first, machine work deferred).",
                "Real pager/email/chat egress: the drill receives on the loopback relay the shipped config "
                "names; carrier-side delivery is a deployment substitution.",
                "Threshold calibration: the shipped thresholds are conservative starting values until P6-07.",
                "Backup content/retention policy: P6-05/P6-06; this drill covered the backup-age signal only.",
            ],
            "rawEvidence": {
                "directory": str(self.state.relative_to(ROOT)),
                "files": sorted(path.name for path in self.state.glob("*") if path.is_file()),
                "webhookStream": str((self.state / "webhook-received.jsonl").relative_to(ROOT)),
            },
        }

    def write_evidence(self):
        target = ROOT / "docs/evidence/P6/monitor-alert-drill.json"
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(json.dumps(self.evidence(), indent=2, sort_keys=True) + "\n", encoding="utf-8")
        self.log(f"evidence written: {target.relative_to(ROOT)}")

    # ------------------------------------------------------------- control

    def stop_pid_file(self, name):
        pid_file = self.state / name
        if not pid_file.exists():
            return
        pid = int(pid_file.read_text().strip())
        # On macOS killpg(pgid, 0) answers EPERM once the group is mid-exit, and
        # killpg(pgid, SIGTERM) can too; both mean "we no longer own it", which
        # is exactly the goal of teardown.
        try:
            os.killpg(pid, signal.SIGTERM)
        except (ProcessLookupError, PermissionError):
            pid_file.unlink(missing_ok=True)
            return
        deadline = time.monotonic() + 10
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
        self.log(f"stopped {name.removesuffix('.pid')} (pid {pid})")

    def teardown(self):
        for name in ("prometheus.pid", "alertmanager.pid", "api.pid"):
            try:
                self.stop_pid_file(name)
            except OSError as error:
                self.log(f"could not stop {name}: {error}")
        try:
            self.docker("rm", "-f", self.container, check=False)
        except (subprocess.SubprocessError, FileNotFoundError, OSError):
            self.log("docker unavailable during teardown; container state left as-is")
        self.log("drill stack down; raw logs kept under .local/monitor-drill/")

    def down(self):
        self.teardown()

    def status(self):
        state = self.mysql_status()
        self.log(f"container {self.container}: {state or 'absent'}")
        for name in ("api.pid", "prometheus.pid", "alertmanager.pid"):
            pid_file = self.state / name
            if not pid_file.exists():
                continue
            pid = int(pid_file.read_text().strip())
            try:
                os.kill(pid, 0)
                alive = "alive"
            except ProcessLookupError:
                alive = "dead"
            self.log(f"{name.removesuffix('.pid')}: pid {pid} {alive}")

    # ---------------------------------------------------------------- run

    def run(self):
        try:
            self.preflight()
            self.prepare()
            self.mysql_up()
            self.mysql_wait()
            self.api_up()
            self.receiver_start()
            self.alertmanager_up()
            self.prometheus_up()
            self.wait_first_scrape()
            self.phase_backup()
            self.phase_database()
            self.structured_logs()
        except DrillFailure as failure:
            if not self.checks or self.checks[-1]["result"] != "failed":
                # A failure raised outside check() (a guard, a poll that never converged) must
                # still be counted, or a broken run would report and be recorded as passed.
                self.checks.append({"name": "drill completed without a failure", "result": "failed",
                                    "detail": str(failure)})
            self.events.append({"at": utc_now(), "event": "drill failure", "detail": str(failure)})
            self.log(f"DRILL FAILURE: {failure}")
        finally:
            self.write_evidence()
            self.teardown()
        failed = [check for check in self.checks if check["result"] != "passed"]
        if failed:
            self.log(f"drill FAILED: {len(failed)}/{len(self.checks)} checks failed")
            return 1
        self.log(f"drill PASSED: {len(self.checks)}/{len(self.checks)} checks")
        return 0


def main():
    parser = argparse.ArgumentParser(description="P6-04 controlled alert-delivery drill")
    parser.add_argument("command", choices=("run", "down", "status"))
    arguments = parser.parse_args()
    drill = Drill()
    if arguments.command == "down":
        drill.down()
        return 0
    if arguments.command == "status":
        drill.status()
        return 0
    return drill.run()


if __name__ == "__main__":
    sys.exit(main())
