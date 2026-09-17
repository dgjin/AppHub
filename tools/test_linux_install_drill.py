"""Tests for tools/linux-install-drill.py (P6-03).

Run: python3 -B tools/test_linux_install_drill.py

Nothing here needs colima, MySQL or the network: the pure helpers (jar version rewrite,
guest-output parsing, secret scanning), the guest script templates, the drill bookkeeping,
the evidence render/write guards and the run sequence are exercised directly. The real
guest execution stays with `linux-install-drill.py run`.
"""

import json
import importlib.util
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

sys.dont_write_bytecode = True

TOOLS = Path(__file__).resolve().parent
TOOL = TOOLS / "linux-install-drill.py"


def load_module():
    spec = importlib.util.spec_from_file_location("p603_drill", TOOL)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


MODULE = load_module()


def fixture_dir(test_case, prefix):
    temporary = Path(tempfile.mkdtemp(prefix=prefix))
    test_case.addCleanup(shutil.rmtree, temporary, ignore_errors=True)
    return temporary


def build_fixture_jar(path, version):
    """A miniature Spring Boot-layout jar with both version carriers."""
    manifest = ("Manifest-Version: 1.0\r\n"
                f"Implementation-Version: {version}\r\n"
                "Main-Class: org.springframework.boot.loader.launch.JarLauncher\r\n"
                "\r\n")
    pom = ("artifactId=apphub-api\ngroupId=dev.apphub\n"
           f"version={version}\n")
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("META-INF/MANIFEST.MF", manifest)
        archive.writestr("META-INF/maven/dev.apphub/apphub-api/pom.properties", pom)
        archive.writestr("BOOT-INF/classes/dev/apphub/App.class", b"\xca\xfe\xba\xbe" + b"\x00" * 32)
        archive.writestr("org/springframework/boot/loader/launch/JarLauncher.class",
                         b"\xca\xfe\xba\xbe")


class DeriveVersionJarTests(unittest.TestCase):
    def setUp(self):
        self.tmp = fixture_dir(self, "p603-derive-")

    def test_only_the_two_version_carriers_change(self):
        source = self.tmp / "v1.jar"
        build_fixture_jar(source, MODULE.BASE_VERSION)
        source_digest = MODULE.sha256_file(source)
        destination = self.tmp / "v2.jar"
        changed = MODULE.derive_version_jar(source, destination, MODULE.BASE_VERSION,
                                            MODULE.UPGRADE_VERSION)
        self.assertEqual(sorted(changed), [
            "META-INF/MANIFEST.MF",
            "META-INF/maven/dev.apphub/apphub-api/pom.properties"])
        self.assertEqual(MODULE.jar_manifest_version(destination), MODULE.UPGRADE_VERSION)
        with zipfile.ZipFile(destination) as archive:
            pom = archive.read("META-INF/maven/dev.apphub/apphub-api/pom.properties").decode()
            self.assertIn(f"version={MODULE.UPGRADE_VERSION}", pom)
            self.assertNotIn(MODULE.BASE_VERSION, pom)
            self.assertEqual(archive.read("BOOT-INF/classes/dev/apphub/App.class"),
                             b"\xca\xfe\xba\xbe" + b"\x00" * 32)
        self.assertEqual(MODULE.sha256_file(source), source_digest,
                         "the source jar must stay byte-identical")

    def test_a_source_without_the_old_version_is_refused(self):
        source = self.tmp / "v1.jar"
        build_fixture_jar(source, "9.9.9")
        with self.assertRaises(SystemExit):
            MODULE.derive_version_jar(source, self.tmp / "v2.jar", MODULE.BASE_VERSION,
                                      MODULE.UPGRADE_VERSION)

    def test_jar_manifest_version_requires_the_stamp(self):
        path = self.tmp / "plain.jar"
        with zipfile.ZipFile(path, "w") as archive:
            archive.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n\n")
        with self.assertRaises(SystemExit):
            MODULE.jar_manifest_version(path)


