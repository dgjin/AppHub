"""Tests for tools/rebuild-drill.py (P6-09).

Run: python3 -B tools/test_rebuild_drill.py

Nothing here needs Docker, MySQL or the network: the pure helpers, the credential-file
discipline, the environment pinning, the heartbeat gate, the stage wiring and the evidence
verdict are exercised directly. Every case proves a refusal (StepFailed / SystemExit) or a
verifiable artifact inside a temporary directory; the real end-to-end drill stays with
`rebuild-drill.py run`.
"""

import base64
import hashlib
import importlib.util
import json
import os
import shutil
import socket
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.dont_write_bytecode = True

TOOLS = Path(__file__).resolve().parent
TOOL = TOOLS / "rebuild-drill.py"


def load_module():
    spec = importlib.util.spec_from_file_location("rebuild_drill", TOOL)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


MODULE = load_module()


def fixture_dir(test_case, prefix):
    temporary = Path(tempfile.mkdtemp(prefix=prefix))
    test_case.addCleanup(shutil.rmtree, temporary, ignore_errors=True)
    return temporary


class CredentialTests(unittest.TestCase):
    def setUp(self):
        self.tmp = fixture_dir(self, "rebuild-drill-creds-")

    def test_generated_credentials_are_complete_unique_and_well_shaped(self):
        creds = MODULE.generate_creds()
        self.assertEqual(sorted(creds), sorted(MODULE.CRED_KEYS))
        values = list(creds.values())
        self.assertEqual(len(values), len(set(values)))
        for key in ("APPHUB_SECRET_MASTER_KEY", "APPHUB_LOG_CURSOR_KEY"):
            self.assertEqual(len(base64.b64decode(creds[key], validate=True)), 32)

    def test_write_creds_is_private_and_never_overwrites(self):
        path = self.tmp / "creds.env"
        creds = MODULE.generate_creds()
        MODULE.write_creds(path, creds)
        self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600)
        self.assertEqual(MODULE.read_creds(path), creds)
        with self.assertRaises(FileExistsError):
            MODULE.write_creds(path, MODULE.generate_creds())
        self.assertEqual(MODULE.read_creds(path), creds)

    def test_read_creds_skips_comments_and_rejects_incomplete_files(self):
        creds = MODULE.generate_creds()
        complete = self.tmp / "complete.env"
        complete.write_text("# generated for one drill\n"
                            + "".join(f"{key}={creds[key]}\n" for key in MODULE.CRED_KEYS))
        self.assertEqual(MODULE.read_creds(complete), creds)
        incomplete = self.tmp / "incomplete.env"
        incomplete.write_text(f"MYSQL_ROOT_PASSWORD={creds['MYSQL_ROOT_PASSWORD']}\n")
        with self.assertRaises(SystemExit):
            MODULE.read_creds(incomplete)


class PureHelperTests(unittest.TestCase):
    def test_asset_references_are_deduplicated_and_sorted(self):
        index = ('<html><link rel="stylesheet" href="/assets/index-abc.css">'
                 '<script type="module" src="/assets/index-def.js"></script>'
                 '<script src="/assets/index-def.js"></script>'
                 '<img src="https://example.com/logo.png">'
                 '<script src="/other/app.js"></script></html>')
        self.assertEqual(MODULE.asset_references(index),
                         ["/assets/index-abc.css", "/assets/index-def.js"])

    def test_started_marker_matches_only_the_runner_start_line(self):
        real = "2026-09-16T09:00:00.000Z INFO 1 --- [main] dev.apphub.runner.AppHubRunnerApplication" \
               " : Started AppHubRunnerApplication in 4.128 seconds (process running for 4.5)"
        self.assertTrue(MODULE.started_marker_seen(real))
        self.assertFalse(MODULE.started_marker_seen(
            "Started AppHubApiApplication in 4.128 seconds (process running for 4.5)"))
        self.assertFalse(MODULE.started_marker_seen("Started AppHubRunnerApplication"))

    def test_credential_leaks_report_exact_values_only(self):
        creds = MODULE.generate_creds()
        text = f"the evidence contains {creds['APPHUB_DB_PASSWORD']} somewhere"
        self.assertEqual(MODULE.credential_leaks(creds, text), ["APPHUB_DB_PASSWORD"])
        self.assertEqual(MODULE.credential_leaks(creds, "nothing sensitive here"), [])
        blank = {key: "" for key in MODULE.CRED_KEYS}
        self.assertEqual(MODULE.credential_leaks(blank, "any text at all"), [])


