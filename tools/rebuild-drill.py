#!/usr/bin/env python3
"""P6-09 clean isolated environment rebuild verification.

Exports the repository into a pristine copy (no target/, dist/, node_modules, local
state), builds the backend reactor and the frontend from that copy, stages the delivery
through tools/delivery-manifest.py (which invokes the shipped
deploy/bin/apphub-lib.sh stage_release), runs the shipped apphub-preflight.sh against
the staged release, and stands the released jars up in an isolated Linux stack on the
dedicated colima engine (fresh MySQL 8.4 volume, SchemaMigrator migrate+validate from
the released jar, API boot with a real HTTP smoke through csrf/login/projects, Runner
boot with a live heartbeat row, the static web served and fetched). Writes
docs/evidence/P6/rebuild-verification.txt; any failed step marks the run failed and
exit(s) non-zero (failures are recorded, never laundered into a pass).

Environment knobs:
  APPHUB_P609_STATE_DIR   host state root (default .local/p609-drill)
  APPHUB_P609_DOCKER_HOST docker endpoint (default the dedicated colima socket)
  APPHUB_P609_API_PORT    published API port (default 18096)
  APPHUB_P609_WEB_PORT    static web port (default 18097)
  JAVA_HOME               honoured for the builds (defaults to .tools/java21)
"""

import argparse
import base64
import hashlib
import importlib.util
import json
import os
import platform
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
NETWORK = "apphub-p609-net"
MYSQL = "apphub-p609-mysql"
API = "apphub-p609-api"
RUNNER = "apphub-p609-runner"
MIGRATE = "apphub-p609-migrate"
INIT = "apphub-p609-volume-init"
MYSQL_VOLUME = "apphub-p609-mysql-data"
STATE_VOLUME = "apphub-p609-state"
PROJECTS_VOLUME = "apphub-p609-projects"
CONTAINERS = (API, RUNNER, MYSQL, MIGRATE, INIT)
VOLUMES = (MYSQL_VOLUME, STATE_VOLUME, PROJECTS_VOLUME)

DB_NAME = "apphub"
RUNNER_IDENTITY = "p609-runner-1"
STATE_ROOT_IN_CONTAINER = "/var/lib/apphub"
PROJECTS_ROOT_IN_CONTAINER = "/srv/apphub-projects"
API_HOST_PORT = int(os.environ.get("APPHUB_P609_API_PORT", "18096"))
API_CONTAINER_PORT = 8081
WEB_HOST_PORT = int(os.environ.get("APPHUB_P609_WEB_PORT", "18097"))

CRED_KEYS = ("MYSQL_ROOT_PASSWORD", "APPHUB_MIGRATE_DB_PASSWORD", "APPHUB_DB_PASSWORD",
             "APPHUB_RUNNER_DB_PASSWORD", "APPHUB_BOOTSTRAP_ADMIN_PASSWORD",
             "APPHUB_SECRET_MASTER_KEY", "APPHUB_LOG_CURSOR_KEY")

STARTED_MARKER = re.compile(r"Started AppHubRunnerApplication in [\d.]+ seconds")
ASSET_REFERENCE = re.compile(r'(?:src|href)="(/assets/[^"]+)"')


def utc_now():
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        for chunk in iter(lambda: stream.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def port_is_free(port):
    with socket.socket() as probe:
        probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            probe.bind(("127.0.0.1", port))
            return True
        except OSError:
            return False


def asset_references(index_html):
    return sorted(set(ASSET_REFERENCE.findall(index_html)))


def started_marker_seen(log_text):
    return bool(STARTED_MARKER.search(log_text))


def generate_creds():
    return {
        "MYSQL_ROOT_PASSWORD": secrets.token_hex(24),
        "APPHUB_MIGRATE_DB_PASSWORD": secrets.token_hex(24),
        "APPHUB_DB_PASSWORD": secrets.token_hex(24),
        "APPHUB_RUNNER_DB_PASSWORD": secrets.token_hex(24),
        "APPHUB_BOOTSTRAP_ADMIN_PASSWORD": secrets.token_hex(12),
        "APPHUB_SECRET_MASTER_KEY": base64.b64encode(secrets.token_bytes(32)).decode(),
        "APPHUB_LOG_CURSOR_KEY": base64.b64encode(secrets.token_bytes(32)).decode(),
    }


def write_creds(path, creds):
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


def load_delivery_module():
    spec = importlib.util.spec_from_file_location("apphub_delivery_manifest",
                                                  ROOT / "tools/delivery-manifest.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def credential_leaks(creds, text):
    return sorted(key for key, value in creds.items() if value and value in text)


class StepFailed(Exception):
    """A named step failed; the message becomes the recorded reason."""


class Client:
    """The same minimal HTTP client the other drills use (cookies + csrf header)."""

    def __init__(self, origin):
        self.origin = origin
        self.jar = CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}),
                                                  urllib.request.HTTPCookieProcessor(self.jar))

    def csrf_header(self):
        status, payload, _ = self.call("GET", "/api/v1/auth/csrf")
        if status != 200:
            raise StepFailed(f"GET /api/v1/auth/csrf -> {status}")
        return {payload["headerName"]: payload["token"]}

    def call(self, method, path, body=None, headers=None):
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
        except urllib.error.HTTPError as error:
            status, content = error.code, error.read()
        payload = json.loads(content) if content else None
        return status, payload, None

    def login(self, username, password):
        token = self.csrf_header()
        form = urllib.parse.urlencode({"username": username, "password": password}).encode()
        request = urllib.request.Request(
            self.origin + "/api/v1/auth/login", data=form, method="POST",
            headers={"Content-Type": "application/x-www-form-urlencoded", **token})
        try:
            with self.opener.open(request) as response:
                if response.status != 200:
                    raise StepFailed(f"login {username}: HTTP {response.status}")
        except urllib.error.HTTPError as error:
            raise StepFailed(f"login {username}: HTTP {error.code}")