class ParseHelperTests(unittest.TestCase):
    def test_parse_kv_keeps_well_formed_lines_only(self):
        output = ("os=Ubuntu 24.04.4 LTS\n"
                  "leftovers=0\n"
                  "no equals on this line\n"
                  "BadKey=1\n"
                  "unit_readwrite=/var/lib/apphub/configs /var/lib/apphub/secrets\n"
                  "token=a=b=c\n")
        values = MODULE.parse_kv(output)
        self.assertEqual(values["os"], "Ubuntu 24.04.4 LTS")
        self.assertEqual(values["leftovers"], "0")
        self.assertNotIn("no equals on this line", values)
        self.assertNotIn("BadKey", values)
        self.assertEqual(values["unit_readwrite"],
                         "/var/lib/apphub/configs /var/lib/apphub/secrets")
        self.assertEqual(values["token"], "a=b=c")

    def test_health_up_matches_only_a_json_status_up(self):
        self.assertTrue(MODULE.health_up('{"status":"UP","components":{}}'))
        self.assertTrue(MODULE.health_up('{ "status" : "UP" }'))
        self.assertFalse(MODULE.health_up('{"status":"DOWN"}'))
        self.assertFalse(MODULE.health_up("UNREACHABLE"))


class SecretScanTests(unittest.TestCase):
    def test_sha256_digests_are_exempt_from_the_shape_scan(self):
        self.assertEqual(MODULE.secret_shape_findings("digest sha256:" + "a" * 64), [])

    def test_raw_tokens_and_key_material_are_caught(self):
        findings = MODULE.secret_shape_findings("value " + "b" * 64)
        self.assertTrue(any(item.startswith("hex token") for item in findings))
        findings = MODULE.secret_shape_findings("token " + "Q" * 56)
        self.assertTrue(any(item.startswith("base64 token") for item in findings))
        findings = MODULE.secret_shape_findings(
            "-----BEGIN RSA PRIVATE KEY-----\nMIIE\n-----END RSA PRIVATE KEY-----")
        self.assertTrue(any(item.startswith("private key") for item in findings))

    def test_credential_leaks_reports_exact_values_only(self):
        secrets = {"temporaryAccountPw": MODULE.TEMPORARY_ACCOUNT_PW,
                   "blank": ""}
        text = f"leaked {MODULE.TEMPORARY_ACCOUNT_PW} here"
        self.assertEqual(MODULE.credential_leaks(secrets, text),
                         ["temporaryAccountPw"])
        self.assertEqual(MODULE.credential_leaks(secrets, "clean text"), [])