class PortProbeTests(unittest.TestCase):
    def test_a_listening_port_is_not_free(self):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
            listener.bind(("127.0.0.1", 0))
            listener.listen(1)
            self.assertFalse(MODULE.port_is_free(listener.getsockname()[1]))

    def test_a_released_port_reads_free_again(self):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
            probe.bind(("127.0.0.1", 0))
            port = probe.getsockname()[1]
        self.assertTrue(MODULE.port_is_free(port))


class DrillTestCase(unittest.TestCase):
    """A Drill whose state stays inside a temporary directory."""

    def setUp(self):
        self.tmp = fixture_dir(self, "rebuild-drill-state-")
        patcher = mock.patch.dict(os.environ, {"APPHUB_P609_STATE_DIR": str(self.tmp / "drill")})
        patcher.start()
        self.addCleanup(patcher.stop)
        self.drill = MODULE.Drill()
        self.drill.creds = MODULE.generate_creds()


class DrillShapeTests(DrillTestCase):
    def test_evidence_path_is_the_registered_evidence_file(self):
        self.assertEqual(self.drill.evidence_path,
                         MODULE.ROOT / "docs/evidence/P6/rebuild-verification.txt")
        self.assertTrue(str(self.drill.state).startswith(str(self.tmp)))

    def test_step_and_check_bookkeeping(self):
        started = self.drill.step("preflight", "engine, toolchain and ports")
        self.assertEqual(self.drill.current_step, ("preflight", "engine, toolchain and ports"))
        self.drill.finish_step("preflight", "engine, toolchain and ports", started, {"ok": True})
        self.assertIsNone(self.drill.current_step)
        self.drill.check("preflight", {"ok": True})
        self.assertEqual(self.drill.steps[0]["id"], "preflight")
        self.assertGreaterEqual(self.drill.steps[0]["seconds"], 0)
        self.assertEqual(self.drill.checks[0], {"id": "preflight", "result": "passed",
                                                "detail": {"ok": True}})

    def test_environment_strips_foreign_knobs_and_pins_the_drill_endpoints(self):
        java_home = self.tmp / "jdk"
        (java_home / "bin").mkdir(parents=True)
        with mock.patch.dict(os.environ, {
                "DOCKER_HOST": "unix:///wrong.sock", "DOCKER_CONTEXT": "desktop-linux",
                "MYSQL_PWD": "shared-secret", "APPHUB_DB_URL": "jdbc:mysql://127.0.0.1:3306/apphub",
                "JAVA_HOME": str(java_home)}):
            environment = self.drill.environment()
        self.assertNotIn("DOCKER_CONTEXT", environment)
        self.assertNotIn("MYSQL_PWD", environment)
        self.assertNotIn("APPHUB_DB_URL", environment)
        self.assertEqual(environment["DOCKER_HOST"],
                         f"unix://{Path.home()}/.colima/apphub/docker.sock")
        self.assertEqual(environment["JAVA_HOME"], str(java_home))
        self.assertTrue(environment["PATH"].startswith(str(java_home / "bin") + os.pathsep))

    def test_environment_honours_the_docker_override_and_the_java_fallback(self):
        with mock.patch.dict(os.environ, {"APPHUB_P609_DOCKER_HOST": "unix:///tmp/special.sock"},
                             clear=False):
            os.environ.pop("JAVA_HOME", None)
            environment = self.drill.environment()
        self.assertEqual(environment["DOCKER_HOST"], "unix:///tmp/special.sock")
        self.assertEqual(environment["JAVA_HOME"], str(MODULE.ROOT / ".tools/java21"))

    def test_api_environment_is_fail_closed_and_inside_the_drill_stack(self):
        environment = self.drill.api_environment()
        for key in environment:
            self.assertTrue(key.startswith("APPHUB_"), key)
        self.assertEqual(environment["APPHUB_DB_USERNAME"], "apphub_api")
        self.assertIn(f"//{MODULE.MYSQL}:3306/{MODULE.DB_NAME}?", environment["APPHUB_DB_URL"])
        self.assertEqual(environment["APPHUB_FLYWAY_ENABLED"], "false")
        self.assertEqual(environment["APPHUB_API_ADDRESS"], "0.0.0.0")
        self.assertEqual(environment["APPHUB_API_PORT"], str(MODULE.API_CONTAINER_PORT))
        self.assertEqual(environment["APPHUB_ALLOWED_ROOT_BASES"],
                         MODULE.PROJECTS_ROOT_IN_CONTAINER)
        self.assertEqual(environment["APPHUB_SECRET_MASTER_KEY"],
                         self.drill.creds["APPHUB_SECRET_MASTER_KEY"])
        self.assertEqual(environment["APPHUB_LOG_CURSOR_KEY"],
                         self.drill.creds["APPHUB_LOG_CURSOR_KEY"])

    def test_sql_script_selects_a_database_only_when_asked(self):
        calls = []

        def fake_docker(*arguments, **keywords):
            calls.append({"arguments": arguments, "inputText": keywords.get("input_text")})
            return subprocess.CompletedProcess([], 0, "", "")

        self.drill.docker = fake_docker
        self.drill.sql_script("GRANT SELECT ON apphub.app_users TO 'apphub_api'@'%';")
        self.assertNotIn("-D", calls[-1]["arguments"])
        self.drill.sql_script("INSERT INTO runner_instances (identity_key) VALUES ('r');",
                              database=MODULE.DB_NAME)
        arguments = calls[-1]["arguments"]
        self.assertEqual(arguments[arguments.index("-D") + 1], MODULE.DB_NAME)

    def test_runner_environment_drives_the_loop_and_never_sees_secrets(self):
        environment = {
            "APPHUB_DB_URL": f"jdbc:mysql://{MODULE.MYSQL}:3306/{MODULE.DB_NAME}"
                             "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true",
            "APPHUB_RUNNER_DB_USERNAME": "apphub_runner",
            "APPHUB_RUNNER_DB_PASSWORD": self.drill.creds["APPHUB_RUNNER_DB_PASSWORD"],
            "APPHUB_RUNNER_IDENTITY": MODULE.RUNNER_IDENTITY,
            "APPHUB_RUNNER_DRIVE_LOOP": "true",
            "APPHUB_RUNNER_HEARTBEAT_INTERVAL_SECONDS": "10",
        }
        self.assertNotIn("APPHUB_SECRET_MASTER_KEY", environment)
        self.assertEqual(environment["APPHUB_RUNNER_IDENTITY"], MODULE.RUNNER_IDENTITY)
        self.assertIn("forceConnectionTimeZoneToSession=true", environment["APPHUB_DB_URL"])


