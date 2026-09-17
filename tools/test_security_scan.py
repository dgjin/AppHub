#!/usr/bin/env python3
"""Negative-fixture tests for tools/security-scan.py (P6-08).

Run: python3 -B tools/test_security_scan.py

Every case builds a throwaway repository tree with exactly the surface the scanner reads
(package-lock.json, the three Maven dependency lists, systemd units, env templates, runtime
sources) and injects one violation. Dependency cases replay recorded OSV answers through
--osv-responses so the suite stays offline; the last test runs the scanner over the real
repository for the static dimensions, pinning the calibration against the committed tree.
"""

import json
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.dont_write_bytecode = True

TOOLS = Path(__file__).resolve().parent
REPO = TOOLS.parent
SCANNER = TOOLS / "security-scan.py"

UNIT_API = """[Unit]
Description=apphub API
[Service]
Type=exec
User=apphub-api
Group=apphub
WorkingDirectory=/opt/apphub/current
ExecStart=/usr/bin/java -jar /opt/apphub/current/apphub-api.jar
[Install]
WantedBy=multi-user.target
"""
UNIT_RUNNER = UNIT_API.replace("apphub-api", "apphub-runner")

GOOGLE_KEY = "AIza" + "0123456789ABCDEFGHIJKLMNOPQRSTUVWXY"  # exactly 35 characters after the prefix
GITHUB_TOKEN = "ghp_" + "Ab1Cd2Ef3Gh4Ij5Kl6Mn7Op8Qr9St0Uv1Wx2"
SLACK_TOKEN = "xoxb-" + "123456789012-abcdefghijklmnop"
OPENAI_KEY = "sk-" + "Ab1Cd2Ef3Gh4Ij5Kl6Mn7Op8Qr9St0Uv"
AWS_KEY = "AKIA" + "3ZQ7F2KLMNPQRSTU"
REAL_PEM = ("-----BEGIN RSA PRIVATE KEY-----\n"
            + ("MIIEowIBAAKCAQEAwZ8xK2mB4vN7pQ1rT5uW9xY3aC6dE0fG4hJ8kL" * 4) + "\n"
            + "-----END RSA PRIVATE KEY-----\n")
# The credential fixtures are assembled at run time: this test file is committed, and the
# real-repository regression scans tools/ too, so no scannable literal may live in source.
FIXTURE_VALUE = "Q7f2Lm9Rt4" + "Wz8Kp3"
FIXTURE_URL = "postgres://app9:" + "Kf3Xm9Qz2Wp8" + "@db.internal:5432/apphub"


def write(root: Path, relative: str, text: str) -> None:
    path = root / relative
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


def build_tree(root: Path, fillers: int = 90) -> Path:
    packages = {"": {"name": "fixture-root", "version": "1.0.0"}}
    for index in range(11):
        entry = {"version": f"1.{index}.0"}
        if index == 0:
            entry["integrity"] = "sha512-" + ("A1b2C3d4E5f6G7h8" * 8) + "=="
        packages[f"node_modules/clean-pkg-{index}"] = entry
    write(root, "package-lock.json", json.dumps(
        {"name": "fixture-root", "lockfileVersion": 3, "packages": packages}, indent=2))

    write(root, "backend/pom.xml", "<project/>\n")
    for module in ("core", "api", "runner"):
        write(root, f"backend/apphub-{module}/pom.xml", "<project/>\n")
    write(root, "backend/apphub-core/target/security-deps.txt",
          "The following files have been resolved:\n"
          "   org.springframework.boot:spring-boot-starter-jdbc:jar:4.0.8:compile -- module spring.boot.starter.jdbc [auto]\n")
    write(root, "backend/apphub-api/target/security-deps.txt",
          "The following files have been resolved:\n"
          "   dev.apphub:apphub-core:jar:0.1.0-SNAPSHOT:compile\n"
          "   org.apache.tomcat.embed:tomcat-embed-core:jar:11.0.24:compile -- module org.apache.tomcat.embed.core\n")
    write(root, "backend/apphub-runner/target/security-deps.txt",
          "The following files have been resolved:\n"
          "   dev.apphub:apphub-core:jar:0.1.0-SNAPSHOT:compile\n"
          "   com.zaxxer:HikariCP:jar:7.0.2:compile -- module com.zaxxer.hikari\n")

    write(root, "deploy/systemd/apphub-api.service", UNIT_API)
    write(root, "deploy/systemd/apphub-runner.service", UNIT_RUNNER)
    write(root, "deploy/env/api.env.template", "APPHUB_API_PORT=8081\n")
    write(root, "deploy/env/runner.env.template",
          "APPHUB_RUNNER_IDENTITY=__REPLACE_UNIQUE_RUNNER_IDENTITY__\n")

    write(root, "backend/apphub-api/src/main/java/Api.java", "class Api {}\n")
    write(root, "backend/apphub-core/src/main/java/Core.java", "class Core {}\n")
    write(root, "backend/apphub-runner/src/main/java/Runner.java", "class Runner {}\n")
    write(root, "backend/apphub-runner/src/main/resources/application.yml", "server:\n  port: 0\n")
    for index in range(fillers):
        write(root, f"notes/filler-{index:03d}.txt", f"filler {index}\n")
    return root