class GuestScriptTests(unittest.TestCase):
    def test_provisioning_scripts_carry_the_two_phase_contract(self):
        self.assertIn("--bootstrap-only", MODULE.script_bootstrap())
        self.assertIn("--grants-only", MODULE.script_grants())
        self.assertIn("--grants-only", MODULE.script_defect_and_refusal())

    def test_defect_script_proves_the_raw_1146_and_the_refusal(self):
        script = MODULE.script_defect_and_refusal()
        self.assertIn("GRANT SELECT ON apphub.app_users", script)
        self.assertIn("ERROR 1146", script)
        self.assertIn(MODULE.TEMPORARY_ACCOUNT_PW, script)

    def test_release_scripts_pass_the_full_argument_set(self):
        install = MODULE.script_install("/a/api.jar", "/a/runner.jar", "/a/web")
        for fragment in ("--api-jar /a/api.jar", "--runner-jar /a/runner.jar", "--web-dir /a/web"):
            self.assertIn(fragment, install)
        upgrade = MODULE.script_upgrade("/b/api.jar", "/b/runner.jar", "/b/web")
        for fragment in ("--api-jar /b/api.jar", "--runner-jar /b/runner.jar", "--web-dir /b/web"):
            self.assertIn(fragment, upgrade)

    def test_expect_failure_only_asserts_release_presence_when_asked(self):
        plain = MODULE.script_expect_failure("/a/api.jar", "/a/runner.jar", "/a/web")
        self.assertNotIn("release_present=", plain)
        asked = MODULE.script_expect_failure("/a/api.jar", "/a/runner.jar", "/a/web",
                                             release_version="9.9.9")
        self.assertIn("release_present=", asked)
        self.assertIn("/opt/apphub/releases/9.9.9", asked)

    def test_failure_scripts_touch_only_the_drill_database_port(self):
        self.assertIn("s#127.0.0.1:3306#127.0.0.1:3307#", MODULE.script_health_gate_break())
        self.assertIn("s#127.0.0.1:3307#127.0.0.1:3306#", MODULE.script_recover())

    def test_verify_script_covers_the_documented_matrix(self):
        script = MODULE.script_verify()
        for key in ("www_data_read=", "frozen_sums=", "me_anonymous=", "smoke_login=",
                    "runner_delete_grants=", "api_ddl_grants=", "unit_nnp=", "tls_subject=",
                    "actuator_via_nginx=", "release_dir_mode="):
            self.assertIn(key, script)

    def test_reset_and_cleanup_remove_every_object_and_prove_absence(self):
        reset = MODULE.script_reset()
        self.assertIn("DROP DATABASE IF EXISTS apphub", reset)
        self.assertIn("systemctl disable", reset)
        self.assertIn("userdel apphub-api", reset)
        self.assertIn("groupdel apphub", reset)
        self.assertIn("leftovers=", reset)
        cleanup = MODULE.script_cleanup()
        self.assertIn("userdel apphub-api", cleanup)
        self.assertIn("groupdel apphub", cleanup)
        kept = MODULE.script_cleanup(remove_work=False)
        self.assertIn("workdir_kept=1", kept)
        self.assertNotIn(f"rm -rf {MODULE.VM_WORK}", kept)

    def test_tamper_script_builds_both_refusal_cases(self):
        script = MODULE.script_preflight_tamper()
        self.assertIn("/tmp/p603-tamper-sha", script)
        self.assertIn("/tmp/p603-tamper-version", script)
        self.assertIn("echo 9.9.9 >", script)

    def test_guest_prefix_clears_the_host_proxy_environment(self):
        prefix = MODULE.GUEST_SCRIPT_PREFIX
        self.assertTrue(prefix.startswith("set -eu\n"))
        for variable in ("http_proxy", "https_proxy", "HTTP_PROXY", "HTTPS_PROXY",
                         "all_proxy", "ALL_PROXY"):
            self.assertIn(variable, prefix)

    def test_start_gate_requires_the_unit_main_pid_to_own_the_port(self):
        script = MODULE.script_start_and_wait()
        self.assertIn("MainPID", script)
        self.assertIn(f"sport = :{MODULE.API_PORT}", script)
        self.assertIn("health_gate=reached", script)
        self.assertIn("health_gate=timeout", script)
        self.assertIn("health_listener_pid=", script)

    def test_reset_and_cleanup_clear_orphans_and_prove_the_port_free(self):
        for script in (MODULE.script_reset(), MODULE.script_cleanup()):
            self.assertIn("pkill -f 'apphub-api.jar'", script)
            self.assertIn("pkill -f 'apphub-runner.jar'", script)
            self.assertIn("leftover_port=", script)
            self.assertIn(f"sport = :{MODULE.API_PORT}", script)

    def test_final_verify_checks_heartbeat_freshness_in_utc(self):
        script = MODULE.script_final_verify()
        self.assertIn("runner_heartbeat_stale=", script)
        self.assertIn("runner_restarts=", script)
        self.assertIn("UTC_TIMESTAMP(6)", script)