class Drill:
    def __init__(self):
        self.state = Path(os.environ.get("APPHUB_P609_STATE_DIR")
                          or ROOT / ".local/p609-drill")
        self.state.mkdir(parents=True, exist_ok=True)
        (self.state / "steps").mkdir(exist_ok=True)
        self.log_path = self.state / "drill.log"
        self.evidence_path = ROOT / "docs/evidence/P6/rebuild-verification.txt"
        self.creds_path = self.state / "creds.env"
        self.checks = []
        self.steps = []
        self.env_info = {}
        self.version = None
        self.failure = None
        self.current_step = None
        self.delivery = ROOT / ".local/delivery"
        self.source_copy = self.state / "src"

    # ------------------------------------------------------------------ plumbing

    def log(self, message):
        line = f"[{utc_now()}] {message}"
        print(line, flush=True)
        with open(self.log_path, "a", encoding="utf-8") as sink:
            sink.write(line + "\n")

    def environment(self):
        environment = {key: value for key, value in os.environ.items()
                       if not key.startswith(("DOCKER_", "MYSQL_", "APPHUB_"))}
        environment["DOCKER_HOST"] = (os.environ.get("APPHUB_P609_DOCKER_HOST")
                                      or f"unix://{Path.home()}/.colima/apphub/docker.sock")
        java_home = Path(os.environ.get("JAVA_HOME", "")) if os.environ.get("JAVA_HOME") else None
        if java_home is None or not java_home.is_dir():
            java_home = ROOT / ".tools/java21"
        environment["JAVA_HOME"] = str(java_home)
        environment["PATH"] = str(java_home / "bin") + os.pathsep + environment.get("PATH", "")
        return environment

    def docker(self, *arguments, check=True, input_text=None, env_extra=None, timeout=900):
        environment = self.environment()
        environment.update(env_extra or {})
        result = subprocess.run(["docker", *arguments], check=False, capture_output=True, text=True,
                                input=input_text, timeout=timeout, env=environment)
        if check and result.returncode != 0:
            raise StepFailed(f"docker {' '.join(arguments[:2])} ... exited {result.returncode}: "
                             f"{(result.stderr or result.stdout).strip()[:300]}")
        return result

    def sql(self, statement, user="root", password=None, database=DB_NAME, check=True):
        """MYSQL_PWD travels via the environment; statements only via argv here (no secrets)."""
        password = password or self.creds["MYSQL_ROOT_PASSWORD"]
        argv = ["exec", "-i", "-e", "MYSQL_PWD", MYSQL, "mysql", "-u", user,
                "--batch", "--skip-column-names", "--default-character-set=utf8mb4"]
        if database:
            argv += ["-D", database]
        argv += ["-e", statement]
        return self.docker(*argv, check=check, env_extra={"MYSQL_PWD": password}).stdout.strip()

    def sql_script(self, text, user="root", password=None, database=None, check=True):
        """Multi-statement SQL via stdin (never argv, never logs). `database` is opt-in:
        provisioning runs before the schema exists, while the runner registration must be
        applied against it (the statement is unqualified, exactly as the template ships)."""
        password = password or self.creds["MYSQL_ROOT_PASSWORD"]
        argv = ["exec", "-i", "-e", "MYSQL_PWD", MYSQL, "mysql", "-u", user, "--batch"]
        if database:
            argv += ["-D", database]
        return self.docker(*argv, check=check, input_text=text,
                           env_extra={"MYSQL_PWD": password}).stdout.strip()

    def container_logs(self, container, tail=60):
        result = self.docker("logs", "--tail", str(tail), container, check=False)
        return (result.stdout or "") + (result.stderr or "")

    def save_container_log(self, container, name):
        path = self.state / f"{name}.log"
        path.write_text(self.container_logs(container, tail=2000), encoding="utf-8")
        return path

    def save_step(self, name, payload):
        payload["stepCompletedUtc"] = utc_now()
        (self.state / "steps" / f"{name}.json").write_text(
            json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    def check(self, identifier, detail):
        self.checks.append({"id": identifier, "result": "passed", "detail": detail})

    # ------------------------------------------------------------------ waits

    def wait_http(self, url, label, timeout_seconds):
        deadline = time.monotonic() + timeout_seconds
        last_error = None
        while time.monotonic() < deadline:
            try:
                with urllib.request.urlopen(urllib.request.Request(url), timeout=3) as response:
                    if response.status < 500:
                        return
            except (urllib.error.URLError, urllib.error.HTTPError, TimeoutError,
                    ConnectionError) as error:
                last_error = error
            time.sleep(1)
        raise StepFailed(f"{label} did not answer {url} within {timeout_seconds}s "
                         f"(last error: {last_error})")

    def wait_mysql(self, timeout_seconds=240):
        deadline = time.monotonic() + timeout_seconds
        while time.monotonic() < deadline:
            state = self.docker("inspect", "-f", "{{.State.Running}}", MYSQL, check=False)
            if state.stdout.strip() != "true":
                raise StepFailed("MySQL container exited before becoming ready:\n"
                                 + self.container_logs(MYSQL, 40))
            ping = self.docker("exec", "-e", "MYSQL_PWD", MYSQL, "mysqladmin", "ping", "--silent",
                               check=False, env_extra={"MYSQL_PWD": self.creds["MYSQL_ROOT_PASSWORD"]})
            if ping.returncode == 0:
                return
            time.sleep(2)
        raise StepFailed("MySQL container did not become ready within the deadline")

    def assert_running(self, container, settle_seconds=5):
        time.sleep(settle_seconds)
        state = self.docker("inspect", "-f", "{{.State.Running}}", container, check=False)
        if state.stdout.strip() != "true":
            raise StepFailed(f"container {container} is not running:\n"
                             + self.container_logs(container, 40))

    def wait_marker(self, container, log_path, timeout_seconds=180):
        deadline = time.monotonic() + timeout_seconds
        text = ""
        while time.monotonic() < deadline:
            text = self.container_logs(container, 400)
            if started_marker_seen(text):
                log_path.write_text(text, encoding="utf-8")
                return text
            state = self.docker("inspect", "-f", "{{.State.Running}}", container, check=False)
            if state.stdout.strip() != "true":
                log_path.write_text(text, encoding="utf-8")
                raise StepFailed(f"{container} exited before the startup marker:\n"
                                 + text[-800:])
            time.sleep(2)
        raise StepFailed(f"{container} never logged the startup marker:\n" + text[-800:])

    # ------------------------------------------------------------------ steps

    def step(self, identifier, label):
        self.current_step = (identifier, label)
        self.log(f"step {identifier}: {label}")
        return time.monotonic()

    def finish_step(self, identifier, label, started, detail):
        self.steps.append({"id": identifier, "label": label, "seconds":
                           round(time.monotonic() - started, 1), "detail": detail})
        self.current_step = None

    def run_verified(self, argv, label, log_name=None, timeout=1800):
        log_path = self.state / f"{log_name or label}.log"
        with open(log_path, "w", encoding="utf-8") as sink:
            result = subprocess.run(argv, cwd=ROOT, stdout=sink, stderr=subprocess.STDOUT,
                                    env=self.environment(), timeout=timeout)
        if result.returncode != 0:
            raise StepFailed(f"{label} exited {result.returncode}; see "
                             f"{os.path.relpath(log_path, ROOT)}")
        return log_path

    def preflight(self):
        started = self.step("preflight", "engine, toolchain and ports")
        java = subprocess.run([str(Path(self.environment()["JAVA_HOME"], "bin/java")), "-version"],
                              capture_output=True, text=True)
        java_line = (java.stderr or java.stdout).splitlines()[0]
        if 'version "21' not in java_line:
            raise StepFailed(f"Java 21 is required for the drill; found: {java_line}")
        node_line = subprocess.run(["node", "--version"], capture_output=True, text=True).stdout.strip()
        python_line = f"{sys.version_info.major}.{sys.version_info.minor}.{sys.version_info.micro}"
        for command in ("sh", "sha256sum", "unzip", "npm"):
            if shutil.which(command, path=self.environment()["PATH"]) is None:
                raise StepFailed(f"required command not found: {command}")
        for port in (API_HOST_PORT, WEB_HOST_PORT):
            if not port_is_free(port):
                raise StepFailed(f"host port {port} is already in use")
        try:
            docker_version = self.docker("info", "--format", "{{.ServerVersion}}").stdout.strip()
        except (FileNotFoundError, subprocess.TimeoutExpired) as error:
            raise StepFailed(f"Docker engine unreachable: {error}") from None
        images = {}
        for image in (MYSQL_IMAGE, JAVA_IMAGE):
            result = self.docker("image", "inspect", "-f", "{{.Id}}", image, check=False)
            if result.returncode != 0:
                raise StepFailed(f"container image {image} is not present on the engine")
            images[image] = result.stdout.strip()
        self.env_info = {
            "platform": platform.platform(),
            "java": java_line,
            "node": node_line,
            "python": python_line,
            "dockerServer": docker_version,
            "dockerImages": images,
            "dockerHost": self.environment()["DOCKER_HOST"],
            "apiHostPort": f"127.0.0.1:{API_HOST_PORT}",
            "webHostPort": f"127.0.0.1:{WEB_HOST_PORT}",
        }
        self.finish_step("preflight", "engine, toolchain and ports", started, self.env_info)
        self.check("preflight", self.env_info)

    def export_source(self):
        started = self.step("clean-source-export", "pristine repository copy")
        delivery = load_delivery_module()
        members = delivery.snapshot_members(ROOT, ROOT)
        if len(members) < 100:
            raise StepFailed(f"the source export saw only {len(members)} files; aborting")
        shutil.rmtree(self.source_copy, ignore_errors=True)
        self.source_copy.mkdir(parents=True)
        for member in members:
            destination = self.source_copy / member.relative_to(ROOT)
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(member, destination)
        for excluded in ("node_modules", "dist", "target", ".local", ".tools"):
            leftovers = [path for path in self.source_copy.rglob(excluded) if path.is_dir()]
            if leftovers:
                raise StepFailed(f"the clean copy still contains {excluded}")
        copied = sum(1 for path in self.source_copy.rglob("*") if path.is_file())
        if copied != len(members):
            raise StepFailed(f"copy count {copied} != exported member count {len(members)}")
        detail = {"files": copied, "destination": os.path.relpath(self.source_copy, ROOT),
                  "excludes": sorted(delivery.SOURCE_EXCLUDE_DIRS)}
        self.finish_step("clean-source-export", "pristine repository copy", started, detail)
        self.check("clean-source-export", detail)

    def build_backend(self):
        started = self.step("backend-clean-build", "reactor package from the clean copy")
        backend = self.source_copy / "backend"
        log_path = self.run_verified(
            [str(backend / "mvnw"), "-B", "-ntp", "-f", str(backend / "pom.xml"),
             "-pl", "apphub-api,apphub-runner", "-am", "package", "-DskipTests"],
            "backend build", "build-backend", timeout=2400)
        jars = {}
        for module in ("apphub-api", "apphub-runner"):
            candidates = sorted((backend / module / "target").glob(f"{module}-*.jar"))
            if len(candidates) != 1:
                raise StepFailed(f"the build produced {len(candidates)} {module} jars "
                                 "(expected exactly one)")
            jars[module] = candidates[0]
        self.clean_jars = {name: {"sha256": sha256_file(path), "bytes": path.stat().st_size}
                           for name, path in jars.items()}
        detail = {"jars": self.clean_jars, "log": os.path.relpath(log_path, ROOT),
                  "command": "backend/mvnw -B -ntp -pl apphub-api,apphub-runner -am package -DskipTests"}
        self.finish_step("backend-clean-build", "reactor package from the clean copy", started, detail)
        self.check("backend-clean-build", detail)

    def build_frontend(self):
        started = self.step("frontend-clean-build", "npm ci + vite build from the clean copy")
        npm = shutil.which("npm", path=self.environment()["PATH"])
        for label, argv in (("npm ci", [npm, "ci", "--no-audit", "--no-fund"]),
                            ("npm run build", [npm, "run", "build"])):
            log_name = "build-frontend" if label == "npm run build" else "npm-ci"
            path = self.state / f"{log_name}.log"
            with open(path, "w", encoding="utf-8") as sink:
                result = subprocess.run(argv, cwd=self.source_copy, stdout=sink,
                                        stderr=subprocess.STDOUT, env=self.environment(),
                                        timeout=1800)
            if result.returncode != 0:
                raise StepFailed(f"{label} exited {result.returncode}; see "
                                 f"{os.path.relpath(path, ROOT)}")
        dist = self.source_copy / "dist"
        if not (dist / "index.html").is_file():
            raise StepFailed("the vite build left no dist/index.html")
        files = sorted(path for path in dist.rglob("*") if path.is_file())
        detail = {"distFiles": len(files),
                  "indexHtmlSha256": sha256_file(dist / "index.html")}
        self.finish_step("frontend-clean-build", "npm ci + vite build from the clean copy",
                         started, detail)
        self.check("frontend-clean-build", detail)

    def stage_delivery(self):
        started = self.step("delivery-staged-shipped-function",
                            "stage_release + share payload + source snapshot")
        shutil.rmtree(self.delivery, ignore_errors=True)
        # --root points at the pristine copy: stage_release, the share payload, the migrations
        # and the source snapshot all come from the export, never from the working tree.
        log_path = self.run_verified(
            [sys.executable, "-B", str(ROOT / "tools/delivery-manifest.py"), "stage",
             "--root", str(self.source_copy), "--artifacts-root", str(self.source_copy),
             "--output", str(self.delivery)],
            "delivery stage", "stage-delivery")
        release = self.delivery / "release"
        self.version = (release / "VERSION").read_text(encoding="utf-8").strip()
        released = {"apphub-api.jar": release / "apphub-api.jar",
                    "apphub-runner.jar": release / "apphub-runner.jar"}
        for name, path in released.items():
            module = name.replace(".jar", "")  # apphub-api / apphub-runner
            expected = self.clean_jars[module]["sha256"]
            if sha256_file(path) != expected:
                raise StepFailed(f"staged {name} differs from the clean-build artifact")
        detail = {"version": self.version,
                  "releaseJars": {name: {"sha256": sha256_file(path),
                                         "bytes": path.stat().st_size}
                                  for name, path in released.items()},
                  "log": os.path.relpath(log_path, ROOT)}
        self.finish_step("delivery-staged-shipped-function",
                         "stage_release + share payload + source snapshot", started, detail)
        self.check("delivery-staged-shipped-function", detail)

    def run_preflight(self):
        started = self.step("release-preflight-ok", "shipped apphub-preflight.sh")
        release = self.delivery / "release"
        result = subprocess.run(["sh", str(ROOT / "deploy/bin/apphub-preflight.sh"), str(release)],
                                cwd=ROOT, capture_output=True, text=True, env=self.environment())
        output = ((result.stdout or "") + (result.stderr or "")).strip()
        (self.state / "preflight.txt").write_text(output + "\n", encoding="utf-8")
        if result.returncode != 0 or "preflight OK" not in output:
            raise StepFailed(f"apphub-preflight.sh exited {result.returncode}: {output[-400:]}")
        detail = {"exitCode": result.returncode, "outputTail": output.splitlines()[-2:]}
        self.finish_step("release-preflight-ok", "shipped apphub-preflight.sh", started, detail)
        self.check("release-preflight-ok", detail)

    def clean(self):
        for container in CONTAINERS:
            self.docker("rm", "-f", container, check=False)
        for volume in VOLUMES:
            self.docker("volume", "rm", "-f", volume, check=False)
        self.docker("network", "rm", NETWORK, check=False)

    def stack_up(self):
        started = self.step("migrator-migrate-and-validate",
                            "fresh MySQL + SchemaMigrator from the released jar")
        release = self.delivery / "release"
        grants = (ROOT / "deploy/sql/grants.sql.template").read_text(encoding="utf-8")
        grants = grants.replace("__DB_CLIENT_HOST__", "%")
        if f"ON {DB_NAME}." not in grants:
            raise StepFailed("the grants template does not grant on the drill schema")
        schema_level = [line for line in grants.splitlines()
                        if line.startswith(f"GRANT ALL PRIVILEGES ON {DB_NAME}.* TO 'apphub_migrate'@")]
        if len(schema_level) != 1:
            raise StepFailed(f"expected exactly one schema-level migrate grant, found "
                             f"{len(schema_level)}")
        password_keys = {"apphub_migrate": "APPHUB_MIGRATE_DB_PASSWORD",
                         "apphub_api": "APPHUB_DB_PASSWORD",
                         "apphub_runner": "APPHUB_RUNNER_DB_PASSWORD"}
        bootstrap = [f"CREATE DATABASE IF NOT EXISTS {DB_NAME} CHARACTER SET utf8mb4 "
                     "COLLATE utf8mb4_0900_as_ci;"]
        for account in password_keys:
            bootstrap.append(f"DROP USER IF EXISTS '{account}'@'%';")
        for account, key in password_keys.items():
            bootstrap.append(f"CREATE USER '{account}'@'%' IDENTIFIED BY '{self.creds[key]}';")
        bootstrap.append("\n".join(schema_level))

        self.docker("network", "create", NETWORK)
        self.docker("volume", "create", MYSQL_VOLUME)
        self.docker("run", "-d", "--name", MYSQL, "--network", NETWORK,
                    "-v", f"{MYSQL_VOLUME}:/var/lib/mysql",
                    "-e", "MYSQL_ROOT_PASSWORD", MYSQL_IMAGE,
                    "--log-bin-trust-function-creators=1",
                    env_extra={"MYSQL_ROOT_PASSWORD": self.creds["MYSQL_ROOT_PASSWORD"]})
        self.wait_mysql()
        self.sql_script("\n".join(bootstrap) + "\n")

        migration_env = {
            "APPHUB_MIGRATION_DB_URL": f"jdbc:mysql://{MYSQL}:3306/{DB_NAME}?connectionTimeZone=UTC",
            "APPHUB_MIGRATION_DB_USERNAME": "apphub_migrate",
            "APPHUB_MIGRATION_DB_PASSWORD": self.creds["APPHUB_MIGRATE_DB_PASSWORD"],
        }
        migrate = self.run_migrator(release / "apphub-api.jar", "migrate", migration_env)
        if migrate["exitCode"] != 0 or "Migrations applied: " not in migrate["output"]:
            raise StepFailed(f"SchemaMigrator migrate exited {migrate['exitCode']}: "
                             f"{migrate['output'][-300:]}")
        self.sql_script(grants)
        validate = self.run_migrator(release / "apphub-api.jar", "validate", migration_env)
        if validate["exitCode"] != 0 or "Migration validation passed." not in validate["output"]:
            raise StepFailed(f"SchemaMigrator validate exit {validate['exitCode']}: "
                             f"{validate['output'][-300:]}")
        detail = {"migrate": {"exitCode": migrate["exitCode"],
                              "outputTail": migrate["output"].splitlines()[-3:]},
                  "validate": {"exitCode": validate["exitCode"],
                               "outputTail": validate["output"].splitlines()[-3:]}}
        self.finish_step("migrator-migrate-and-validate",
                         "fresh MySQL + SchemaMigrator from the released jar", started, detail)
        self.check("migrator-migrate-and-validate", detail)

    def run_migrator(self, jar_path, action, environment):
        self.docker("rm", "-f", MIGRATE, check=False)
        self.docker("create", "--name", MIGRATE, "--network", NETWORK,
                    *[item for name in environment for item in ("-e", name)],
                    JAVA_IMAGE, "/opt/java/openjdk/bin/java",
                    "-Dloader.main=dev.apphub.core.SchemaMigrator",
                    "-cp", "/opt/apphub/current/apphub-api.jar",
                    "org.springframework.boot.loader.launch.PropertiesLauncher", action,
                    env_extra=environment)
        stage = self.state / "release-stage"
        shutil.rmtree(stage, ignore_errors=True)
        (stage / "apphub/current").mkdir(parents=True)
        shutil.copy2(jar_path, stage / "apphub/current/apphub-api.jar")
        self.docker("cp", str(stage / "apphub"), f"{MIGRATE}:/opt")
        self.docker("start", MIGRATE)
        code = int(self.docker("wait", MIGRATE).stdout.strip())
        output = self.container_logs(MIGRATE, 800)
        self.docker("rm", "-f", MIGRATE, check=False)
        return {"action": action, "exitCode": code, "output": output}

    def prepare_volumes(self):
        self.docker("volume", "create", STATE_VOLUME)
        self.docker("volume", "create", PROJECTS_VOLUME)
        self.docker("rm", "-f", INIT, check=False)
        self.docker("create", "--name", INIT, "-v", f"{STATE_VOLUME}:{STATE_ROOT_IN_CONTAINER}",
                    "-v", f"{PROJECTS_VOLUME}:{PROJECTS_ROOT_IN_CONTAINER}",
                    JAVA_IMAGE, "sleep", "600")
        self.docker("start", INIT)
        directories = ("secrets", "configs", "logs", "artifacts", "imports", "backups", "workspace")
        script = " && ".join(
            [f"mkdir -p {STATE_ROOT_IN_CONTAINER}/{name}" for name in directories]
            + [f"chmod 0700 {STATE_ROOT_IN_CONTAINER}/{name}" for name in directories]
            + [f"chmod 0755 {STATE_ROOT_IN_CONTAINER}", f"mkdir -p {PROJECTS_ROOT_IN_CONTAINER}"])
        self.docker("exec", INIT, "sh", "-c", script)
        self.docker("rm", "-f", INIT, check=False)

    def api_environment(self):
        return {
            "APPHUB_DB_URL": f"jdbc:mysql://{MYSQL}:3306/{DB_NAME}?connectionTimeZone=UTC",
            "APPHUB_DB_USERNAME": "apphub_api",
            "APPHUB_DB_PASSWORD": self.creds["APPHUB_DB_PASSWORD"],
            "APPHUB_FLYWAY_ENABLED": "false",
            "APPHUB_API_ADDRESS": "0.0.0.0",
            "APPHUB_API_PORT": str(API_CONTAINER_PORT),
            "APPHUB_ALLOWED_ROOT_BASES": PROJECTS_ROOT_IN_CONTAINER,
            "APPHUB_IMPORT_PACKAGE_DIRECTORY": f"{STATE_ROOT_IN_CONTAINER}/imports",
            "APPHUB_SECRET_STORE_DIRECTORY": f"{STATE_ROOT_IN_CONTAINER}/secrets",
            "APPHUB_CONFIG_STORE_DIRECTORY": f"{STATE_ROOT_IN_CONTAINER}/configs",
            "APPHUB_LOG_DIRECTORY": f"{STATE_ROOT_IN_CONTAINER}/logs",
            "APPHUB_LOG_CURSOR_KEY": self.creds["APPHUB_LOG_CURSOR_KEY"],
            "APPHUB_SECRET_MASTER_KEY": self.creds["APPHUB_SECRET_MASTER_KEY"],
            "APPHUB_BOOTSTRAP_ADMIN_USERNAME": "admin",
            "APPHUB_BOOTSTRAP_ADMIN_PASSWORD": self.creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"],
        }

    def api_smoke(self):
        started = self.step("api-boot-and-smoke", "released API jar, real HTTP surface")
        release = self.delivery / "release"
        self.prepare_volumes()
        environment = self.api_environment()
        self.docker("rm", "-f", API, check=False)
        self.docker("create", "--name", API, "--network", NETWORK,
                    "-p", f"127.0.0.1:{API_HOST_PORT}:{API_CONTAINER_PORT}",
                    "-v", f"{STATE_VOLUME}:{STATE_ROOT_IN_CONTAINER}",
                    "-v", f"{PROJECTS_VOLUME}:{PROJECTS_ROOT_IN_CONTAINER}",
                    *[item for name in environment for item in ("-e", name)],
                    JAVA_IMAGE, "/opt/java/openjdk/bin/java", "-XX:MaxRAMPercentage=75",
                    "-jar", "/opt/apphub/current/apphub-api.jar", env_extra=environment)
        stage = self.state / "release-stage"
        shutil.rmtree(stage, ignore_errors=True)
        (stage / "apphub/current").mkdir(parents=True)
        shutil.copy2(release / "apphub-api.jar", stage / "apphub/current/apphub-api.jar")
        self.docker("cp", str(stage / "apphub"), f"{API}:/opt")
        boot_started = time.monotonic()
        self.docker("start", API)
        origin = f"http://127.0.0.1:{API_HOST_PORT}"
        self.wait_http(f"{origin}/api/v1/auth/csrf", API, 240)
        boot_seconds = round(time.monotonic() - boot_started, 1)
        self.assert_running(API, settle_seconds=0)

        client = Client(origin)
        client.login("admin", self.creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"])
        status, payload, _ = client.call("GET", "/api/v1/projects")
        if status != 200:
            raise StepFailed(f"GET /api/v1/projects -> {status}: {str(payload)[:200]}")
        self.save_container_log(API, "api")
        detail = {"bootSeconds": boot_seconds,
                  "csrf": "200", "login": "200",
                  "projects": {"status": status, "payloadType": type(payload).__name__},
                  "containerLogSaved": "api.log"}
        self.finish_step("api-boot-and-smoke", "released API jar, real HTTP surface", started, detail)
        self.check("api-boot-and-smoke", detail)

    def runner_boot(self):
        started = self.step("runner-boot-and-heartbeat", "released Runner jar, live heartbeat")
        release = self.delivery / "release"
        registration = (ROOT / "deploy/sql/runner-registration.sql.template").read_text(
            encoding="utf-8").replace("__RUNNER_IDENTITY__", RUNNER_IDENTITY)
        self.sql_script(registration, database=DB_NAME)
        # The operator's registration row is stamped "now" and already looks fresh; only a
        # heartbeat value that moves past this exact timestamp proves the live runner wrote.
        registered_heartbeat = self.sql(
            "SELECT CAST(heartbeat_at AS CHAR) FROM runner_instances "
            f"WHERE identity_key = '{RUNNER_IDENTITY}'")
        if not registered_heartbeat:
            raise StepFailed("the runner registration row did not land")
        environment = {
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
        self.docker("rm", "-f", RUNNER, check=False)
        self.docker("create", "--name", RUNNER, "--network", NETWORK,
                    "-v", f"{STATE_VOLUME}:{STATE_ROOT_IN_CONTAINER}",
                    "-v", f"{PROJECTS_VOLUME}:{PROJECTS_ROOT_IN_CONTAINER}",
                    *[item for name in environment for item in ("-e", name)],
                    JAVA_IMAGE, "/opt/java/openjdk/bin/java", "-XX:MaxRAMPercentage=50",
                    "-jar", "/opt/apphub/current/apphub-runner.jar", env_extra=environment)
        stage = self.state / "release-stage"
        shutil.rmtree(stage, ignore_errors=True)
        (stage / "apphub/current").mkdir(parents=True)
        shutil.copy2(release / "apphub-runner.jar", stage / "apphub/current/apphub-runner.jar")
        self.docker("cp", str(stage / "apphub"), f"{RUNNER}:/opt")
        self.docker("start", RUNNER)
        self.wait_marker(RUNNER, self.state / "runner.log")
        self.assert_running(RUNNER, settle_seconds=10)
        freshness = self.wait_heartbeat(registered_heartbeat)
        status = self.sql(f"SELECT status FROM runner_instances WHERE identity_key = "
                          f"'{RUNNER_IDENTITY}'")
        if status != "RUNNING":
            raise StepFailed(f"runner instance status is {status!r}, expected RUNNING")
        detail = {"startedMarker": True, "heartbeatAdvanced": True,
                  "heartbeatFreshnessSeconds": freshness,
                  "instanceStatus": status, "identity": RUNNER_IDENTITY}
        self.finish_step("runner-boot-and-heartbeat", "released Runner jar, live heartbeat",
                         started, detail)
        self.check("runner-boot-and-heartbeat", detail)

    def wait_heartbeat(self, registered_value, timeout_seconds=90):
        """Waits for the heartbeat to advance past the registration timestamp and be fresh.

        The registration row alone reads as fresh for a minute, so requiring the value to
        change is what separates a live runner from an operator-inserted row."""
        deadline = time.monotonic() + timeout_seconds
        observation = None
        while time.monotonic() < deadline:
            observation = self.sql(
                "SELECT CAST(heartbeat_at AS CHAR), "
                "CAST(TIMESTAMPDIFF(SECOND, heartbeat_at, UTC_TIMESTAMP(6)) AS CHAR) "
                f"FROM runner_instances WHERE identity_key = '{RUNNER_IDENTITY}'")
            value, tab, delta = observation.partition("\t")
            if tab and value != registered_value and delta.isdigit() and int(delta) <= 60:
                return int(delta)
            time.sleep(3)
        raise StepFailed("the live runner never advanced heartbeat_at past the registration "
                         f"value (last observation: {observation!r})")

    def web_static(self):
        started = self.step("web-static-served", "release web/ served and fetched")
        release = self.delivery / "release"
        server = subprocess.Popen(
            [sys.executable, "-m", "http.server", str(WEB_HOST_PORT), "--bind", "127.0.0.1"],
            cwd=release / "web", stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            origin = f"http://127.0.0.1:{WEB_HOST_PORT}"
            self.wait_http(f"{origin}/index.html", "web static", 30)
            with urllib.request.urlopen(origin + "/index.html", timeout=5) as response:
                index_html = response.read().decode("utf-8", errors="replace")
                content_type = response.headers.get("Content-Type", "")
            assets = asset_references(index_html)
            if not assets:
                raise StepFailed("index.html references no /assets/ files")
            for asset in assets[:8]:
                with urllib.request.urlopen(origin + asset, timeout=5) as response:
                    if response.status != 200 or not response.read():
                        raise StepFailed(f"asset {asset} did not answer with bytes")
            if "text/html" not in content_type:
                raise StepFailed(f"index.html content-type is {content_type!r}")
            detail = {"indexStatus": 200, "contentType": content_type,
                      "assets": assets[:8], "assetBytes": "non-empty"}
            self.finish_step("web-static-served", "release web/ served and fetched", started, detail)
            self.check("web-static-served", detail)
        finally:
            server.terminate()
            server.wait(timeout=10)

    def record_manifest(self):
        started = self.step("delivery-manifest-and-secret-scan",
                            "delivery-manifest.py record (scans + CI artifact check)")
        log_path = self.run_verified(
            [sys.executable, "-B", str(ROOT / "tools/delivery-manifest.py"), "record",
             "--root", str(ROOT), "--delivery", str(self.delivery)],
            "delivery manifest record", "record-manifest")
        manifest_path = ROOT / "docs/evidence/P6/delivery-manifest.json"
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        if manifest.get("status") != "passed":
            raise StepFailed(f"delivery-manifest.json status is {manifest.get('status')!r}: "
                             f"{manifest.get('problems')}")
        secrets = next((item["detail"] for item in manifest.get("checks", [])
                        if item["id"] == "delivery-set-secret-scan"), None)
        if not secrets:
            raise StepFailed("delivery-manifest.json lacks the delivery-set-secret-scan check")
        ci = manifest["ciArtifacts"]
        detail = {"manifest": os.path.relpath(manifest_path, ROOT),
                  "manifestSha256": sha256_file(manifest_path),
                  "deliverySetDigest": manifest["deliverySetDigest"],
                  "deliveryScan": {"scannedFiles": secrets["scannedFiles"],
                                   "findings": len(secrets["findings"])},
                  "ciUploads": {"coveredFiles": ci["coveredFiles"],
                                "coveredFindings": ci["coveredFindings"],
                                "rawSecretsFileOutsideUploads": not ci["credsEnvCovered"]},
                  "log": os.path.relpath(log_path, ROOT)}
        self.finish_step("delivery-manifest-and-secret-scan",
                         "delivery-manifest.py record (scans + CI artifact check)", started, detail)
        self.check("delivery-manifest-and-secret-scan", detail)

    # ------------------------------------------------------------------ evidence

    def render(self, verdict, error):
        lines = ["P6-09 clean isolated environment rebuild verification", ""]
        lines.append(f"recordedAtUtc: {utc_now()}")
        lines.append(f"verdict: {verdict}")
        lines.append(f"deliveryVersion: {self.version or 'unknown'}")
        lines.append("scope: pristine source export -> both builds -> shipped stage_release + "
                     "preflight -> released jars on an isolated Linux stack (fresh MySQL 8.4)")
        lines.append("")
        lines.append("environment:")
        for key, value in self.env_info.items():
            if isinstance(value, dict):
                lines.append(f"  {key}:")
                for inner_key, inner_value in value.items():
                    lines.append(f"    {inner_key}: {inner_value}")
            else:
                lines.append(f"  {key}: {value}")
        lines.append("")
        lines.append("steps:")
        for index, step in enumerate(self.steps, start=1):
            lines.append(f"  [{index}/{len(self.steps)}] {step['id']} ({step['seconds']}s): "
                         f"{step['label']}")
            for detail_key, detail_value in step["detail"].items():
                rendered = json.dumps(detail_value, ensure_ascii=False)
                lines.append(f"      {detail_key}: {rendered}")
        lines.append("")
        lines.append("checks:")
        passed = sum(1 for item in self.checks if item["result"] == "passed")
        total = len(self.checks) + (0 if error is None else 1)
        for item in self.checks:
            lines.append(f"  CHECK {item['id']}: {item['result']}")
        if error is not None:
            identifier = self.current_step[0] if self.current_step else "unattributed"
            lines.append(f"  CHECK {identifier}: failed")
            lines.append(f"  FAILURE: {error}")
        lines.append(f"  summary: {passed}/{total} checks passed")
        lines.append("")
        lines.append("notCovered:")
        for item in (
            "the production host itself (systemd, nginx, TLS, OS least privilege): P6-03 field "
            "execution stays deferred by user decision",
            "GitHub Actions runners: the CI-artifact secret claim is verified in "
            "delivery-manifest.json against the upload definition and local surface equivalents",
            "byte-identical rebuilds: digests pin this run's artifacts; cross-build equality is "
            "not claimed",
            "job execution against the live legacy service or the shared 127.0.0.1:3000: never "
            "touched by this drill",
        ):
            lines.append(f"  - {item}")
        lines.append("")
        lines.append("tools:")
        for name in ("tools/rebuild-drill.py", "tools/delivery-manifest.py",
                     "deploy/bin/apphub-lib.sh", "deploy/bin/apphub-preflight.sh"):
            path = ROOT / name
            if path.is_file():
                lines.append(f"  {name}: sha256:{sha256_file(path)}")
        lines.append("")
        return "\n".join(lines)

    def write_evidence(self, verdict, error):
        text = self.render(verdict, error)
        leaked = credential_leaks(self.creds, text)
        if leaked:
            raise SystemExit(f"a credential value leaked into the evidence document: {leaked}")
        self.evidence_path.parent.mkdir(parents=True, exist_ok=True)
        self.evidence_path.write_text(text, encoding="utf-8")
        self.log(f"evidence written to {os.path.relpath(self.evidence_path, ROOT)} ({verdict})")

    def ensure_creds(self):
        if self.creds_path.exists():
            self.creds = read_creds(self.creds_path)
        else:
            self.creds = generate_creds()
            write_creds(self.creds_path, self.creds)

    def run(self):
        self.ensure_creds()
        error = None
        try:
            self.clean()
            self.preflight()
            self.export_source()
            self.build_backend()
            self.build_frontend()
            self.stage_delivery()
            self.run_preflight()
            self.stack_up()
            self.api_smoke()
            self.runner_boot()
            self.web_static()
            self.record_manifest()
        except StepFailed as failure:
            error = str(failure)
            self.log(f"STEP FAILED: {error}")
        except (subprocess.TimeoutExpired, OSError) as failure:
            error = f"{type(failure).__name__}: {failure}"
            self.log(f"STEP FAILED: {error}")
        finally:
            for container, name in ((API, "api"), (RUNNER, "runner"), (MYSQL, "mysql")):
                state = self.docker("inspect", "-f", "{{.State.Running}}", container, check=False)
                if state.stdout.strip() == "true":
                    self.save_container_log(container, name)
            self.clean()
        verdict = "failed" if error else "passed"
        self.write_evidence(verdict, error)
        if error:
            raise SystemExit(f"rebuild verification failed: {error}")
        self.log("rebuild verification complete: all checks passed")
        return 0


def main(argv=None):
    parser = argparse.ArgumentParser(prog="rebuild-drill.py", description=__doc__.splitlines()[0])
    parser.add_argument("command", choices=("run",))
    arguments = parser.parse_args(argv)
    if arguments.command == "run":
        return Drill().run()
    return 2


if __name__ == "__main__":
    sys.exit(main())