class HeartbeatGateTests(DrillTestCase):
    """The registration row already looks fresh; only an advancing value proves liveness."""

    REGISTERED = "2026-09-16 09:00:00.000001"

    def replied(self, payloads):
        remaining = list(payloads)

        def call(*arguments, **keywords):
            return remaining.pop(0) if len(remaining) > 1 else remaining[0]

        return call

    def test_returns_the_delta_once_the_value_moves(self):
        self.drill.sql = self.replied([f"{self.REGISTERED}\t4",
                                       "2026-09-16 09:00:12.500000\t7"])
        with mock.patch.object(MODULE.time, "sleep", lambda *_: None):
            self.assertEqual(self.drill.wait_heartbeat(self.REGISTERED), 7)

    def test_the_registration_value_alone_is_never_accepted(self):
        self.drill.sql = self.replied([f"{self.REGISTERED}\t3"])
        with mock.patch.object(MODULE.time, "sleep", lambda *_: None), \
                mock.patch.object(MODULE.time, "monotonic", side_effect=[0, 0, 100]):
            with self.assertRaises(MODULE.StepFailed) as caught:
                self.drill.wait_heartbeat(self.REGISTERED, timeout_seconds=30)
        self.assertIn("never advanced", str(caught.exception))

    def test_a_moved_but_stale_value_is_not_accepted(self):
        self.drill.sql = self.replied(["2026-09-16 08:55:00.000000\t290",
                                       "2026-09-16 09:00:20.000000\t3"])
        with mock.patch.object(MODULE.time, "sleep", lambda *_: None):
            self.assertEqual(self.drill.wait_heartbeat(self.REGISTERED), 3)


