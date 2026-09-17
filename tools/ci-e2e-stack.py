#!/usr/bin/env python3
"""P6-02 isolated E2E stack driver: CI and the local mirror run this same file.

Subcommands:
  preflight  Fail closed (exit 1, explicit message) when no Docker engine is
             reachable: the E2E gate must never silently skip.
  up         Generate throwaway credentials, start a mysql:8.4 container, wait
             for readiness, build the apphub-api jar, start it (Flyway migrates
             the empty schema), seed fixtures, start the vite dev server that
             proxies /api/v1 to the API.
  down       Stop the vite and API processes and remove the MySQL container;
             logs stay under .local/ci-e2e/ for evidence.
  status     Print container and process state.

Environment knobs (CI uses the defaults; the local mirror overrides the ports
and base URL so it never touches the development stack):
  APPHUB_CI_API_PORT=8081          APPHUB_CI_WEB_PORT=5174
  APPHUB_CI_MYSQL_PORT=33306       APPHUB_CI_MYSQL_CONTAINER=apphub-ci-mysql
  APPHUB_CI_STATE_DIR=.local/ci-e2e   APPHUB_CI_WORKSPACE=.local/ci-e2e-workspace

Docker access: the ambient DOCKER_HOST is honoured as-is (local runs export the
Colima socket per AGENTS.md). Java: JAVA_HOME is honoured for both mvnw and the
package jar. Credentials are generated into .local/ci-e2e/creds.env (mode 600)
and are never uploaded as artifacts.
"""

import argparse
import base64
import os
import secrets
import signal
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def repo(relative):
    return ROOT / relative