def advisory(vuln_id: str = "GHSA-test-0001-0001", severity: str = "CRITICAL",
             package: str = "left-pad", ecosystem: str = "npm", fixed: str = "9.9.9") -> dict:
    document = {
        "id": vuln_id,
        "summary": f"fixture advisory for {package}",
        "affected": [{"package": {"ecosystem": ecosystem, "name": package},
                      "ranges": [{"type": "SEMVER", "events": [{"introduced": "0"}, {"fixed": fixed}]}]}],
    }
    if severity:
        document["database_specific"] = {"severity": severity}
    return document


def write_replay(root: Path, responses: dict) -> Path:
    path = root / "osv-replay.json"
    path.write_text(json.dumps({"responses": responses}), encoding="utf-8")
    return path


def waiver(overrides: dict | None = None) -> dict:
    record = {"id": "GHSA-test-0001-0001", "package": "left-pad", "scope": "fixture scope",
              "reason": "fixture reason", "confirmedBy": "fixture-operator",
              "confirmedAt": "2026-09-16"}
    record.update(overrides or {})
    return record


class SecurityScanTests(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = build_tree(Path(self._tmp.name) / "repo")

    def tearDown(self):
        self._tmp.cleanup()

    def run_scan(self, *extra, checks="deps,secrets,privileges"):
        return subprocess.run(
            [sys.executable, "-B", str(SCANNER), "--root", str(self.root), "--checks", checks, *extra],
            capture_output=True, text=True, check=False)

    def add_npm_advisory(self, severity="CRITICAL", vuln_id="GHSA-test-0001-0001"):
        document = json.loads((self.root / "package-lock.json").read_text(encoding="utf-8"))
        document["packages"]["node_modules/left-pad"] = {"version": "1.0.0"}
        (self.root / "package-lock.json").write_text(json.dumps(document), encoding="utf-8")
        return write_replay(self.root, {"npm|left-pad|1.0.0": [advisory(vuln_id, severity)]})

    # ------------------------------------------------------------------ deps

    def test_clean_tree_passes_every_check(self):
        replay = write_replay(self.root, {})
        result = self.run_scan("--osv-responses", str(replay))
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("security scan passed", result.stdout)
        self.assertIn("npmPackages=11", result.stdout)
        self.assertIn("mavenCoordinates=3", result.stdout)

    def test_npm_critical_advisory_blocks(self):
        replay = self.add_npm_advisory()
        result = self.run_scan("--osv-responses", str(replay))
        self.assertEqual(result.returncode, 1)
        self.assertIn("GHSA-test-0001-0001", result.stdout)
        self.assertIn("BLOCKING [deps]", result.stdout)

    def test_maven_advisory_detected_and_reactor_artifacts_skipped(self):
        replay = write_replay(self.root, {
            "Maven|org.apache.tomcat.embed:tomcat-embed-core|11.0.24": [
                advisory("GHSA-test-0002-0002", "HIGH",
                         "org.apache.tomcat.embed:tomcat-embed-core", "Maven", fixed="11.0.25")]})
        result = self.run_scan("--osv-responses", str(replay), "--json", str(self.root / "report.json"))
        self.assertEqual(result.returncode, 1)
        report = json.loads((self.root / "report.json").read_text(encoding="utf-8"))
        self.assertEqual(report["summaries"]["deps"]["mavenCoordinates"], 3)
        self.assertEqual(report["findings"]["deps"][0]["id"], "GHSA-test-0002-0002")
        self.assertIn("11.0.25", result.stdout + json.dumps(report))

    def test_moderate_advisory_is_reported_but_not_blocking(self):
        replay = self.add_npm_advisory(severity="MODERATE")
        result = self.run_scan("--osv-responses", str(replay), "--json", str(self.root / "report.json"))
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertIn("advisory [deps] GHSA-test-0001-0001", result.stdout)
        report = json.loads((self.root / "report.json").read_text(encoding="utf-8"))
        self.assertEqual(report["status"], "passed")
        self.assertEqual(len(report["advisories"]), 1)
        self.assertEqual(report["advisories"][0]["severity"], "MODERATE")

    def test_unknown_severity_blocks(self):
        replay = self.add_npm_advisory(severity=None)
        result = self.run_scan("--osv-responses", str(replay))
        self.assertEqual(result.returncode, 1)
        self.assertIn("UNKNOWN", result.stdout)

    def test_critical_waived_by_recorded_exception_passes(self):
        replay = self.add_npm_advisory()
        write(self.root, "deploy/security-exceptions.json", json.dumps([waiver()]))
        result = self.run_scan("--osv-responses", str(replay), "--json", str(self.root / "report.json"))
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertIn("waived  [deps] GHSA-test-0001-0001", result.stdout)
        report = json.loads((self.root / "report.json").read_text(encoding="utf-8"))
        self.assertEqual(report["status"], "passed")
        self.assertEqual(report["waived"][0]["confirmedBy"], "fixture-operator")
        self.assertTrue(report["findings"]["deps"][0]["waived"])
        self.assertEqual(report["advisories"], [])

    def test_stale_exception_fails(self):
        replay = self.add_npm_advisory()
        write(self.root, "deploy/security-exceptions.json",
              json.dumps([waiver({"id": "GHSA-other-9999-9999"})]))
        result = self.run_scan("--osv-responses", str(replay))
        self.assertEqual(result.returncode, 1)
        self.assertIn("stale exception", result.stdout)

    def test_exception_missing_confirmation_rejected(self):
        replay = self.add_npm_advisory()
        record = waiver()
        del record["confirmedBy"]
        write(self.root, "deploy/security-exceptions.json", json.dumps([record]))
        result = self.run_scan("--osv-responses", str(replay))
        self.assertEqual(result.returncode, 1)
        self.assertIn("missing confirmedBy", result.stdout)

    def test_missing_maven_lists_fail_closed_with_the_command(self):
        for module in ("core", "api", "runner"):
            (self.root / f"backend/apphub-{module}/target/security-deps.txt").unlink()
        replay = write_replay(self.root, {})
        result = self.run_scan("--osv-responses", str(replay))
        self.assertEqual(result.returncode, 1)
        self.assertIn("security-deps.txt", result.stdout)
        self.assertIn("dependency:list", result.stdout)

    def test_missing_package_lock_fails(self):
        (self.root / "package-lock.json").unlink()
        replay = write_replay(self.root, {})
        result = self.run_scan("--osv-responses", str(replay))
        self.assertEqual(result.returncode, 1)
        self.assertIn("package-lock.json is missing", result.stdout)

    def test_unreadable_replay_file_fails(self):
        path = self.root / "broken.json"
        path.write_text("{not json", encoding="utf-8")
        result = self.run_scan("--osv-responses", str(path))
        self.assertEqual(result.returncode, 1)
        self.assertIn("unreadable", result.stdout)

    # --------------------------------------------------------------- secrets

    def test_real_private_key_detected(self):
        write(self.root, "config/keys/deploy-key.txt", REAL_PEM)
        result = self.run_scan(checks="secrets")
        self.assertEqual(result.returncode, 1)
        self.assertIn("private-key", result.stdout)

    def test_truncated_fixture_keys_are_ignored(self):
        write(self.root, "backend/apphub-api/src/test/java/Fixture.java",
              'Files.writeString(base.resolve("server.pem"), "-----BEGIN PRIVATE KEY-----\\nMIIB\\n");\n'
              '# -----BEGIN RSA PRIVATE KEY-----\n')
        result = self.run_scan(checks="secrets")
        self.assertEqual(result.returncode, 0, result.stdout)

    def test_well_known_token_prefixes_detected(self):
        write(self.root, "src/leaked.ts",
              f'const aws = "{AWS_KEY}";\nconst gh = "{GITHUB_TOKEN}";\nconst slack = "{SLACK_TOKEN}";\n'
              f'const google = "{GOOGLE_KEY}";\nconst openai = "{OPENAI_KEY}";\n')
        result = self.run_scan(checks="secrets")
        self.assertEqual(result.returncode, 1)
        for rule in ("aws-access-key-id", "github-token", "slack-token", "google-api-key", "openai-key"):
            self.assertIn(rule, result.stdout)

    def test_credential_in_url_detected_and_placeholders_ignored(self):
        write(self.root, "src/db.py", f'url = "{FIXTURE_URL}"\n')
        result = self.run_scan(checks="secrets")
        self.assertEqual(result.returncode, 1)
        self.assertIn("credential-in-url", result.stdout)

        write(self.root, "src/db.py",
              'url = "mysql://root:private-marker@127.0.0.1:3306/apphub"\n'
              'other = "https://user:secret@example.invalid/"\n'
              'templated = "postgres://app:${DB_PASSWORD}@db.internal/x"\n')
        result = self.run_scan(checks="secrets")
        self.assertEqual(result.returncode, 0, result.stdout)

    def test_secret_assignments_detected_and_placeholders_ignored(self):
        write(self.root, "src/settings.py", f'api_key = "{FIXTURE_VALUE}"\n')
        result = self.run_scan(checks="secrets")
        self.assertEqual(result.returncode, 1)
        self.assertIn("secret-assignment", result.stdout)

        write(self.root, "src/settings.py", "\n".join((
            'password = "Startup-integration-password-123!";',
            "API_TOKEN=abcdef1234567890",
            "password: ${APPHUB_BOOTSTRAP_ADMIN_PASSWORD}",
            'token = ""',
            "secret = None",
            "secrets = load_all()",
            'password = os.environ.get("APPHUB_BOOTSTRAP_ADMIN_PASSWORD")',
            "this.secretRefs = secretRefs;",
            'api_key: __REPLACE_ME__',
            'note = "credentials: same-origin; the module never builds an absolute URL"',
            "passwordTransport = \"stdin to MYSQL_PWD; never command-line arguments\"",
            'DB = {"password": "execution_jobs.id"}',
        )) + "\n")
        result = self.run_scan(checks="secrets")
        self.assertEqual(result.returncode, 0, result.stdout)

    def test_entropy_rules_limited_to_the_config_surface(self):
        hex_blob = "3f8a2b9c1d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8"
        base_blob = "Ab3Xy9Qw2Er4Ty6Ui8Op0As1Df3Gh5Jk7Lz9Xc2Vb4Nm6Qw8Er0Ty2Ui4Op6As8Df0Gh2Jk4"
        write(self.root, "notes/app.yml", f"token_blob: {hex_blob}\nmixed: {base_blob}\n")
        result = self.run_scan(checks="secrets")
        self.assertEqual(result.returncode, 1)
        self.assertIn("hex-blob", result.stdout)
        self.assertIn("base64-blob", result.stdout)

        (self.root / "notes/app.yml").unlink()
        write(self.root, "src/legacy/code.ts",
              f"export const first = '{hex_blob}';\nexport const second = '{base_blob}';\n")
        result = self.run_scan(checks="secrets")
        self.assertEqual(result.returncode, 0, result.stdout)

    def test_ignored_directories_and_binaries_are_skipped(self):
        for relative in ("node_modules/pkg/leak.js", ".local/leak.env", "dist/leak.js",
                         "build/leak.js", "backend/apphub-core/target/leak.js", ".tools/leak.txt"):
            write(self.root, relative, f'const key = "{GITHUB_TOKEN}";\n')
        binary = self.root / "assets/blob.bin"
        binary.parent.mkdir(parents=True, exist_ok=True)
        binary.write_bytes(b"\x00\x01" + GITHUB_TOKEN.encode() + b"\x00")
        result = self.run_scan(checks="secrets")
        self.assertEqual(result.returncode, 0, result.stdout)

    # ------------------------------------------------------------ privileges

    def test_runner_runtime_docker_socket_reference_fails(self):
        write(self.root, "backend/apphub-runner/src/main/java/Runner.java",
              'class Runner { String socket = "/var/run/docker.sock"; }\n')
        result = self.run_scan(checks="privileges")
        self.assertEqual(result.returncode, 1)
        self.assertIn("privilege-fragment", result.stdout)

    def test_env_template_docker_host_fails(self):
        write(self.root, "deploy/env/runner.env.template",
              "APPHUB_RUNNER_IDENTITY=__REPLACE_UNIQUE_RUNNER_IDENTITY__\n"
              "DOCKER_HOST=unix:///var/run/docker.sock\n")
        result = self.run_scan(checks="privileges")
        self.assertEqual(result.returncode, 1)
        self.assertIn("DOCKER_HOST", result.stdout)
        self.assertIn("docker.sock", result.stdout)

    def test_systemd_docker_group_and_ambient_capabilities_fail(self):
        write(self.root, "deploy/systemd/apphub-runner.service",
              UNIT_RUNNER.replace("[Install]",
                                  "SupplementaryGroups=docker\nAmbientCapabilities=CAP_NET_ADMIN\n[Install]"))
        result = self.run_scan(checks="privileges")
        self.assertEqual(result.returncode, 1)
        self.assertIn("systemd-group", result.stdout)
        self.assertIn("systemd-capability", result.stdout)

    def test_compose_socket_mount_and_privileged_fail(self):
        write(self.root, "deploy/compose.yaml",
              "services:\n  api:\n    image: apphub-api\n    privileged: true\n    volumes:\n"
              "      - /var/run/docker.sock:/var/run/docker.sock\n")
        result = self.run_scan(checks="privileges")
        self.assertEqual(result.returncode, 1)
        self.assertIn("compose-docker.sock", result.stdout)
        self.assertIn("compose-privileged", result.stdout)

    def test_missing_privilege_target_fails(self):
        shutil.rmtree(self.root / "deploy" / "env")
        result = self.run_scan(checks="privileges")
        self.assertEqual(result.returncode, 1)
        self.assertIn("privilege surface target missing", result.stdout)

    # ---------------------------------------------------------------- misc

    def test_json_report_shape(self):
        replay = write_replay(self.root, {})
        result = self.run_scan("--osv-responses", str(replay), "--json", str(self.root / "report.json"),
                               checks="deps,secrets")
        self.assertEqual(result.returncode, 0, result.stdout)
        report = json.loads((self.root / "report.json").read_text(encoding="utf-8"))
        self.assertEqual(report["status"], "passed")
        self.assertEqual(report["checks"], ["deps", "secrets"])
        self.assertEqual(report["summaries"]["deps"]["osvMode"], "replay")
        self.assertEqual(report["findings"]["deps"], [])
        self.assertIn("package-lock.json", report["files"])
        self.assertEqual(len(report["files"]["package-lock.json"]), 64)

    def test_unknown_check_rejected(self):
        result = self.run_scan(checks="bogus")
        self.assertEqual(result.returncode, 1)
        self.assertIn("unknown check", result.stdout)

    def test_real_repository_static_dimensions_pass(self):
        result = subprocess.run(
            [sys.executable, "-B", str(SCANNER), "--root", str(REPO), "--checks", "secrets,privileges"],
            capture_output=True, text=True, check=False)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("security scan passed", result.stdout)


if __name__ == "__main__":
    unittest.main()
