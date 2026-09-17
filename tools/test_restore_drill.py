"""Tests for tools/restore-drill.py (P6-06).

Run: python3 -B tools/test_restore_drill.py

Nothing here needs Docker, MySQL or the network: the pure helpers, the credential-file
discipline, the step-store guards and the container argument shape are exercised directly.
Every case proves a refusal (SystemExit / FileExistsError) or a verifiable artifact inside a
temporary directory; the real end-to-end drill stays with `restore-drill.py run`.
"""

import base64
import importlib.util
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
TOOL = TOOLS / "restore-drill.py"


def load_module():
    spec = importlib.util.spec_from_file_location("restore_drill", TOOL)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


MODULE = load_module()


class CredentialTests(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="restore-drill-creds-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)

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


class HealthServerSourceTests(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="restore-drill-source-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)

    def test_real_helper_extracts_the_launcher_verbatim(self):
        source = MODULE.extract_health_server_source(MODULE.HEALTH_SERVER_HELPER)
        self.assertIn("public class HealthServer", source)
        self.assertIn("main(String[] args)", source)
        self.assertTrue(source.endswith("}\n"))
        lines = source.splitlines()
        self.assertEqual(min(len(line) - len(line.lstrip()) for line in lines if line.strip()), 0)
        for line in lines:
            self.assertEqual(line, line.rstrip())  # Java strips trailing whitespace on every line

    def test_missing_source_block_is_refused(self):
        helper = self.tmp / "Fake.java"
        helper.write_text('static final String SOURCE = "not a text block";\n')
        with self.assertRaises(SystemExit):
            MODULE.extract_health_server_source(helper)

    def test_source_without_the_launcher_is_refused(self):
        helper = self.tmp / "Fake.java"
        helper.write_text('private static final String SOURCE = """\n'
                          '    class SomethingElse {}\n    """;\n')
        with self.assertRaises(SystemExit):
            MODULE.extract_health_server_source(helper)


class AccountsSqlTests(unittest.TestCase):
    def setUp(self):
        self.creds = MODULE.generate_creds()

    def render(self, template=None, db_name=None, scope="full"):
        return MODULE.render_accounts_sql(self.creds, template or MODULE.GRANTS_TEMPLATE.read_text(),
                                          db_name or MODULE.DB_NAME, scope=scope)

    def test_render_matches_the_provisioning_path(self):
        sql = self.render()
        self.assertIn(f"CREATE DATABASE IF NOT EXISTS {MODULE.DB_NAME}", sql)
        self.assertIn("utf8mb4_0900_as_ci", sql)
        self.assertNotIn("__DB_CLIENT_HOST__", sql)
        for account in MODULE.DB_ACCOUNTS:
            self.assertIn(f"DROP USER IF EXISTS '{account}'@'%';", sql)
            self.assertIn(f"CREATE USER '{account}'@'%' IDENTIFIED BY ", sql)
        grants = [line for line in sql.splitlines() if line.startswith("GRANT ")]
        self.assertTrue(grants)
        for line in grants:
            self.assertIn(f"ON {MODULE.DB_NAME}.", line)
        for key in ("APPHUB_MIGRATE_DB_PASSWORD", "APPHUB_DB_PASSWORD", "APPHUB_RUNNER_DB_PASSWORD"):
            self.assertIn(self.creds[key], sql)

    def test_template_for_another_schema_is_refused(self):
        with self.assertRaises(SystemExit):
            self.render(template="GRANT SELECT ON other_schema.* TO 'apphub_api'@'__DB_CLIENT_HOST__';\n")

    def test_bootstrap_scope_carries_the_schema_level_migrate_grant_only(self):
        sql = self.render(scope="bootstrap")
        self.assertIn(f"CREATE DATABASE IF NOT EXISTS {MODULE.DB_NAME}", sql)
        for account in MODULE.DB_ACCOUNTS:
            self.assertIn(f"CREATE USER '{account}'@'%' IDENTIFIED BY ", sql)
        grants = [line for line in sql.splitlines() if line.startswith("GRANT ")]
        self.assertEqual(grants, [f"GRANT ALL PRIVILEGES ON {MODULE.DB_NAME}.* "
                                  "TO 'apphub_migrate'@'%';"])

    def test_bootstrap_without_the_migrate_grant_is_refused(self):
        template = "GRANT SELECT ON apphub.app_users TO 'apphub_api'@'__DB_CLIENT_HOST__';\n"
        with self.assertRaises(SystemExit):
            self.render(template=template, scope="bootstrap")

    def test_unknown_scope_is_refused(self):
        with self.assertRaises(SystemExit):
            self.render(scope="everything")


class RpoRtoTests(unittest.TestCase):
    MARKS = {
        "backupPointUtc": "2026-09-16T00:00:00Z", "markerWrittenUtc": "2026-09-16T00:05:00Z",
        "disasterUtc": "2026-09-16T00:15:00Z", "apiServingUtc": "2026-09-16T00:20:00Z",
        "reconciledUtc": "2026-09-16T00:25:00Z", "serviceResumedUtc": "2026-09-16T00:35:00Z",
    }

    def marks(self, **overrides):
        marks = dict(self.MARKS)
        marks.update(overrides)
        return marks

    def test_deltas_are_measured_from_the_recorded_marks(self):
        rpo = MODULE.rpo_rto(self.marks())
        self.assertEqual(rpo["backupPointUtc"], "2026-09-16T00:00:00Z")
        self.assertEqual(rpo["achievedRpoSeconds"], 300)
        self.assertEqual(rpo["writesAfterBackupLostWindowSeconds"], 900)
        self.assertEqual(rpo["rtoReadServingSeconds"], 300)
        self.assertEqual(rpo["rtoReconciledSeconds"], 600)
        self.assertEqual(rpo["rtoServiceResumedSeconds"], 1200)

    def test_out_of_order_marks_never_produce_negative_durations(self):
        rpo = MODULE.rpo_rto(self.marks(markerWrittenUtc="2026-09-15T23:00:00Z",
                                        disasterUtc="2026-09-15T23:30:00Z"))
        self.assertEqual(rpo["achievedRpoSeconds"], 0)
        self.assertEqual(rpo["writesAfterBackupLostWindowSeconds"], 0)

    def test_utc_helpers_round_trip(self):
        now = MODULE.utc_now()
        self.assertTrue(now.endswith("Z"))
        self.assertEqual(MODULE.seconds_between(now, now), 0)


class CredentialLeakScanTests(unittest.TestCase):
    def test_exact_credential_values_are_reported(self):
        creds = MODULE.generate_creds()
        text = f"the dump contains {creds['APPHUB_LOG_CURSOR_KEY']} somewhere"
        self.assertEqual(MODULE.credential_leaks(creds, text), ["APPHUB_LOG_CURSOR_KEY"])
        self.assertEqual(MODULE.credential_leaks(creds, "nothing sensitive here"), [])

    def test_blank_credential_values_never_match(self):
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


class DrillStateTests(unittest.TestCase):
    """Drill plumbing that must stay inside the state directory and out of the argv."""

    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="restore-drill-state-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        patcher = mock.patch.dict(os.environ, {"APPHUB_P606_STATE_DIR": str(self.tmp / "drill")})
        patcher.start()
        self.addCleanup(patcher.stop)
        self.drill = MODULE.Drill()
        self.drill.creds = MODULE.generate_creds()

    def fake_docker(self, stdout=""):
        calls = []

        def run(*arguments, check=True, input_text=None, env_extra=None, timeout=900):
            calls.append({"arguments": arguments, "inputText": input_text, "envExtra": env_extra or {}})
            return subprocess.CompletedProcess([], 0, stdout, "")

        run.calls = calls
        return run

    def test_evidence_path_is_the_registered_evidence_file(self):
        self.assertEqual(self.drill.evidence_path, MODULE.ROOT / "docs/evidence/P6/restore-drill.json")

    def test_step_store_round_trips_and_guards_missing_steps(self):
        with self.assertRaises(SystemExit):
            self.drill.load_step("up")
        with self.assertRaises(SystemExit):
            self.drill.require("up")
        self.drill.save_step("up", {"payload": 1})
        recorded = self.drill.load_step("up")
        self.assertEqual(recorded["payload"], 1)
        self.assertIn("stepCompletedUtc", recorded)
        self.drill.require("up")
        self.assertEqual([path.name for path in self.drill.steps_dir.glob("*.json")], ["up.json"])

    def test_environment_args_carry_names_never_values(self):
        for environment in (self.drill.api_environment(self.drill.api_port, None),
                            self.drill.runner_environment()):
            argv = self.drill._env_args(environment)
            self.assertEqual(argv, [item for name in environment for item in ("-e", name)])
            for value in environment.values():
                self.assertNotIn(value, argv)

    def test_master_key_is_opt_in_for_the_api_and_absent_for_the_runner(self):
        port = self.drill.api_port
        self.assertNotIn("APPHUB_SECRET_MASTER_KEY", self.drill.api_environment(port, None))
        self.assertEqual(self.drill.api_environment(port, "MASTER-KEY")["APPHUB_SECRET_MASTER_KEY"],
                         "MASTER-KEY")
        runner = self.drill.runner_environment()
        self.assertNotIn("APPHUB_SECRET_MASTER_KEY", runner)
        self.assertEqual(runner["APPHUB_RUNNER_IDENTITY"], MODULE.RUNNER_IDENTITY)

    def test_every_component_speaks_to_the_provisioned_schema(self):
        for url in (self.drill.api_environment(self.drill.api_port, None)["APPHUB_DB_URL"],
                    self.drill.runner_environment()["APPHUB_DB_URL"]):
            self.assertIn(f"/{MODULE.DB_NAME}?", url)

    def test_apply_accounts_runs_the_provisioning_sql_without_arg_values(self):
        docker = self.fake_docker()
        self.drill.docker = docker
        self.drill.apply_accounts()
        statements = next(call["inputText"] for call in docker.calls if call["inputText"])
        self.assertIn(f"CREATE DATABASE IF NOT EXISTS {MODULE.DB_NAME}", statements)
        for account in MODULE.DB_ACCOUNTS:
            self.assertIn(f"CREATE USER '{account}'@'%'", statements)
        for call in docker.calls:
            self.assertNotIn(self.drill.creds["MYSQL_ROOT_PASSWORD"], " ".join(call["arguments"]))

    def test_migrator_targets_the_drill_schema(self):
        docker = self.fake_docker(stdout="0\n")
        self.drill.docker = docker
        self.drill.api_jar = self.tmp / "apphub-api.jar"
        self.drill.api_jar.write_bytes(b"stub jar")
        result = self.drill.run_migrator("validate")
        self.assertEqual(result["action"], "validate")
        environment = next(call["envExtra"] for call in docker.calls
                           if call["arguments"][0] == "create")
        self.assertEqual(environment["APPHUB_MIGRATION_DB_URL"],
                         f"jdbc:mysql://{MODULE.MYSQL}:3306/{MODULE.DB_NAME}?connectionTimeZone=UTC")
        self.assertEqual(environment["APPHUB_MIGRATION_DB_USERNAME"], "apphub_migrate")

    def test_scalar_reads_select_the_drill_schema(self):
        docker = self.fake_docker(stdout="1\n")
        self.drill.docker = docker
        self.assertEqual(self.drill.sql_scalar("SELECT COUNT(*) FROM runner_instances;"), "1")
        arguments = docker.calls[0]["arguments"]
        self.assertEqual(arguments[arguments.index("-D") + 1], MODULE.DB_NAME)

    def test_create_backup_forbids_every_credential_value(self):
        captured = {}

        def fake_run_backup_tool(arguments, expect_status="passed"):
            captured["arguments"] = list(arguments)
            return {"status": "passed"}

        self.drill.run_backup_tool = fake_run_backup_tool
        self.drill.create_backup("20260916T000000Z")
        arguments = captured["arguments"]
        self.assertEqual(arguments[0], "create",
                         "run_backup_tool adds the interpreter/script prefix; create_backup must not add a second")
        self.assertNotIn(str(sys.executable), arguments)
        self.assertEqual(arguments.count("--forbid-value-env"), len(MODULE.CRED_KEYS))
        for key in MODULE.CRED_KEYS:
            self.assertIn(key, arguments)
        for kind in MODULE.STATE_KINDS:
            self.assertIn(f"--{kind}-dir", arguments)

    def test_phases_resolve_the_recorded_jars_before_any_docker_call(self):
        """Phases run as separate processes; a phase that starts the Runner must re-resolve the
        jars from the preflight record first (a bare attribute survives only inside one process)."""
        self.drill.save_step("restore", {"payload": 1})
        self.drill.save_step("reconcile", {"payload": 1})
        order = []

        def stop():
            order.append("jars_from_record")
            raise SystemExit("stop-before-docker")

        self.drill.jars_from_record = stop
        docker = self.fake_docker()
        self.drill.docker = docker
        for phase in (self.drill.reconcile, self.drill.resume):
            with self.assertRaises(SystemExit) as caught:
                phase()
            self.assertEqual(caught.exception.code, "stop-before-docker",
                             "the phase must resolve the jars before doing anything else")
        self.assertEqual(order, ["jars_from_record", "jars_from_record"])
        self.assertEqual(docker.calls, [], "no docker work may precede the jar resolution")

    def test_evidence_resolves_the_credentials_before_scanning(self):
        """evidence may also run alone; its leak scan needs the generated credential values."""
        for name in ("preflight", "up", "workload", "backup", "disaster", "restore",
                     "reconcile", "resume"):
            self.drill.save_step(name, {"payload": 1})
        calls = []

        def stop():
            calls.append("ensure_creds")
            raise SystemExit("stop-before-scan")

        self.drill.ensure_creds = stop
        with self.assertRaises(SystemExit) as caught:
            self.drill.evidence()
        self.assertEqual(caught.exception.code, "stop-before-scan",
                         "evidence must load the credentials before scanning for leaks")
        self.assertEqual(calls, ["ensure_creds"])


if __name__ == "__main__":
    unittest.main()