class Stack:
    def __init__(self):
        self.state = self.absolute(os.environ.get("APPHUB_CI_STATE_DIR", ".local/ci-e2e"))
        self.workspace = self.absolute(os.environ.get("APPHUB_CI_WORKSPACE", ".local/ci-e2e-workspace"))
        self.api_port = int(os.environ.get("APPHUB_CI_API_PORT", "8081"))
        self.web_port = int(os.environ.get("APPHUB_CI_WEB_PORT", "5174"))
        self.mysql_port = int(os.environ.get("APPHUB_CI_MYSQL_PORT", "33306"))
        self.container = os.environ.get("APPHUB_CI_MYSQL_CONTAINER", "apphub-ci-mysql")
        self.db_name = os.environ.get("APPHUB_CI_DB_NAME", "apphub_ci")
        self.db_user = "apphub_api"
        self.state.mkdir(parents=True, exist_ok=True)

    @staticmethod
    def absolute(path):
        candidate = Path(path)
        return candidate if candidate.is_absolute() else ROOT / candidate

    def log(self, message):
        print(f"[ci-e2e] {message}", flush=True)

    @property
    def environment(self):
        environment = dict(os.environ)
        java_home = environment.get("JAVA_HOME")
        if java_home:
            environment["PATH"] = str(Path(java_home) / "bin") + os.pathsep + environment.get("PATH", "")
        return environment

    def docker(self, *arguments, check=True):
        return subprocess.run(["docker", *arguments], check=check, capture_output=True,
                              text=True, timeout=600, env=self.environment)

    # ---------------------------------------------------------------- phases

    def preflight(self):
        try:
            probe = self.docker("info", "--format", "{{.ServerVersion}}")
        except (subprocess.CalledProcessError, FileNotFoundError, subprocess.TimeoutExpired) as error:
            detail = (getattr(error, "stderr", "") or str(error)).strip()
            raise SystemExit(
                "Docker preflight failed: no reachable Docker engine.\n"
                "Integration tests (Testcontainers MySQL 8.4) and the E2E stack need a real engine; "
                "this run fails closed instead of silently skipping them.\n"
                f"DOCKER_HOST={os.environ.get('DOCKER_HOST', '(default)')}\n"
                f"detail: {detail[:400]}")
        version = probe.stdout.strip()
        (self.state / "docker-version.txt").write_text(version + "\n")
        self.log(f"docker ok: server {version}")

    def load_creds(self):
        path = self.state / "creds.env"
        creds = {}
        if path.exists():
            for line in path.read_text().splitlines():
                if "=" in line and not line.startswith("#"):
                    key, value = line.split("=", 1)
                    creds[key] = value
        return creds

    def generate_creds(self):
        path = self.state / "creds.env"
        if path.exists():
            self.log(f"reusing generated credentials {path}")
            return self.load_creds()
        creds = {
            "MYSQL_ROOT_PASSWORD": secrets.token_urlsafe(24),
            "MYSQL_PASSWORD": secrets.token_urlsafe(24),
            "APPHUB_BOOTSTRAP_ADMIN_PASSWORD": secrets.token_urlsafe(24),
            "E2E_VIEWER_PASSWORD": secrets.token_urlsafe(24),
            "APPHUB_SECRET_MASTER_KEY": base64.b64encode(secrets.token_bytes(32)).decode(),
            "APPHUB_LOG_CURSOR_KEY": base64.b64encode(secrets.token_bytes(32)).decode(),
        }
        descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(descriptor, "w") as out:
            for key, value in creds.items():
                out.write(f"{key}={value}\n")
        self.log(f"generated throwaway credentials at {path} (mode 600, never an artifact input)")
        return creds

    def mysql_up(self, creds):
        self.docker("rm", "-f", self.container, check=False)
        # V5__immutable_version_guards.sql creates triggers; with binary logging
        # on (the mysql:8.4 default) that needs log_bin_trust_function_creators=1
        # unless the migration user were root. Testcontainers' MySQLContainer
        # behaves the same way for the backend integration tests.
        self.docker("run", "-d", "--name", self.container,
                    "-e", f"MYSQL_ROOT_PASSWORD={creds['MYSQL_ROOT_PASSWORD']}",
                    "-e", f"MYSQL_DATABASE={self.db_name}",
                    "-e", f"MYSQL_USER={self.db_user}",
                    "-e", f"MYSQL_PASSWORD={creds['MYSQL_PASSWORD']}",
                    "-p", f"127.0.0.1:{self.mysql_port}:3306",
                    "mysql:8.4", "--log-bin-trust-function-creators=1")
        self.log(f"mysql:8.4 container '{self.container}' starting on 127.0.0.1:{self.mysql_port}")

    def mysql_wait(self, creds, timeout_seconds=240):
        deadline = time.monotonic() + timeout_seconds
        while time.monotonic() < deadline:
            state = self.docker("inspect", "-f", "{{.State.Running}}", self.container, check=False)
            if state.stdout.strip() != "true":
                logs = self.docker("logs", "--tail", "60", self.container, check=False)
                raise SystemExit("MySQL container exited before becoming ready:\n"
                                 + (logs.stdout or "") + (logs.stderr or ""))
            ping = self.docker("exec", "-e", f"MYSQL_PWD={creds['MYSQL_ROOT_PASSWORD']}", self.container,
                               "mysqladmin", "ping", "--silent", check=False)
            if ping.returncode == 0:
                self.log("mysql ready")
                return
            time.sleep(2)
        raise SystemExit("MySQL container did not become ready within the deadline")

    def api_build(self):
        log_path = self.state / "api-build.log"
        self.log("building apphub-api (skip tests) ...")
        with open(log_path, "w") as out:
            result = subprocess.run(
                [str(repo("backend/mvnw")), "-B", "-ntp", "-f", str(repo("backend/pom.xml")),
                 "-pl", "apphub-api", "-am", "package", "-DskipTests"],
                cwd=ROOT, stdout=out, stderr=subprocess.STDOUT, env=self.environment)
        if result.returncode != 0:
            raise SystemExit(f"apphub-api build failed; see {log_path}")
        jars = sorted(repo("backend/apphub-api/target").glob("apphub-api-*.jar"),
                      key=lambda path: path.stat().st_mtime)
        if not jars:
            raise SystemExit("no apphub-api jar produced by the build")
        self.log(f"jar ready: {jars[-1].name}")
        return jars[-1]

    def wait_http(self, url, label, timeout_seconds, log_path=None):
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
        tail = ""
        if log_path and Path(log_path).exists():
            tail = "\n".join(Path(log_path).read_text().splitlines()[-25:])
        raise SystemExit(f"{label} did not answer {url} within {timeout_seconds}s "
                         f"(last error: {last_error})\n{tail}")

    def api_up(self, jar, creds):
        log_path = self.state / "api.log"
        environment = self.environment
        environment.update({
            "APPHUB_DB_URL": f"jdbc:mysql://127.0.0.1:{self.mysql_port}/{self.db_name}?connectionTimeZone=UTC",
            "APPHUB_DB_USERNAME": self.db_user,
            "APPHUB_DB_PASSWORD": creds["MYSQL_PASSWORD"],
            "APPHUB_BOOTSTRAP_ADMIN_USERNAME": "admin",
            "APPHUB_BOOTSTRAP_ADMIN_PASSWORD": creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"],
            "APPHUB_API_ADDRESS": "127.0.0.1",
            "APPHUB_API_PORT": str(self.api_port),
            "APPHUB_CONFIG_STORE_DIRECTORY": str(self.state / "api-state/configs"),
            "APPHUB_SECRET_STORE_DIRECTORY": str(self.state / "api-state/secrets"),
            "APPHUB_SECRET_MASTER_KEY": creds["APPHUB_SECRET_MASTER_KEY"],
            "APPHUB_LOG_DIRECTORY": str(self.state / "api-state/logs"),
            "APPHUB_LOG_CURSOR_KEY": creds["APPHUB_LOG_CURSOR_KEY"],
            "APPHUB_ALLOWED_ROOT_BASES": str(self.workspace),
        })
        environment.pop("APPHUB_AI_API_KEY", None)  # the AI surface stays fail-closed in CI
        java_home = environment.get("JAVA_HOME")
        java = str(Path(java_home) / "bin/java") if java_home else "java"
        with open(log_path, "w") as log_file:
            process = subprocess.Popen([java, "-jar", str(jar)], cwd=ROOT, env=environment,
                                       stdout=log_file, stderr=subprocess.STDOUT, start_new_session=True)
        (self.state / "api.pid").write_text(f"{process.pid}\n")
        self.wait_http(f"http://127.0.0.1:{self.api_port}/api/v1/auth/csrf",
                       "apphub-api", 180, log_path)
        self.log(f"apphub-api ready on 127.0.0.1:{self.api_port} (pid {process.pid})")

    def seed(self, creds):
        log_path = self.state / "seed.log"
        environment = self.environment
        environment.update({
            "APPHUB_CI_API_ORIGIN": f"http://127.0.0.1:{self.api_port}",
            "APPHUB_CI_MYSQL_CONTAINER": self.container,
            "APPHUB_CI_DB_NAME": self.db_name,
            "APPHUB_CI_WORKSPACE": str(self.workspace),
            "APPHUB_BOOTSTRAP_ADMIN_PASSWORD": creds["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"],
            "E2E_VIEWER_PASSWORD": creds["E2E_VIEWER_PASSWORD"],
            "MYSQL_ROOT_PASSWORD": creds["MYSQL_ROOT_PASSWORD"],
        })
        with open(log_path, "w") as out:
            result = subprocess.run([sys.executable, "-B", str(repo("tools/ci-e2e-seed.py"))],
                                    cwd=ROOT, stdout=out, stderr=subprocess.STDOUT, env=environment)
        if result.returncode != 0:
            raise SystemExit(f"E2E fixture seeding failed; see {log_path}")
        summary = "\n".join(Path(log_path).read_text().splitlines()[-4:])
        self.log("fixtures seeded:\n" + summary)

    def web_up(self):
        log_path = self.state / "web.log"
        environment = self.environment
        environment.update({
            "APPHUB_API_PROXY_TARGET": f"http://127.0.0.1:{self.api_port}",
            "DISABLE_HMR": "true",
        })
        with open(log_path, "w") as log_file:
            # --host 127.0.0.1: vite's default "localhost" resolves to ::1 only
            # on some hosts (macOS), which neither the readiness probe nor
            # Playwright's 127.0.0.1 base URL could reach.
            process = subprocess.Popen(["npm", "run", "dev", "--", "--port", str(self.web_port),
                                        "--strictPort", "--host", "127.0.0.1"],
                                       cwd=ROOT, env=environment,
                                       stdout=log_file, stderr=subprocess.STDOUT, start_new_session=True)
        (self.state / "web.pid").write_text(f"{process.pid}\n")
        self.wait_http(f"http://127.0.0.1:{self.web_port}/", "vite dev server", 120, log_path)
        self.log(f"vite ready on 127.0.0.1:{self.web_port} (pid {process.pid})")

    # ----------------------------------------------------------------- control

    def stop_pid_file(self, name):
        pid_file = self.state / name
        if not pid_file.exists():
            return
        pid = int(pid_file.read_text().strip())
        try:
            os.killpg(pid, signal.SIGTERM)
        except ProcessLookupError:
            pid_file.unlink(missing_ok=True)
            return
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            try:
                os.killpg(pid, 0)
            except ProcessLookupError:
                break
            time.sleep(0.5)
        else:
            try:
                os.killpg(pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
        pid_file.unlink(missing_ok=True)
        self.log(f"stopped {name.removesuffix('.pid')} (pid {pid})")

    def down(self):
        self.stop_pid_file("web.pid")
        self.stop_pid_file("api.pid")
        self.docker("rm", "-f", self.container, check=False)
        self.log(f"container removed; logs kept under {self.state}")

    def status(self):
        state = self.docker("inspect", "-f", "{{.State.Status}}", self.container, check=False)
        self.log(f"container {self.container}: {state.stdout.strip() or 'absent'}")
        for name in ("api.pid", "web.pid"):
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

    def up(self):
        self.preflight()
        creds = self.generate_creds()
        self.mysql_up(creds)
        self.mysql_wait(creds)
        jar = self.api_build()
        self.api_up(jar, creds)
        self.seed(creds)
        self.web_up()


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("command", choices=("preflight", "up", "down", "status"))
    args = parser.parse_args()
    stack = Stack()
    {"preflight": stack.preflight, "up": stack.up, "down": stack.down, "status": stack.status}[args.command]()


if __name__ == "__main__":
    main()