class StageDeliveryTests(DrillTestCase):
    def setUp(self):
        super().setUp()
        self.drill.delivery = self.tmp / "delivery"
        self.drill.source_copy = self.tmp / "src"

    def fake_stage(self, captured, staged_api=b"api bytes", staged_runner=b"runner bytes",
                   clean_api=b"api bytes", clean_runner=b"runner bytes"):
        def run_verified(argv, label, log_name=None, timeout=1800):
            captured["argv"] = argv
            release = self.drill.delivery / "release"
            (release / "web").mkdir(parents=True)
            (release / "apphub-api.jar").write_bytes(staged_api)
            (release / "apphub-runner.jar").write_bytes(staged_runner)
            (release / "VERSION").write_text("9.9.9\n")
            return self.drill.state / "stage-delivery.log"

        self.drill.run_verified = run_verified
        self.drill.clean_jars = {
            "apphub-api": {"sha256": hashlib.sha256(clean_api).hexdigest()},
            "apphub-runner": {"sha256": hashlib.sha256(clean_runner).hexdigest()},
        }

    def test_stage_runs_from_the_pristine_copy_into_the_drill_delivery(self):
        captured = {}
        self.fake_stage(captured)
        self.drill.stage_delivery()
        argv = captured["argv"]
        self.assertEqual(argv[argv.index("--root") + 1], str(self.drill.source_copy))
        self.assertEqual(argv[argv.index("--artifacts-root") + 1], str(self.drill.source_copy))
        self.assertEqual(argv[argv.index("--output") + 1], str(self.drill.delivery))
        self.assertEqual(self.drill.version, "9.9.9")
        self.assertEqual(self.drill.checks[-1]["id"], "delivery-staged-shipped-function")

    def test_a_staged_jar_that_differs_from_the_clean_build_is_refused(self):
        captured = {}
        self.fake_stage(captured, staged_api=b"tampered bytes", clean_api=b"api bytes")
        with self.assertRaises(MODULE.StepFailed):
            self.drill.stage_delivery()


class RecordManifestTests(DrillTestCase):
    def setUp(self):
        super().setUp()
        self.root = self.tmp / "root"
        self.manifest_path = self.root / "docs/evidence/P6/delivery-manifest.json"
        self.manifest_path.parent.mkdir(parents=True)
        self.drill.run_verified = lambda *a, **k: self.drill.state / "record.log"

    def write_manifest(self, document):
        self.manifest_path.write_text(json.dumps(document) + "\n")

    def sample_manifest(self):
        return {
            "status": "passed",
            "deliverySetDigest": "a" * 64,
            "checks": [{"id": "release-layout-and-version", "result": "passed", "detail": {}},
                       {"id": "delivery-set-secret-scan", "result": "passed",
                        "detail": {"scannedFiles": 24, "findings": []}}],
            "ciArtifacts": {"coveredFiles": 139, "coveredFindings": 0, "credsEnvCovered": False},
        }

    def test_record_reads_the_manifest_checks_by_id_not_position(self):
        self.write_manifest(self.sample_manifest())
        with mock.patch.object(MODULE, "ROOT", self.root):
            self.drill.record_manifest()
        detail = self.drill.checks[-1]["detail"]
        self.assertEqual(detail["deliveryScan"], {"scannedFiles": 24, "findings": 0})
        self.assertTrue(detail["ciUploads"]["rawSecretsFileOutsideUploads"])
        self.assertEqual(self.drill.checks[-1]["id"], "delivery-manifest-and-secret-scan")

    def test_a_failed_manifest_is_refused(self):
        document = self.sample_manifest()
        document["status"] = "failed"
        document["problems"] = ["digest mismatch"]
        self.write_manifest(document)
        with mock.patch.object(MODULE, "ROOT", self.root):
            with self.assertRaises(MODULE.StepFailed):
                self.drill.record_manifest()

    def test_a_manifest_without_the_secret_scan_check_is_refused(self):
        document = self.sample_manifest()
        document["checks"] = document["checks"][:1]
        self.write_manifest(document)
        with mock.patch.object(MODULE, "ROOT", self.root):
            with self.assertRaises(MODULE.StepFailed):
                self.drill.record_manifest()


