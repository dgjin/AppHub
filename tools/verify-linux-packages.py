#!/usr/bin/env python3
"""Verify existing Linux JARs on the dedicated daemon; never build or migrate."""
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import socket
import stat
import subprocess
import sys
import tempfile
import threading
import time
import zipfile

ROOT = Path(__file__).resolve().parents[1]
HOST = "unix:///Users/dgjin/.colima/apphub/docker.sock"
SOURCE = "apphub-java21-contract-validation"
MYSQL = "apphub-dev-mysql"
IMAGE = "eclipse-temurin:21-jdk"
LABEL = "dev.apphub.p1-verification"
OUTPUT = ROOT / "docs/evidence/P1/linux-packaged-runtime.json"
DB_URL = "jdbc:mysql://127.0.0.1:33306/apphub?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"


class VerificationError(Exception):
    """Only fixed, non-sensitive error codes may cross the reporting boundary."""


def require(condition, code):
    if not condition:
        raise VerificationError(code)


def docker_environment():
    # In particular, DOCKER_CONTEXT must not override the dedicated endpoint.
    env = {key: value for key, value in os.environ.items()
           if not key.startswith(("DOCKER_", "APPHUB_", "MYSQL_"))}
    env["DOCKER_HOST"] = HOST
    return env


def docker(*args, input=None, timeout=60, check=True):
    try:
        result = subprocess.run(["docker", *args], env=docker_environment(),
                                input=input, capture_output=True, text=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        raise VerificationError("docker-command-timeout") from None
    except OSError:
        raise VerificationError("docker-command-unavailable") from None
    if check and result.returncode:
        # Never print command arguments, SQL, environment, or raw stderr.
        raise VerificationError("docker-command-failed")
    return result


def inspect(name):
    return json.loads(docker("inspect", name).stdout)[0]


def read_private_env(path):
    require(not path.is_symlink() and stat.S_IMODE(path.stat().st_mode) == 0o600,
            "credentials-file-must-be-private")
    result = {}
    for line in path.read_text().splitlines():
        if not line or line.startswith("#"):
            continue
        key, separator, value = line.partition("=")
        require(bool(separator) and bool(re.fullmatch(r"[A-Z_]+", key)), "invalid-env-file")
        require(key not in result, "duplicate-env-key")
        result[key] = value
    for key in ("APPHUB_DB_USERNAME", "APPHUB_DB_PASSWORD", "APPHUB_BOOTSTRAP_ADMIN_PASSWORD"):
        require(bool(result.get(key)), "required-private-credential-missing")
    if "APPHUB_DB_URL" in result:
        require(result["APPHUB_DB_URL"] in (
            DB_URL, "jdbc:mysql://127.0.0.1:33306/apphub?connectionTimeZone=UTC"),
            "unexpected-database-endpoint")
    return result


def private_env(path, values):
    with open(path, "x", opener=lambda name, flags: os.open(name, flags, 0o600)) as stream:
        for key, value in values.items():
            require("\n" not in value and "\r" not in value, "invalid-env-value")
            stream.write(f"{key}={value}\n")


def check_mysql():
    data = inspect(MYSQL)
    require(data["Config"].get("Labels", {}).get("dev.apphub.environment") ==
            "isolated-development", "mysql-isolation-label-mismatch")
    expected = {"3306/tcp": [{"HostIp": "127.0.0.1", "HostPort": "33306"}]}
    require(data["HostConfig"].get("PortBindings") == expected, "mysql-port-binding-mismatch")
    require(data["HostConfig"].get("NetworkMode") != "host", "mysql-network-mismatch")
    require(data["State"]["Running"], "mysql-not-running")
    return {"container": MYSQL, "isolationLabelVerified": True,
            "publishedEndpoint": "127.0.0.1:33306", "imageId": data["Image"]}


def root_sql(sql):
    # Recheck the dedicated container immediately before every privileged action.
    check_mysql()
    return docker("exec", "-i", MYSQL, "sh", "-c",
                  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" MYSQL_HISTFILE=/dev/null '
                  'exec mysql --protocol=socket --user=root --batch --skip-column-names',
                  input=sql + "\n").stdout.strip()


def select_only_grants(text, username):
    principal = f"`{username}`@`%`"
    return set(text.splitlines()) == {
        f"GRANT USAGE ON *.* TO {principal}",
        f"GRANT SELECT ON `apphub`.* TO {principal}",
    }


class AttachedRun:
    """Capture bounded attach output in RAM; Docker's persistent log driver is off."""
    def __init__(self, name):
        self.output = bytearray()
        self.process = subprocess.Popen(["docker", "start", "--attach", name],
                                        env=docker_environment(), stdout=subprocess.PIPE,
                                        stderr=subprocess.STDOUT)
        self.thread = threading.Thread(target=self._read, daemon=True)
        self.thread.start()

    def _read(self):
        while True:
            chunk = self.process.stdout.read1(65536)
            if not chunk:
                break
            if len(self.output) < 2_000_000:
                self.output.extend(chunk[:2_000_000 - len(self.output)])

    def text(self):
        return bytes(self.output).decode("utf-8", errors="replace")

    def close(self):
        try:
            self.process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            self.process.terminate()  # Only the local attach client, never an existing service.
            self.process.wait(timeout=5)
        self.thread.join(timeout=5)
        self.process.stdout.close()


def markers(text, role):
    name = "AppHubApiApplication" if role == "api" else "AppHubRunnerApplication"
    return {
        "springBootStarted": bool(re.search(r"Started " + name + r" in [0-9.]+ seconds", text)),
        "java21Startup": bool(re.search(r"Starting " + name + r" v0\.1\.0-SNAPSHOT using Java 21[.\s]", text)),
        "connectionPoolStarted": "HikariPool-1 - Start completed." in text,
        "jpaInitialized": "Initialized JPA EntityManagerFactory" in text,
        "webServerStarted": "Tomcat started on port 8082 (http)" in text,
        "applicationFailed": "APPLICATION FAILED TO START" in text or "Application run failed" in text,
        "shutdownHookObserved": "SpringApplicationShutdownHook" in text or "ionShutdownHook" in text,
    }


def safe_state(data):
    return {key: data["State"].get(key) for key in
            ("Status", "Running", "ExitCode", "OOMKilled", "StartedAt", "FinishedAt")}


def runtime_facts(data, image_id, role):
    env = dict(entry.split("=", 1) for entry in data["Config"].get("Env", []) if "=" in entry)
    mounts = data.get("Mounts", [])
    facts = {
        "container": data["Name"].lstrip("/"), "imageId": data["Image"],
        "networkMode": data["HostConfig"]["NetworkMode"],
        "mountCount": len(mounts), "noSocketMount": not mounts,
        "noHostDirectoryMount": not mounts, "privileged": data["HostConfig"]["Privileged"],
        "logDriver": data["HostConfig"]["LogConfig"]["Type"],
        "bootstrapPasswordAbsent": "APPHUB_BOOTSTRAP_ADMIN_PASSWORD" not in env,
        "command": data["Config"]["Cmd"],
        "configuredOsUser": data["Config"].get("User", ""),
        "productionOsLeastPrivilegeVerified": False,
    }
    require(data["Image"] == image_id and not mounts and not facts["privileged"],
            "runtime-isolation-mismatch")
    require(facts["networkMode"] == "host" and facts["logDriver"] == "none" and
            facts["bootstrapPasswordAbsent"] and facts["command"] == ["java", "-jar", "/apphub.jar"],
            "runtime-configuration-mismatch")
    require(env.get("APPHUB_DB_URL") == DB_URL and
            env.get("SPRING_FLYWAY_ENABLED") == "false" and
            env.get("SPRING_JPA_HIBERNATE_DDL_AUTO") == "validate",
            "runtime-database-configuration-mismatch")
    allowed = {"APPHUB_DB_URL", "SPRING_FLYWAY_ENABLED", "SPRING_JPA_HIBERNATE_DDL_AUTO"}
    if role == "api":
        allowed.update({"APPHUB_DB_USERNAME", "APPHUB_DB_PASSWORD", "APPHUB_API_ADDRESS", "APPHUB_API_PORT"})
        require(env.get("APPHUB_API_ADDRESS") == "127.0.0.1" and
                env.get("APPHUB_API_PORT") == "8082", "api-binding-mismatch")
        require(bool(env.get("APPHUB_DB_USERNAME")) and bool(env.get("APPHUB_DB_PASSWORD")),
                "api-credentials-missing")
        facts.update({"address": "127.0.0.1", "port": 8082, "flywayEnabled": False, "ddlAuto": "validate"})
    else:
        allowed.update({"APPHUB_RUNNER_DB_USERNAME", "APPHUB_RUNNER_DB_PASSWORD", "SPRING_MAIN_WEB_APPLICATION_TYPE"})
        require("APPHUB_DB_USERNAME" not in env and "APPHUB_DB_PASSWORD" not in env,
                "runner-received-api-credentials")
        require(bool(env.get("APPHUB_RUNNER_DB_USERNAME")) and bool(env.get("APPHUB_RUNNER_DB_PASSWORD")) and
                env.get("SPRING_MAIN_WEB_APPLICATION_TYPE") == "none", "runner-configuration-mismatch")
        facts.update({"apiCredentialsAbsent": True, "webApplicationType": "none",
                      "flywayEnabled": False, "ddlAuto": "validate"})
    overrides = {key for key in env if key.startswith(("APPHUB_", "SPRING_")) or
                 key in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")}
    require(overrides.issubset(allowed), "unexpected-runtime-override")
    return facts


def build_inputs(directory):
    inputs = ["pom.xml", "mvnw", ".mvn"]
    for module in ("apphub-core", "apphub-api", "apphub-runner"):
        inputs.extend([f"{module}/pom.xml", f"{module}/src"])
    copied = directory / "build-inputs"
    copied.mkdir()
    manifest = {}
    for relative in inputs:
        destination = copied / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        docker("cp", f"{SOURCE}:/workspace/{relative}", str(destination))
        current = ROOT / "backend" / relative
        observed = [destination] if destination.is_file() else sorted(destination.rglob("*"))
        expected = [current] if current.is_file() else sorted(current.rglob("*"))
        observed_files = {str(path.relative_to(copied)): path for path in observed if path.is_file()}
        expected_files = {str(path.relative_to(ROOT / "backend")): path for path in expected if path.is_file()}
        require(observed_files.keys() == expected_files.keys(), "build-source-file-set-differs")
        for name, path in observed_files.items():
            require(not path.is_symlink() and not expected_files[name].is_symlink() and
                    path.read_bytes() == expected_files[name].read_bytes(), "build-source-content-differs")
            manifest[name] = hashlib.sha256(path.read_bytes()).hexdigest()
    require(bool(manifest), "build-source-empty")
    return {"matchesCurrentWorkspace": True, "fileCount": len(manifest), "sha256ByPath": manifest,
            "scope": "Module source/tests/resources, Maven POMs, Unix wrapper and wrapper configuration; compared with stopped successful clean-verify container, not a signed build attestation."}


def jar_metadata(path, role):
    with zipfile.ZipFile(path) as jar:
        manifest = jar.read("META-INF/MANIFEST.MF").decode().replace("\r\n ", "")
        fields = dict(line.split(": ", 1) for line in manifest.splitlines() if ": " in line)
        require(fields.get("Implementation-Version") == "0.1.0-SNAPSHOT", "unexpected-jar-version")
        expected_class = f"dev.apphub.{role}.AppHub{'Api' if role == 'api' else 'Runner'}Application"
        require(fields.get("Start-Class") == expected_class, "unexpected-jar-entrypoint")
        config = jar.read("BOOT-INF/classes/application.yml")
        source = ROOT / f"backend/apphub-{role}/src/main/resources/application.yml"
        require(config == source.read_bytes(), "packaged-configuration-differs")
        return {"sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
                "implementationVersion": fields["Implementation-Version"],
                "springBootVersion": fields.get("Spring-Boot-Version"),
                "startClass": expected_class, "configurationMatchesSource": True}


def java_runtime(name):
    result = docker("exec", name, "java", "-XshowSettings:properties", "-version")
    text = result.stdout + result.stderr
    facts = {}
    for key in ("java.version", "java.runtime.version", "java.vendor", "os.name", "os.arch"):
        match = re.search(r"^\s*" + re.escape(key) + r" = ([A-Za-z0-9_.+() /-]+)$", text, re.M)
        require(match is not None, "java-runtime-property-missing")
        facts[key] = match.group(1)
    require(facts["java.version"].startswith("21.") and facts["os.name"] == "Linux",
            "runtime-not-linux-java21")
    return facts


def loopback_listener(name):
    # The host-network namespace is inside the Linux VM, not the macOS host.
    # Read only this port's LISTEN rows; never persist the namespace socket table.
    result = docker("exec", name, "sh", "-c",
                    'for file in /proc/net/tcp /proc/net/tcp6; do '
                    'while read -r slot address remote state rest; do '
                    'case "$address:$state" in *:1F92:0A) printf "%s\\n" "$address";; esac; '
                    'done < "$file"; done')
    rows = result.stdout.splitlines()
    require(bool(rows) and set(rows).issubset({"0100007F:1F92",
            "0000000000000000FFFF00000100007F:1F92"}), "api-not-loopback-only")
    return {"port": 8082, "loopbackOnly": True, "listenSocketCount": len(rows),
            "source": "Linux /proc/net/tcp and tcp6 LISTEN entries"}


def smoke(credentials, directory):
    output = directory / "http.json"
    env = {key: value for key, value in os.environ.items() if not key.startswith("APPHUB_")}
    env.update({key: value for key, value in credentials.items() if key in
                ("APPHUB_BOOTSTRAP_ADMIN_USERNAME", "APPHUB_BOOTSTRAP_ADMIN_PASSWORD")})
    env["PYTHONDONTWRITEBYTECODE"] = "1"
    result = subprocess.run([sys.executable, str(ROOT / "tools/smoke-api.py"),
                             "--port", "8082", "--output", str(output)],
                            env=env, capture_output=True, text=True, timeout=200)
    if output.exists():
        report = json.loads(output.read_text())
    else:
        report = {"status": "not-passed", "steps": []}
    report["processExitCode"] = result.returncode
    report["contractChecksPassed"] = result.returncode == 0 and report["status"] == "passed"
    report["checks"] = len(report["steps"])
    return report


def main():
    require(OUTPUT.parent.is_dir() and not OUTPUT.is_symlink(), "invalid-evidence-path")
    report = {"recordedAt": datetime.now(timezone.utc).isoformat(),
              "surface": "linux-packaged-api-and-runner", "status": "not-passed",
              "docker": {"host": HOST, "contextRemoved": True, "defaultDaemonUsed": False},
              "build": {"mavenExecuted": False, "sourceContainer": SOURCE},
              "api": {"status": "not-run"}, "runner": {"status": "not-run"},
              "cleanup": {}, "failures": [],
              "redaction": "No credentials, cookies, SQL, raw logs, or environment dumps retained."}
    suffix = secrets.token_hex(8)
    names = {role: f"apphub-p1-{role}-{suffix}" for role in ("api", "runner")}
    owned = []
    attached = {}
    account = "p1_runner_" + suffix
    account_owned = False
    private = None
    stage = "preflight"

    def failure(where, error):
        # Unknown exception messages can include request bodies or passwords.
        code = str(error) if isinstance(error, VerificationError) else type(error).__name__
        report["failures"].append({"stage": where, "code": code})

    def create(role, env_path, jar_path, image_id):
        name = names[role]
        docker("create", "--pull=never", "--name", name, "--label", f"{LABEL}={suffix}",
               "--network", "host", "--log-driver", "none", "--env-file", str(env_path),
               image_id, "java", "-jar", "/apphub.jar")
        owned.append(name)
        env_path.unlink()  # Docker has consumed it; do not retain private copies.
        docker("cp", str(jar_path), f"{name}:/apphub.jar")
        facts = runtime_facts(inspect(name), image_id, role)
        attached[role] = AttachedRun(name)
        return facts

    try:
        local = ROOT / ".local"
        require(local.is_dir() and not local.is_symlink() and
                not stat.S_IMODE(local.stat().st_mode) & 0o077, "local-directory-must-be-private")
        credentials = read_private_env(local / "api.env")
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 8082))
        source = inspect(SOURCE)
        require(not source["State"]["Running"] and source["State"]["ExitCode"] == 0,
                "build-container-not-successfully-stopped")
        require(source["Config"]["WorkingDir"] == "/workspace", "unexpected-build-workdir")
        require(source["Config"].get("Labels", {}).get("dev.apphub.purpose") == "isolated-validation" and
                source["Config"]["Cmd"] == ["sh", "-c", "java -version && ./mvnw -B -ntp -o clean verify"],
                "unexpected-build-command-or-purpose")
        report["build"].update({"sourceState": safe_state(source), "sourceContainerId": source["Id"],
                                "verifiedCommand": source["Config"]["Cmd"]})
        image = json.loads(docker("image", "inspect", IMAGE).stdout)[0]
        require(image["Os"] == "linux" and source["Image"] == image["Id"], "build-runtime-image-mismatch")
        image_id = image["Id"]
        report["image"] = {"reference": IMAGE, "id": image_id,
                           "os": image["Os"], "architecture": image["Architecture"]}
        report["mysql"] = check_mysql()
        require(root_sql("SELECT @@GLOBAL.general_log;") == "0", "mysql-general-log-must-be-off")
        require(root_sql("SELECT GROUP_CONCAT(version ORDER BY installed_rank) FROM "
                         "apphub.flyway_schema_history WHERE success = 1;") == "1,2,3",
                "unexpected-existing-migrations")
        report["mysql"]["existingMigrations"] = ["1", "2", "3"]
        private = tempfile.TemporaryDirectory(prefix="p1-linux-", dir=local)
        directory = Path(private.name)
        report["build"]["inputs"] = build_inputs(directory)
        jars = {}
        for role in names:
            stage = f"copy-{role}-jar"
            jars[role] = directory / f"apphub-{role}.jar"
            source_path = f"/workspace/apphub-{role}/target/apphub-{role}-0.1.0-SNAPSHOT.jar"
            docker("cp", f"{SOURCE}:{source_path}", str(jars[role]))
            report[role]["artifact"] = {"source": source_path, **jar_metadata(jars[role], role)}

        stage = "api"
        try:
            env_path = directory / "api.env"
            private_env(env_path, {"APPHUB_DB_URL": DB_URL,
                                  "APPHUB_DB_USERNAME": credentials["APPHUB_DB_USERNAME"],
                                  "APPHUB_DB_PASSWORD": credentials["APPHUB_DB_PASSWORD"],
                                  "APPHUB_API_ADDRESS": "127.0.0.1", "APPHUB_API_PORT": "8082",
                                  "SPRING_FLYWAY_ENABLED": "false",
                                  "SPRING_JPA_HIBERNATE_DDL_AUTO": "validate"})
            report["api"]["runtime"] = create("api", env_path, jars["api"], image_id)
            deadline = time.monotonic() + 120
            while True:
                data = inspect(names["api"])
                observed = markers(attached["api"].text(), "api")
                report["api"].update({"state": safe_state(data), "startupMarkers": observed})
                if observed["springBootStarted"] or data["State"]["Status"] == "exited":
                    break
                require(time.monotonic() < deadline, "api-startup-timeout")
                time.sleep(0.5)
            require(data["State"]["Running"] and observed["springBootStarted"] and
                    observed["java21Startup"] and observed["connectionPoolStarted"] and
                    observed["jpaInitialized"] and observed["webServerStarted"] and
                    not observed["applicationFailed"], "api-startup-failed")
            report["api"]["javaRuntime"] = java_runtime(names["api"])
            report["api"]["listener"] = loopback_listener(names["api"])
            # Give Colima's localhost forwarding a bounded readiness check, on 8082 only.
            deadline = time.monotonic() + 30
            while True:
                try:
                    with socket.create_connection(("127.0.0.1", 8082), timeout=1):
                        break
                except OSError:
                    require(time.monotonic() < deadline, "api-localhost-forwarding-unavailable")
                    time.sleep(0.5)
            report["api"]["http"] = smoke(credentials, directory)
            require(report["api"]["http"]["contractChecksPassed"] and
                    report["api"]["http"]["checks"] == 17, "api-http-smoke-failed")
            require(inspect(names["api"])["State"]["Running"], "api-exited-after-smoke")
            report["api"]["status"] = "passed"
        except Exception as error:
            report["api"]["status"] = "not-passed"
            failure(stage, error)

        stage = "runner-account"
        try:
            require(account != credentials["APPHUB_DB_USERNAME"], "runner-account-not-independent")
            require(root_sql(f"SELECT COUNT(*) FROM mysql.user WHERE User='{account}';") == "0",
                    "temporary-account-already-exists")
            runner_password = secrets.token_hex(32)
            # The random, previously absent name belongs only to this run. Arm cleanup
            # before CREATE so an interrupted command cannot orphan a created account.
            account_owned = True
            root_sql(f"CREATE USER '{account}'@'%' IDENTIFIED BY '{runner_password}';\n"
                     f"GRANT SELECT ON apphub.* TO '{account}'@'%';")
            grants = root_sql(f"SHOW GRANTS FOR '{account}'@'%';")
            require(select_only_grants(grants, account), "runner-grants-not-select-only")
            query = docker("exec", "-i", MYSQL, "sh", "-c",
                           'IFS= read -r MYSQL_PWD; export MYSQL_PWD; '
                           'MYSQL_HISTFILE=/dev/null exec mysql --protocol=tcp --host=127.0.0.1 '
                           '--user="$1" --batch --skip-column-names', "verify", account,
                           input=runner_password + "\nSELECT CURRENT_USER();\n"
                           "SELECT COUNT(*) FROM apphub.flyway_schema_history;\n").stdout.splitlines()
            require(len(query) == 2 and query[0] == f"{account}@%" and query[1] == "3",
                    "runner-select-query-failed")
            report["runner"]["databaseAccount"] = {
                "temporary": True, "randomUniqueName": True, "differentFromApiAccount": True,
                "grantsVerified": True, "schema": "apphub", "schemaPrivileges": ["SELECT"],
                "globalPrivileges": ["USAGE"], "extraGrantsOrRoles": False,
                "authenticatedSelectSucceeded": True, "grantSource": "SHOW GRANTS",
                "passwordTransport": "stdin to MYSQL_PWD; never command-line arguments"}
            stage = "runner"
            env_path = directory / "runner.env"
            private_env(env_path, {"APPHUB_DB_URL": DB_URL,
                                  "APPHUB_RUNNER_DB_USERNAME": account,
                                  "APPHUB_RUNNER_DB_PASSWORD": runner_password,
                                  "SPRING_FLYWAY_ENABLED": "false",
                                  "SPRING_JPA_HIBERNATE_DDL_AUTO": "validate",
                                  "SPRING_MAIN_WEB_APPLICATION_TYPE": "none"})
            report["runner"]["runtime"] = create("runner", env_path, jars["runner"], image_id)
            deadline = time.monotonic() + 120
            while True:
                data = inspect(names["runner"])
                report["runner"]["state"] = safe_state(data)
                report["runner"]["startupMarkers"] = markers(attached["runner"].text(), "runner")
                if data["State"]["Status"] == "exited":
                    attached["runner"].thread.join(timeout=5)
                    break
                require(time.monotonic() < deadline, "runner-exit-timeout")
                time.sleep(0.5)
            observed = markers(attached["runner"].text(), "runner")
            report["runner"]["startupMarkers"] = observed
            require(data["State"]["ExitCode"] == 0 and not data["State"]["OOMKilled"] and
                    observed["springBootStarted"] and observed["java21Startup"] and
                    observed["connectionPoolStarted"] and observed["jpaInitialized"] and
                    not observed["applicationFailed"] and not observed["webServerStarted"],
                    "runner-startup-or-exit-failed")
            report["runner"].update({"status": "passed", "exitCode": 0,
                                      "p1Lifecycle": "Non-web initialization then normal exit; no persistent execution loop expected."})
        except Exception as error:
            report["runner"]["status"] = "not-passed"
            failure(stage, error)
    except Exception as error:
        failure(stage, error)
    finally:
        removed = []
        for name in reversed(owned):
            try:
                data = inspect(name)
                require(data["Config"].get("Labels", {}).get(LABEL) == suffix,
                        "cleanup-ownership-label-mismatch")
                if data["State"]["Running"]:
                    docker("stop", "--time", "15", name, timeout=30)
                docker("rm", name)
                removed.append(name)
            except Exception as error:
                failure("container-cleanup", error)
        for role, process in attached.items():
            try:
                process.close()
                report[role]["finalStartupMarkers"] = markers(process.text(), role)
            except Exception as error:
                failure("attach-cleanup", error)
        report["cleanup"]["createdContainersRemoved"] = len(removed) == len(owned)
        report["cleanup"]["removedContainers"] = removed
        if account_owned:
            try:
                root_sql(f"DROP USER IF EXISTS '{account}'@'%';")
                require(root_sql(f"SELECT COUNT(*) FROM mysql.user WHERE User='{account}';") == "0",
                        "temporary-account-remains")
                report["cleanup"]["temporaryRunnerAccountRemoved"] = True
            except Exception as error:
                report["cleanup"]["temporaryRunnerAccountRemoved"] = False
                failure("account-cleanup", error)
        if private is not None:
            try:
                private.cleanup()
                report["cleanup"]["temporaryFilesRemoved"] = True
            except Exception as error:
                failure("private-file-cleanup", error)
        report["cleanup"]["existingServicesStopped"] = False
        report["cleanup"]["existingDatabaseUsersOrVolumesRemoved"] = False
        if not report["failures"] and all(report[role]["status"] == "passed" for role in names):
            report["status"] = "passed"
        report["completedAt"] = datetime.now(timezone.utc).isoformat()
        OUTPUT.write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps({"status": report["status"], "api": report["api"]["status"],
                      "runner": report["runner"]["status"], "failures": report["failures"],
                      "evidence": str(OUTPUT)}))
    return 0 if report["status"] == "passed" else 1


if __name__ == "__main__":
    sys.exit(main())