class MatchingKvTests(unittest.TestCase):
    def test_values_predicates_and_misses(self):
        output = "api_active=active\nrefused_rc=1\ncurrent=0.1.1-SNAPSHOT\n"
        values, problems = MODULE.Drill.matching_kv(output, {
            "api_active": "active",
            "refused_rc": lambda value: value != "0",
            "current": lambda value: value.startswith("0.1."),
            "missing_key": "x"})
        self.assertEqual(values["api_active"], "active")
        self.assertEqual(len(problems), 1)
        self.assertIn("missing_key", problems[0])


class DrillTestCase(unittest.TestCase):
    """A Drill whose state and evidence stay inside a temporary directory."""

    def setUp(self):
        self.tmp = fixture_dir(self, "p603-state-")
        self.drill = MODULE.Drill()
        self.drill.state = self.tmp / "state"
        self.drill.artifact_dir = self.tmp / "state" / "artifacts"
        evidence = mock.patch.object(MODULE, "EVIDENCE_PATH", self.tmp / "evidence.json")
        evidence.start()
        self.addCleanup(evidence.stop)


class DrillBookkeepingTests(DrillTestCase):
    def test_step_and_check_bookkeeping(self):
        started = self.drill.step("verify-v1", "matrix")
        self.assertEqual(self.drill.current_step, ("verify-v1", "matrix"))
        self.drill.finish_step("verify-v1", "matrix", started, {"tables": "30"})
        self.assertIsNone(self.drill.current_step)
        self.assertGreaterEqual(self.drill.steps[0]["seconds"], 0)
        self.drill.check("verify-v1", {"tables": "30"})
        self.assertEqual(self.drill.checks[0], {"id": "verify-v1", "result": "passed",
                                                "detail": {"tables": "30"}})

    def test_a_failed_check_is_recorded_before_it_raises(self):
        with self.assertRaises(MODULE.StepFailed) as caught:
            self.drill.check("verify-v1", {"tables": "0"},
                             ["tables: expected '30', got '0'"])
        self.assertIn("tables: expected", str(caught.exception))
        self.assertEqual(self.drill.checks[0]["result"], "failed")
        self.assertEqual(self.drill.checks[0]["problems"],
                         ["tables: expected '30', got '0'"])

    def test_the_temporary_provision_password_is_registered_in_the_leak_guard(self):
        self.assertEqual(self.drill.secrets["temporaryAccountPw"],
                         MODULE.TEMPORARY_ACCOUNT_PW)