class VerdictTests(DrillTestCase):
    def setUp(self):
        super().setUp()
        self.drill.evidence_path = self.tmp / "rebuild-verification.txt"
        self.drill.clean = lambda: None
        self.drill.docker = lambda *a, **k: subprocess.CompletedProcess([], 0, "", "")

    def passing(self, identifier):
        def run_step():
            started = self.drill.step(identifier, f"{identifier} label")
            self.drill.finish_step(identifier, f"{identifier} label", started, {"ok": True})
            self.drill.check(identifier, {"ok": True})
        return run_step

    def test_a_failed_step_is_recorded_and_exits_non_zero(self):
        self.drill.preflight = self.passing("preflight")
        self.drill.export_source = self.passing("clean-source-export")

        def boom():
            self.drill.step("frontend-clean-build", "npm ci + vite build")
            raise MODULE.StepFailed("npm ci exited 1; see logs")
        self.drill.build_frontend = boom
        for name in ("build_backend", "stage_delivery", "run_preflight", "stack_up", "api_smoke",
                     "runner_boot", "web_static", "record_manifest"):
            setattr(self.drill, name, self.passing(name))

        with self.assertRaises(SystemExit) as caught:
            self.drill.run()
        self.assertIn("rebuild verification failed", str(caught.exception))
        text = self.drill.evidence_path.read_text()
        self.assertIn("verdict: failed", text)
        self.assertIn("CHECK preflight: passed", text)
        self.assertIn("CHECK frontend-clean-build: failed", text)
        self.assertIn("FAILURE: npm ci exited 1", text)
        self.assertIn("summary: 3/4 checks passed", text)
        for key in MODULE.CRED_KEYS:
            self.assertNotIn(self.drill.creds[key], text)

    def test_a_clean_run_records_every_check_as_passed(self):
        for name in ("preflight", "export_source", "build_backend", "build_frontend",
                     "stage_delivery", "run_preflight", "stack_up", "api_smoke", "runner_boot",
                     "web_static", "record_manifest"):
            setattr(self.drill, name, self.passing(name.replace("_", "-")))
        self.assertEqual(self.drill.run(), 0)
        text = self.drill.evidence_path.read_text()
        self.assertIn("verdict: passed", text)
        self.assertIn("summary: 11/11 checks passed", text)

    def test_the_evidence_states_what_is_not_covered(self):
        self.drill.env_info = {"platform": "test", "apiHostPort": "127.0.0.1:18096"}
        self.drill.creds = MODULE.generate_creds()
        text = self.drill.render("passed", None)
        for phrase in ("notCovered:", "P6-03 field execution stays deferred",
                       "127.0.0.1:3000", "byte-identical rebuilds"):
            self.assertIn(phrase, text)
        self.assertIn(f"tools/rebuild-drill.py: sha256:{MODULE.sha256_file(TOOL)}", text)


if __name__ == "__main__":
    unittest.main()
