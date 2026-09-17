"""Tests for tools/trial-observation.py (P7-02).

Run: python3 -B tools/test_trial_observation.py

Nothing here needs Docker, MySQL or the network beyond a loopback stub server: the pure
helpers, the credential-file discipline, the provisioning renderer, the counter parsing,
the backup-age reading and the stub upstream protocol are exercised directly. Every case
proves a refusal (SystemExit / FileExistsError) or a verifiable artifact inside a temporary
directory; the real end-to-end rehearsal stays with `trial-observation.py run`.
"""

import hashlib
import http.server
import importlib.util
import inspect
import json
import os
import re
import socket
import stat
import subprocess
import sys
import tempfile
import threading
import unittest
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path
from unittest import mock

sys.dont_write_bytecode = True

TOOLS = Path(__file__).resolve().parent
TOOL = TOOLS / "trial-observation.py"


def load_module():
    spec = importlib.util.spec_from_file_location("trial_observation", TOOL)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


MODULE = load_module()


class CredentialTests(unittest.TestCase):
    def test_generated_credentials_cover_every_key_and_do_not_repeat(self):
        first = MODULE.generate_creds()
        second = MODULE.generate_creds()
        self.assertEqual(set(first), set(MODULE.CRED_KEYS))
        self.assertTrue(all(value for value in first.values()))
        self.assertNotEqual(first["MYSQL_ROOT_PASSWORD"], second["MYSQL_ROOT_PASSWORD"])
        self.assertGreaterEqual(len(first["MYSQL_ROOT_PASSWORD"]), 32)

    def test_creds_file_is_0600_and_never_overwritten(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "creds.env"
            MODULE.write_creds(path, MODULE.generate_creds())
            self.assertEqual(stat.S_IMODE(os.stat(path).st_mode), 0o600)
            with self.assertRaises(FileExistsError):
                MODULE.write_creds(path, MODULE.generate_creds())

    def test_round_trip_and_missing_key_refusal(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "creds.env"
            creds = MODULE.generate_creds()
            MODULE.write_creds(path, creds)
            self.assertEqual(MODULE.read_creds(path), creds)
            path.write_text("\n".join(f"{key}=value" for key in MODULE.CRED_KEYS[:-1]) + "\n")
            with self.assertRaises(SystemExit):
                MODULE.read_creds(path)

    def test_credential_scan_finds_values_and_tolerates_empty_creds(self):
        creds = MODULE.generate_creds()
        self.assertEqual(MODULE.credential_leaks(creds, "clean text"), [])
        self.assertEqual(MODULE.credential_leaks(creds, f"leak {creds['TRIAL_SECRET_VALUE']}"),
                         ["TRIAL_SECRET_VALUE"])
        self.assertEqual(MODULE.credential_leaks({}, "anything at all"), [])


class ProvisioningTests(unittest.TestCase):
    def setUp(self):
        self.creds = {key: f"secret-{key}" for key in MODULE.CRED_KEYS}
        self.template = MODULE.GRANTS_TEMPLATE.read_text()

    def test_full_scope_renders_accounts_and_the_production_schema_grants(self):
        sql = MODULE.render_accounts_sql(self.creds, self.template, "apphub", scope="full")
        self.assertIn("CREATE DATABASE IF NOT EXISTS apphub", sql)
        self.assertIn("CREATE USER 'apphub_api'@'%'", sql)
        self.assertIn(f"IDENTIFIED BY '{self.creds['APPHUB_DB_PASSWORD']}'", sql)
        self.assertNotIn("__DB_CLIENT_HOST__", sql)
        self.assertIn("ON apphub.", sql)

    def test_bootstrap_scope_keeps_only_the_schema_level_migrate_grant(self):
        sql = MODULE.render_accounts_sql(self.creds, self.template, "apphub", scope="bootstrap")
        grants = [line for line in sql.splitlines() if line.startswith("GRANT")]
        self.assertEqual(len(grants), 1)
        self.assertIn("apphub_migrate", grants[0])
        self.assertIn("ON apphub.*", grants[0])

    def test_schema_mismatch_with_the_template_is_refused(self):
        with self.assertRaises(SystemExit):
            MODULE.render_accounts_sql(self.creds, self.template, "other_schema")

    def test_template_without_the_schema_grant_is_refused(self):
        with self.assertRaises(SystemExit):
            MODULE.render_accounts_sql(self.creds, "GRANT SELECT ON elsewhere.* TO 'x'@'%';\n",
                                       "apphub")

    def test_unknown_scope_is_refused(self):
        with self.assertRaises(SystemExit):
            MODULE.render_accounts_sql(self.creds, self.template, "apphub", scope="sideways")


class MetricsParsingTests(unittest.TestCase):
    def test_counters_are_summed_per_status_class_and_other_series_ignored(self):
        text = "\n".join([
            "# HELP http_server_requests_seconds_count total",
            'http_server_requests_seconds_count{status="200",uri="/api/v1/projects",} 4.0',
            'http_server_requests_seconds_count{status="204",uri="/x",} 1.0',
            'http_server_requests_seconds_count{status="503",uri="/api/v1/ai/explanations",} 2.0',
            'http_server_requests_seconds_count{uri="/missing-status",} 9.0',
            'http_server_requests_seconds_sum{status="200",} 3.5',
            'http_server_requests_seconds_max{status="200",} 0.5',
            'jvm_memory_used_bytes{area="heap",} 1.0',
        ])
        totals = MODULE.parse_prometheus_counters(text)
        self.assertEqual(totals["2xx"], 5.0)
        self.assertEqual(totals["5xx"], 2.0)
        self.assertEqual(len(totals), 2)

    def test_absent_status_class_is_not_fabricated(self):
        totals = MODULE.parse_prometheus_counters(
            'http_server_requests_seconds_count{status="200",} 3.0\n')
        self.assertEqual(totals, {"2xx": 3.0})
        self.assertNotIn("5xx", totals)

    def test_empty_scrape_yields_no_counters(self):
        self.assertEqual(MODULE.parse_prometheus_counters(""), {})


class TimeTests(unittest.TestCase):
    def test_utc_now_shape_and_round_trip(self):
        stamp = MODULE.utc_now()
        self.assertRegex(stamp, r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$")
        self.assertEqual(MODULE.parse_utc(stamp).tzinfo, timezone.utc)

    def test_seconds_between_is_clamped_and_parses_the_drill_format(self):
        self.assertEqual(MODULE.seconds_between("2026-01-01T00:00:00Z", "2026-01-01T00:01:00Z"), 60)
        self.assertEqual(MODULE.seconds_between("2026-01-01T00:01:00Z", "2026-01-01T00:00:00Z"), 0)

    def test_unparseable_timestamp_raises(self):
        with self.assertRaises(ValueError):
            MODULE.parse_utc("2026-01-01 00:00:00")


class DigestTests(unittest.TestCase):
    def test_sha256_matches_hashlib(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "blob.bin"
            payload = b"apphub-p702" * 1024
            path.write_bytes(payload)
            self.assertEqual(MODULE.sha256_file(path), hashlib.sha256(payload).hexdigest())


class PortTests(unittest.TestCase):
    def test_bound_port_reads_in_use_and_free_again_after_close(self):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
            listener.bind(("127.0.0.1", 0))
            listener.listen(1)
            port = listener.getsockname()[1]
            self.assertFalse(MODULE.port_is_free(port))
        self.assertTrue(MODULE.port_is_free(port))


class TrialStateTests(unittest.TestCase):
    def trial_for(self, state_dir):
        with mock.patch.dict(os.environ, {"APPHUB_P702_STATE_DIR": state_dir}, clear=False):
            return MODULE.Trial()

    def test_state_directories_are_prepared(self):
        with tempfile.TemporaryDirectory() as tmp:
            trial = self.trial_for(tmp)
            for directory in (trial.state, trial.shared, trial.workspace, trial.steps, trial.shots,
                              trial.backup_dir):
                self.assertTrue(directory.is_dir(), str(directory))

    def test_backup_age_is_none_before_any_backup_and_counts_after_one(self):
        with tempfile.TemporaryDirectory() as tmp:
            trial = self.trial_for(tmp)
            self.assertIsNone(trial.backup_age_seconds())
            set_dir = trial.backup_dir / "20260101T000000Z"
            set_dir.mkdir()
            finished = (datetime.now(timezone.utc) - timedelta(seconds=120)).strftime(
                "%Y-%m-%dT%H:%M:%SZ")
            (set_dir / "manifest.json").write_text(
                json.dumps({"consistencyPoint": {"dumpFinishedUtc": finished}}))
            age = trial.backup_age_seconds()
            self.assertTrue(118 <= age <= 125, f"backup age {age}")

    def test_manifest_without_consistency_point_reads_as_absent(self):
        with tempfile.TemporaryDirectory() as tmp:
            trial = self.trial_for(tmp)
            set_dir = trial.backup_dir / "20260101T000001Z"
            set_dir.mkdir()
            (set_dir / "manifest.json").write_text(json.dumps({"stamp": "incomplete"}))
            self.assertIsNone(trial.backup_age_seconds())


class JarResolutionTests(unittest.TestCase):
    """Solo phases (drill after a separate up) must recover the jar paths from up.json: an empty
    assignment once started 'java -jar None' and burned the full API timeout on a dead process."""

    def planted_state(self, tmp, up_payload):
        state = Path(tmp) / "state"
        (state / "steps").mkdir(parents=True)
        (state / "steps" / "up.json").write_text(json.dumps(up_payload))
        with mock.patch.dict(os.environ, {"APPHUB_P702_STATE_DIR": str(state)}, clear=False):
            return MODULE.Trial()

    def test_resolve_jars_restores_the_recorded_names_for_solo_phases(self):
        with tempfile.TemporaryDirectory() as tmp:
            trial = self.planted_state(tmp, {"apiJar": "apphub-api-9.9.9.jar",
                                             "runnerJar": "apphub-runner-9.9.9.jar"})
            fake_root = Path(tmp) / "root"
            for module_dir, name in (("apphub-api", "apphub-api-9.9.9.jar"),
                                     ("apphub-runner", "apphub-runner-9.9.9.jar")):
                target = fake_root / "backend" / module_dir / "target"
                target.mkdir(parents=True)
                (target / name).write_text("")
            with mock.patch.object(MODULE, "ROOT", fake_root):
                trial.resolve_jars()
            self.assertEqual(trial.api_jar,
                             fake_root / "backend/apphub-api/target/apphub-api-9.9.9.jar")
            self.assertEqual(trial.runner_jar,
                             fake_root / "backend/apphub-runner/target/apphub-runner-9.9.9.jar")

    def test_resolve_jars_refuses_a_jar_missing_from_the_target_directory(self):
        with tempfile.TemporaryDirectory() as tmp:
            trial = self.planted_state(tmp, {"apiJar": "apphub-api-gone.jar",
                                             "runnerJar": "apphub-runner-gone.jar"})
            with mock.patch.object(MODULE, "ROOT", Path(tmp) / "root"):
                with self.assertRaises(SystemExit) as caught:
                    trial.resolve_jars()
            self.assertIn("missing", str(caught.exception))

    def test_resolve_jars_short_circuits_when_the_build_already_assigned_them(self):
        with tempfile.TemporaryDirectory() as tmp:
            trial = self.planted_state(tmp, {})
            trial.api_jar = Path("/assigned/api.jar")
            trial.runner_jar = Path("/assigned/runner.jar")
            trial.resolve_jars()
            self.assertEqual(trial.api_jar, Path("/assigned/api.jar"))


class DownResetTests(unittest.TestCase):
    """down() is the one reset point between rehearsals: the fresh database of the next up must
    not meet leftover release artifacts on disk (that read as ARTIFACT_EXISTS on redeploy)."""

    def test_down_resets_the_runtime_tree_but_keeps_the_records(self):
        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch.dict(os.environ, {"APPHUB_P702_STATE_DIR": tmp}, clear=False):
                trial = MODULE.Trial()
            (trial.workspace / "trial-service" / "cache").mkdir(parents=True)
            (trial.workspace / "trial-service" / "cache" / "item.txt").write_text("x")
            (trial.shared / "artifacts").mkdir(parents=True)
            trial.backup_dir.mkdir(parents=True, exist_ok=True)
            (trial.backup_dir / "stamp").mkdir()
            (trial.steps / "up.json").write_text("{}")
            (trial.state / "creds.env").write_text("X=1")
            with mock.patch.object(MODULE.Trial, "stop_stub", lambda self: None), \
                    mock.patch.object(MODULE.Trial, "stop_process", lambda self, name: None), \
                    mock.patch.object(MODULE.Trial, "docker", lambda self, *a, **k: None):
                trial.down()
            self.assertFalse(trial.workspace.exists())
            self.assertFalse(trial.shared.exists())
            self.assertFalse(trial.backup_dir.exists())
            self.assertTrue((trial.steps / "up.json").is_file())
            self.assertTrue((trial.state / "creds.env").is_file())


class StubUpstreamTests(unittest.TestCase):
    def test_stub_answers_one_candidate_and_logs_the_call(self):
        with tempfile.TemporaryDirectory() as tmp:
            calls = Path(tmp) / "calls.jsonl"
            MODULE.StubAiHandler.calls_path = str(calls)
            server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), MODULE.StubAiHandler)
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                port = server.server_address[1]
                request = urllib.request.Request(
                    f"http://127.0.0.1:{port}/v1beta/models/trial-stub:generateContent?key=stub",
                    data=b"{}", method="POST", headers={"Content-Type": "application/json"})
                with urllib.request.urlopen(request, timeout=5) as response:
                    payload = json.loads(response.read())
                    self.assertEqual(response.status, 200)
                text = payload["candidates"][0]["content"]["parts"][0]["text"]
                self.assertIn(MODULE.STUB_AI_REPLY, text)
                lines = [line for line in calls.read_text().splitlines() if line.strip()]
                self.assertEqual(len(lines), 1)
                entry = json.loads(lines[0])
                self.assertIn(":generateContent", entry["path"])
                self.assertIn("atUtc", entry)
            finally:
                server.shutdown()
                server.server_close()
                MODULE.StubAiHandler.calls_path = None


class ExtractTests(unittest.TestCase):
    """The launcher extraction replays the text-block rules; the first rehearsal deploy failed
    NONZERO_EXIT precisely because slicing from 'public class' to EOF kept the closing delimiter
    and the trailing brace while dropping the imports."""

    def extract(self):
        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch.dict(os.environ, {"APPHUB_P702_STATE_DIR": tmp}, clear=False):
                trial = MODULE.Trial()
            return trial.extract_health_server()

    def test_extracted_launcher_replays_the_text_block_rules(self):
        body = self.extract()
        self.assertTrue(body.startswith("import com.sun.net.httpserver.HttpServer;\n"), body[:80])
        self.assertIn("public class HealthServer {", body)
        self.assertNotIn('"""', body)
        self.assertTrue(body.rstrip().endswith("}"), body[-40:])
        self.assertIn("\n    public static void main", body)

    def test_extracted_launcher_compiles_when_the_local_toolchain_is_present(self):
        javac = MODULE.ROOT / ".tools/java21/bin/javac"
        if not javac.exists():
            self.skipTest("no local JDK 21 toolchain to compile the extraction with")
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "HealthServer.java"
            source.write_text(self.extract())
            result = subprocess.run([str(javac), str(source)], capture_output=True, text=True, cwd=tmp)
            self.assertEqual(result.returncode, 0, result.stderr)


class WebSurfaceGuardTests(unittest.TestCase):
    """The tour guards its own surface. On 2026-09-16 the vite process was killed silently by an
    external user-land process about 11 s after 'up' (no crash output, no crash report, a
    kernel-level death) and the tour failed opaquely with ERR_CONNECTION_REFUSED; the guard now
    probes for real, relaunches once and records the death instead of hiding it."""

    def trial_for(self, tmp):
        with mock.patch.dict(os.environ, {"APPHUB_P702_STATE_DIR": tmp}, clear=False):
            return MODULE.Trial()

    def test_pid_state_distinguishes_gone_zombie_and_alive(self):
        with tempfile.TemporaryDirectory() as tmp:
            trial = self.trial_for(tmp)
            self.assertEqual(trial.pid_state("web"), ("no-pid-file", None))
            (trial.state / "web.pid").write_text("424242\n")
            for reported, expected in (("", "gone"), ("Z\n", "zombie"), ("S\n", "alive")):
                with mock.patch.object(MODULE.subprocess, "run",
                                       mock.Mock(return_value=mock.Mock(stdout=reported))):
                    self.assertEqual(trial.pid_state("web"), (expected, 424242),
                                     f"ps reported {reported!r}")

    def test_web_status_combines_the_process_state_with_a_real_probe(self):
        with tempfile.TemporaryDirectory() as tmp:
            trial = self.trial_for(tmp)
            with mock.patch.object(MODULE.Trial, "pid_state", return_value=("gone", 78949)), \
                    mock.patch.object(MODULE.Trial, "probe_http", return_value=False):
                status = trial.web_status()
            self.assertEqual(status, {"url": f"http://127.0.0.1:{trial.web_port}/",
                                      "httpOk": False, "pid": 78949, "pidState": "gone"})

    def test_tour_relaunches_a_dead_surface_and_records_the_death(self):
        with tempfile.TemporaryDirectory() as tmp:
            trial = self.trial_for(tmp)
            trial.creds = {key: f"secret-{key}" for key in MODULE.CRED_KEYS}
            (trial.state / "web.log").write_text("VITE v6.4.3 ready\n(the kill left no line)\n")
            calls = []
            states = [{"url": "u", "httpOk": False, "pid": 78949, "pidState": "gone"},
                      {"url": "u", "httpOk": True, "pid": 90001, "pidState": "alive"}]

            def fake_playwright(command, **kwargs):
                calls.append("playwright")
                (trial.state / "playwright-junit.xml").write_text(
                    '<testsuite name="trial" tests="7" failures="0" errors="0" skipped="0">'
                    '<testcase name="case"/></testsuite>')
                return mock.Mock(returncode=0)

            with mock.patch.object(MODULE.Trial, "probe_http", return_value=True), \
                    mock.patch.object(MODULE.Trial, "web_status", side_effect=states), \
                    mock.patch.object(MODULE.Trial, "start_web",
                                      lambda self: calls.append("start_web")), \
                    mock.patch.object(MODULE.subprocess, "run", fake_playwright):
                record = trial.run_ui_tour()
            self.assertEqual(calls, ["start_web", "playwright"])
            self.assertEqual(record["webSurface"]["pid"], 90001)
            self.assertEqual(record["webSurface"]["relaunch"]["previousPid"], 78949)
            self.assertEqual(record["webSurface"]["relaunch"]["previousState"], "gone")
            self.assertIn("VITE", record["webSurface"]["relaunch"]["previousLogTail"])
            self.assertTrue((trial.steps / "ui-tour.json").is_file())

    def test_tour_fails_closed_when_the_api_is_not_answering(self):
        with tempfile.TemporaryDirectory() as tmp:
            trial = self.trial_for(tmp)
            with mock.patch.object(MODULE.Trial, "probe_http", return_value=False), \
                    mock.patch.object(MODULE.Trial, "web_status") as web_status:
                with self.assertRaises(SystemExit) as caught:
                    trial.run_ui_tour()
            self.assertIn("API", str(caught.exception))
            web_status.assert_not_called()


class ContractPinTests(unittest.TestCase):
    def test_cleanup_drill_runs_before_the_first_deployment(self):
        # The API refuses a cleanup plan while a managed instance is not stopped (PROJECT_BUSY),
        # and the stop endpoint is contract-planned, so the freeze only works pre-deployment.
        source = inspect.getsource(MODULE.Trial.drill)
        self.assertLess(source.index("run_cleanup_drill"), source.index("run_key_flows"))

    def test_cleanup_target_is_among_the_known_cache_directories(self):
        self.assertIn(MODULE.CLEANUP_TARGET, MODULE.CACHE_DIRS)

    def test_trial_tour_spec_carries_the_seven_cases(self):
        spec = MODULE.ROOT / "e2e-trial/trial-tour.spec.ts"
        self.assertTrue(spec.is_file(), str(spec))
        text = spec.read_text()
        markers = ("login gate", "admin login reaches the portal", "release history",
                   "terminal drawer", "untrusted-text notice", "refuses its submission",
                   "legacy entry")
        for marker in markers:
            self.assertIn(marker, text)
        self.assertIn("storageState", text)

    def test_playwright_trial_config_targets_the_trial_directory(self):
        self.assertTrue(MODULE.PLAYWRIGHT_CONFIG.is_file(), str(MODULE.PLAYWRIGHT_CONFIG))
        text = MODULE.PLAYWRIGHT_CONFIG.read_text()
        self.assertIn("'./e2e-trial'", text)
        self.assertIn("playwright-junit.xml", text)
        self.assertIn("APPHUB_E2E_BASE_URL", text)

    def test_observation_window_parameters_are_the_confirmed_ones(self):
        self.assertEqual(MODULE.OBSERVATION_MINUTES, 30)
        self.assertEqual(MODULE.SAMPLE_INTERVAL_SECONDS, 60)
        self.assertEqual(len(MODULE.TRIAL_USERNAMES), 3)
        self.assertEqual(MODULE.STUB_AI_REPLY, MODULE.STUB_AI_REPLY.strip())


if __name__ == "__main__":
    unittest.main(verbosity=2)