class HostAndVmRunnerTests(DrillTestCase):
    def test_host_strips_foreign_knobs_and_pins_java(self):
        root = self.tmp / "root"
        (root / ".tools/java21/bin").mkdir(parents=True)
        captured = {}

        def fake_run(argv, **keywords):
            captured["env"] = keywords["env"]
            return subprocess.CompletedProcess(argv, 0)

        with mock.patch.object(MODULE, "ROOT", root), \
                mock.patch.dict(os.environ, {
                    "DOCKER_HOST": "unix:///wrong.sock", "DOCKER_CONTEXT": "desktop-linux",
                    "MYSQL_PWD": "shared-secret",
                    "APPHUB_DB_URL": "jdbc:mysql://127.0.0.1:3306/apphub"}), \
                mock.patch.object(MODULE.subprocess, "run", fake_run):
            rc, _ = self.drill.host(["true"], "unit-host")
        self.assertEqual(rc, 0)
        self.assertNotIn("DOCKER_HOST", captured["env"])
        self.assertNotIn("DOCKER_CONTEXT", captured["env"])
        self.assertNotIn("MYSQL_PWD", captured["env"])
        self.assertNotIn("APPHUB_DB_URL", captured["env"])
        self.assertEqual(captured["env"]["JAVA_HOME"], str(root / ".tools/java21"))
        self.assertTrue(captured["env"]["PATH"].startswith(
            str(root / ".tools/java21/bin") + os.pathsep))

    def test_vm_script_streams_the_script_over_ssh_and_keeps_the_log(self):
        captured = {}

        def fake_run(argv, stdin=None, stdout=None, stderr=None, timeout=None):
            captured["argv"] = argv
            captured["script"] = stdin.read().decode()
            stdout.write(b"api_active=active\n")
            return subprocess.CompletedProcess(argv, 0)

        with mock.patch.object(MODULE.subprocess, "run", fake_run):
            rc, output = self.drill.vm_script("echo hi\n", "unit-script", as_root=True)
        self.assertEqual(rc, 0)
        self.assertEqual(captured["argv"],
                         ["colima", "ssh", "--profile", MODULE.PROFILE, "--",
                          "sudo", "bash", "-s"])
        self.assertTrue(captured["script"].startswith("set -eu\n"))
        self.assertIn("unset http_proxy", captured["script"])
        self.assertIn("echo hi", captured["script"])
        self.assertIn("api_active=active", output)
        self.assertTrue((self.drill.state / "scripts" / "unit-script.sh").is_file())

    def test_vm_script_without_root_skips_sudo(self):
        captured = {}

        def fake_run(argv, **keywords):
            captured["argv"] = argv
            return subprocess.CompletedProcess(argv, 0)

        with mock.patch.object(MODULE.subprocess, "run", fake_run):
            self.drill.vm_script("echo hi\n", "unit-nonroot", as_root=False)
        self.assertEqual(captured["argv"],
                         ["colima", "ssh", "--profile", MODULE.PROFILE, "--", "bash", "-s"])

    def test_vm_required_reports_the_tail_of_the_failure(self):
        self.drill.vm_script = lambda *arguments, **keywords: (7, "line a\nline b\nlast line\n")
        with self.assertRaises(MODULE.StepFailed) as caught:
            self.drill.vm_required("echo hi\n", "unit-fail")
        message = str(caught.exception)
        self.assertIn("unit-fail exited 7", message)
        self.assertIn("last line", message)


class EvidenceTests(DrillTestCase):
    def test_render_marks_a_failed_run_and_names_the_guest_cleanup(self):
        self.drill.environment = {"os": "Ubuntu 24.04.4 LTS"}
        document = self.drill.render("failed", "verify-v1: boom")
        self.assertEqual(document["status"], "failed")
        self.assertEqual(document["failure"], "verify-v1: boom")
        self.assertIn("cleanup", document["guestStateAfterRun"])
        self.assertEqual(document["versionChain"],
                         {"installed": MODULE.BASE_VERSION,
                          "upgraded": MODULE.UPGRADE_VERSION,
                          "failurePath": MODULE.FAILURE_VERSION})
        not_covered = " ".join(document["notCovered"])
        self.assertIn("port 3000", not_covered)
        self.assertIn("port 3306", not_covered)
        self.assertNotIn("127.0.0.1:3000", json.dumps(document))
        digest = document["tools"]["tools/linux-install-drill.py"]
        self.assertEqual(digest, "sha256:" + MODULE.sha256_file(TOOL))

    def test_render_of_a_passed_run_keeps_the_cleaned_state(self):
        self.drill.guest_state = "cleaned"
        document = self.drill.render("passed", None)
        self.assertEqual(document["guestStateAfterRun"], "cleaned")
        self.assertIsNone(document["failure"])

    def test_write_evidence_refuses_a_credential_leak(self):
        leaked = {"note": f"value {MODULE.TEMPORARY_ACCOUNT_PW}"}
        with mock.patch.object(self.drill, "render", return_value=leaked):
            with self.assertRaises(SystemExit) as caught:
                self.drill.write_evidence("passed", None)
        self.assertIn("leaked", str(caught.exception))

    def test_write_evidence_refuses_secret_shaped_material(self):
        shaped = {"note": "hex " + "c" * 64}
        with mock.patch.object(self.drill, "render", return_value=shaped):
            with self.assertRaises(SystemExit) as caught:
                self.drill.write_evidence("passed", None)
        self.assertIn("secret-shaped", str(caught.exception))

    def test_write_evidence_refuses_banned_endpoints(self):
        for banned in MODULE.BANNED_HOSTS:
            with mock.patch.object(self.drill, "render", return_value={"note": banned}):
                with self.assertRaises(SystemExit) as caught:
                    self.drill.write_evidence("passed", None)
            self.assertIn("banned endpoint", str(caught.exception))

    def test_write_evidence_writes_a_clean_document(self):
        document = {"id": "linux-install-upgrade-drill", "status": "passed",
                    "digest": "sha256:" + "d" * 64}
        with mock.patch.object(self.drill, "render", return_value=document):
            self.drill.write_evidence("passed", None)
        written = json.loads(MODULE.EVIDENCE_PATH.read_text())
        self.assertEqual(written["status"], "passed")
        self.assertEqual(written["digest"], "sha256:" + "d" * 64)


