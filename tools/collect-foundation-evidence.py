#!/usr/bin/env python3
import csv
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import subprocess
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / "docs/evidence/P1"
DOCKER_ENV = {key: value for key, value in os.environ.items() if not key.startswith("DOCKER_")}
DOCKER_ENV["DOCKER_HOST"] = f"unix://{Path.home()}/.colima/apphub/docker.sock"


def run(*args, env=None):
    return subprocess.run(args, env=env, cwd=ROOT, capture_output=True, text=True, check=True).stdout


def main():
    OUTPUT.mkdir(parents=True, exist_ok=True)
    recorded_at = datetime.now(timezone.utc).isoformat()
    db = json.loads(run("docker", "inspect", "apphub-dev-mysql", env=DOCKER_ENV))[0]
    if db["Config"].get("Labels", {}).get("dev.apphub.environment") != "isolated-development":
        raise SystemExit("Unrecognized development database")
    bindings = db["HostConfig"]["PortBindings"]
    if bindings != {"3306/tcp": [{"HostIp": "127.0.0.1", "HostPort": "33306"}]}:
        raise SystemExit("Development database must only publish loopback port 33306")
    db_state = run("docker", "exec", "apphub-dev-mysql", "sh", "-c",
                   'MYSQL_PWD="$MYSQL_PASSWORD" mysql -u "$MYSQL_USER" -D "$MYSQL_DATABASE" -N -B '
                   '-e "SELECT VERSION(), CURRENT_USER(), DATABASE(); '
                   'SELECT version, success FROM flyway_schema_history ORDER BY installed_rank; '
                   'SELECT COUNT(*) FROM app_users; SELECT COUNT(*) FROM audit_events;"', env=DOCKER_ENV)
    listeners = run("lsof", "-nP", "-iTCP:3000", "-iTCP:3306", "-iTCP:8081", "-sTCP:LISTEN")
    if "127.0.0.1:8081 (LISTEN)" not in listeners:
        raise SystemExit("Packaged API is not listening on loopback port 8081")
    api_pids = [line.split()[1] for line in listeners.splitlines() if "127.0.0.1:8081 (LISTEN)" in line]
    api_command = run("ps", "-p", ",".join(api_pids), "-o", "command=")
    if ".tools/java21/bin/java -jar backend/apphub-api/target/apphub-api-0.1.0-SNAPSHOT.jar" not in api_command:
        raise SystemExit("Unexpected process on the packaged API port")
    connections = run("lsof", "-nP", "-a", "-p", ",".join(api_pids), "-iTCP")
    if "->127.0.0.1:3306 " in connections:
        raise SystemExit("API connected to the protected shared database")
    if "->127.0.0.1:33306 " not in connections:
        raise SystemExit("API database connection was not observed")
    paths = [ROOT / ".local", ROOT / ".local/api.env", ROOT / ".local/mysql.env"]
    permissions = {str(path.relative_to(ROOT)): oct(path.stat().st_mode & 0o777) for path in paths}
    if permissions != {".local": "0o700", ".local/api.env": "0o600", ".local/mysql.env": "0o600"}:
        raise SystemExit("Private development credential permissions are not owner-only")
    isolation = {
        "recordedAt": recorded_at, "status": "passed", "scope": "P1 development isolation, not production privilege acceptance",
        "dockerHost": DOCKER_ENV["DOCKER_HOST"], "databaseImageId": db["Image"],
        "databaseBindings": bindings, "databaseHealth": db["State"].get("Health", {}).get("Status"),
        "databaseVolumes": [{key: mount.get(key) for key in ("Type", "Name", "Destination")} for mount in db["Mounts"]],
        "databaseQueries": db_state.splitlines(), "listeners": listeners.splitlines(),
        "apiCommand": api_command.strip(), "apiConnections": connections.splitlines(), "permissions": permissions,
        "protectedServices": "Old 3000 and shared 3306 were only observed, never connected to, stopped or changed by this collector"
    }
    (OUTPUT / "isolation-bindings.json").write_text(json.dumps(isolation, indent=2) + "\n")
    dependencies = []
    for module in ("apphub-core", "apphub-api", "apphub-runner"):
        path = ROOT / "backend" / module / "target/dependency-tree.txt"
        dependencies.append(f"[{module}]\n{path.read_text()}")
    (OUTPUT / "maven-dependencies.txt").write_text("\n".join(dependencies))
    java = subprocess.run([str(ROOT / ".tools/java21/bin/java"), "-version"], capture_output=True, text=True, check=True)
    (OUTPUT / "runtime-java21.txt").write_text(recorded_at + "\nmacOS runtime:\n" + java.stdout + java.stderr
        + "\nLinux runtime/build reports: linux-full-tests.json and linux-packaged-runtime.json.\n")
    with (OUTPUT / "authorization-matrix.csv").open("w", newline="") as stream:
        writer = csv.writer(stream)
        writer.writerow(["testClass", "testCase", "outcome", "source"])
        report = ROOT / "backend/apphub-core/target/surefire-reports/TEST-dev.apphub.core.authorization.ProjectPolicyTest.xml"
        source = ET.parse(report).getroot()
        for case in source.findall("testcase"):
            outcome = "passed" if not any(case.find(kind) is not None for kind in ("failure", "error", "skipped")) else "not-passed"
            writer.writerow([case.get("classname"), case.get("name"), outcome, str(report.relative_to(ROOT))])
        if int(source.get("tests", "0")) == 0 or any(int(source.get(kind, "0")) for kind in ("failures", "errors", "skipped")):
            raise SystemExit("Authorization tests are empty or have failures, errors or skips")
    sources = [path for path in (ROOT / "backend").rglob("*") if path.is_file()
               and "target" not in path.parts and (path.suffix in {".java", ".xml", ".sql", ".yml", ".properties"} or path.name.startswith("mvnw"))]
    artifacts = list((ROOT / "backend").glob("apphub-*/target/apphub-*-0.1.0-SNAPSHOT.jar"))
    digest = lambda path: hashlib.sha256(path.read_bytes()).hexdigest()
    (OUTPUT / "foundation-manifest.json").write_text(json.dumps({
        "recordedAt": recorded_at, "stageStatus": "in-progress", "gitCommit": None,
        "sources": {str(path.relative_to(ROOT)): digest(path) for path in sorted(sources)},
        "artifacts": {str(path.relative_to(ROOT)): digest(path) for path in sorted(artifacts)},
        "limitations": ["Does not promote acceptance gates", "Production permissions and deployment remain P6 work",
                        "P2-P7 business flows are not covered by these foundation tests"]
    }, indent=2) + "\n")
    print(json.dumps({"status": "collected", "sourceFiles": len(sources), "artifacts": len(artifacts), "stageAccepted": False}))


if __name__ == "__main__":
    main()