class RunSequenceTests(DrillTestCase):
    """The 20-step order is an intentional contract; keep it in lockstep with run()."""

    STEP_ATTRIBUTES = (
        ("host-preflight", "preflight"),
        ("reset-vm", "reset_vm"),
        ("build-v1-release", "build_v1"),
        ("derive-upgrade-releases", "derive_v2_v3"),
        ("transfer-to-vm", "transfer_all"),
        ("defect-repro-and-refusal", "defect_and_refusal"),
        ("bootstrap-database", "bootstrap_db"),
        ("migrate-v1-schema", "migrate_v1"),
        ("apply-per-table-grants", "grants_only"),
        ("install-v1", "install_v1"),
        ("configure-v1", "configure_v1"),
        ("start-v1-health-gate", "start_v1"),
        ("verify-v1", "verify_v1"),
        ("upgrade-v1-to-v2", "upgrade_v2"),
        ("failure-same-version", "failure_same_version"),
        ("failure-preflight-tamper", "failure_preflight_tamper"),
        ("failure-drift-refused", "failure_drift"),
        ("failure-health-gate", "failure_health_gate"),
        ("recover-and-final-verify", "recover_and_final_verify"),
        ("cleanup-vm", "cleanup_vm"),
    )

    def passing_step(self, calls, identifier):
        def run_step():
            calls.append(identifier)
            if identifier == "cleanup-vm":
                self.drill.guest_state = "cleaned"
        return run_step

    def install_all_steps(self, calls):
        for identifier, attribute in self.STEP_ATTRIBUTES:
            setattr(self.drill, attribute, self.passing_step(calls, identifier))

    def test_run_walks_the_documented_sequence_and_records_passed(self):
        calls = []
        self.install_all_steps(calls)
        self.assertEqual(self.drill.run(), 0)
        self.assertEqual(calls, [identifier for identifier, _ in self.STEP_ATTRIBUTES])
        document = json.loads(MODULE.EVIDENCE_PATH.read_text())
        self.assertEqual(document["status"], "passed")
        self.assertIsNone(document["failure"])
        self.assertEqual(document["guestStateAfterRun"], "cleaned")

    def test_a_failed_step_stops_the_sequence_and_is_recorded_as_failure(self):
        calls = []
        self.install_all_steps(calls)

        def boom():
            calls.append("verify-v1")
            raise MODULE.StepFailed("verify-v1: tables: expected '30', got '0'")
        self.drill.verify_v1 = boom
        self.drill.collect_diagnostics = lambda: calls.append("diagnostics")
        with self.assertRaises(SystemExit) as caught:
            self.drill.run()
        self.assertIn("linux install/upgrade drill failed", str(caught.exception))
        self.assertIn("tables: expected", str(caught.exception))
        self.assertNotIn("upgrade-v1-to-v2", calls)
        self.assertEqual(calls[-1], "diagnostics")
        document = json.loads(MODULE.EVIDENCE_PATH.read_text())
        self.assertEqual(document["status"], "failed")
        self.assertIn("tables: expected", document["failure"])
        self.assertIn("cleanup", document["guestStateAfterRun"])


if __name__ == "__main__":
    unittest.main()
