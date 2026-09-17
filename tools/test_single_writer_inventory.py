"""Refusal and contract tests for tools/single-writer-inventory.py (P7-05).

Run: python3 -B tools/test_single_writer_inventory.py

Nothing here needs Docker, MySQL or the network beyond loopback stand-ins: the pure helpers
(lsof parsing, ownership judging, the fail-closed release decision and its matrix, the
watermark arithmetic, probe redaction, the loopback-port scan), the credential discipline
and both loopback stand-ins (legacy write monitor, entrance proxy) are exercised directly.
Every case proves a refusal (SystemExit / 400 / 423 / 502) or a verifiable artifact inside
a temporary directory; the real end-to-end rehearsal stays with
`single-writer-inventory.py run`.
"""

import http.server
import importlib.util
import inspect
import json
import os
import socket
import stat
import subprocess
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path
from unittest import mock

sys.dont_write_bytecode = True

TOOLS = Path(__file__).resolve().parent
TOOL = TOOLS / "single-writer-inventory.py"


def load_module():
    spec = importlib.util.spec_from_file_location("single_writer_inventory", TOOL)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


MODULE = load_module()

# The tests talk to loopback stubs only; bypass any system-wide proxy the same way the tool
# does, so a machine-level proxy configuration cannot colour the results either way.
NO_PROXY_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def start_loopback(handler):
    """One ThreadingHTTPServer on an ephemeral loopback port, torn down by the caller."""
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server


def stop_loopback(server):
    server.shutdown()
    server.server_close()


def raw_call(url, method="GET", payload=None, headers=None):
    """One HTTP call that tolerates 4xx/5xx and returns (status, headers, parsed body)."""
    data = json.dumps(payload).encode() if payload is not None else None
    request = urllib.request.Request(url, data=data, method=method, headers=headers or {})
    try:
        with NO_PROXY_OPENER.open(request, timeout=5) as response:
            status, body, answer_headers = response.status, response.read(), response.headers
    except urllib.error.HTTPError as error:
        status, body, answer_headers = error.code, error.read(), error.headers
    try:
        parsed = json.loads(body) if body else None
    except ValueError:
        parsed = body.decode(errors="replace")
    return status, answer_headers, parsed


def dead_loopback_port():
    """A port that was just released: connections to it are refused while the tests run."""
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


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
        self.assertEqual(MODULE.credential_leaks(creds, f"leak {creds['P705_USER_PASSWORD']}"),
                         ["P705_USER_PASSWORD"])
        self.assertEqual(MODULE.credential_leaks({}, "anything at all"), [])


class WatermarkTests(unittest.TestCase):
    """The zero-write judgement is only as good as the watermark: the business set is exactly
    the entity tables a user or operator action can write, and the liveness tables (sessions,
    heartbeats, audit) are recorded apart - never silently folded in or dropped."""

    def test_business_sql_covers_every_table_with_version_sums_only_where_present(self):
        sql = MODULE.build_watermark_sql()
        for table, has_version in MODULE.WATERMARK_TABLES:
            if has_version:
                self.assertIn(f"SELECT '{table}', COUNT(*), COALESCE(SUM(version), 0) FROM {table}",
                              sql)
            else:
                self.assertIn(f"SELECT '{table}', COUNT(*), 0 FROM {table}", sql)
        self.assertEqual(sql.count("SELECT"), len(MODULE.WATERMARK_TABLES))

    def test_the_post_cutover_effect_tables_are_business_tables(self):
        tables = {table for table, _ in MODULE.WATERMARK_TABLES}
        self.assertLessEqual({"tags", "project_tags", "user_favorites"}, tables)

    def test_liveness_tables_are_in_the_diagnostic_set_only(self):
        business = {table for table, _ in MODULE.WATERMARK_TABLES}
        diagnostic = {table for table, _ in MODULE.DIAGNOSTIC_TABLES}
        self.assertEqual(diagnostic, {"SPRING_SESSION", "SPRING_SESSION_ATTRIBUTES",
                                      "runner_instances", "audit_events"})
        self.assertFalse(business & diagnostic)

    def test_diagnostic_sql_reads_the_heartbeat_and_the_audit_high_water_mark(self):
        sql = MODULE.build_diagnostic_sql()
        self.assertIn("CAST(UNIX_TIMESTAMP(MAX(heartbeat_at)) * 1000000 AS SIGNED)", sql)
        self.assertIn("COALESCE(MAX(id), 0) FROM audit_events", sql)
        # The UNION ALL column type is shared by every row: one DECIMAL expression would give
        # every integer row a fractional tail (".000000", caught live in the P7-04 drill), so
        # no bare UNIX_TIMESTAMP may remain in the diagnostic set.
        self.assertNotIn("COALESCE(UNIX_TIMESTAMP(", sql)

    def test_parse_reads_three_columns_and_refuses_malformed_rows(self):
        rows = MODULE.parse_watermark_rows("projects\t3\t5\napp_users\t1\t0")
        self.assertEqual(rows["projects"], {"rows": 3, "versionSum": 5})
        self.assertEqual(rows["app_users"], {"rows": 1, "versionSum": 0})
        with self.assertRaises(SystemExit):
            MODULE.parse_watermark_rows("projects\t3")

    def test_business_delta_signs_the_movement_and_omits_identical_tables(self):
        before = {"projects": {"rows": 2, "versionSum": 3}, "tags": {"rows": 0, "versionSum": 0}}
        after = {"projects": {"rows": 3, "versionSum": 3}, "tags": {"rows": 0, "versionSum": 0}}
        self.assertEqual(MODULE.business_delta(before, after),
                         {"projects": {"rows": 1, "versionSum": 0}})
        in_place = {"projects": {"rows": 3, "versionSum": 4}}
        self.assertEqual(MODULE.business_delta({"projects": {"rows": 3, "versionSum": 3}},
                                               in_place),
                         {"projects": {"rows": 0, "versionSum": 1}})
        with self.assertRaises(SystemExit):
            MODULE.business_delta({"a": {"rows": 0, "versionSum": 0}},
                                  {"b": {"rows": 0, "versionSum": 0}})


class LsofParsingTests(unittest.TestCase):
    """lsof is the only source of process ownership in this tool; its answer feeds the release
    decision. A missing tool, a non-lookup exit status or a timeout must be None
    (unverifiable) - never an empty list, which would read as 'no listener' and then as a
    pass."""

    def track(self, returncode=0, stdout="", raises=None):
        captured = {}

        def run(command, **kwargs):
            captured["command"] = command
            if raises is not None:
                raise raises
            return subprocess.CompletedProcess(command, returncode, stdout=stdout, stderr="")

        return run, captured

    def test_parses_pid_command_pairs_and_deduplicates(self):
        run, captured = self.track(stdout="p4321\ncjava\np4321\ncjava\np77\ncssh\n")
        self.assertEqual(MODULE.lsof_listeners(8094, runner=run),
                         [{"pid": 4321, "command": "java"}, {"pid": 77, "command": "ssh"}])
        self.assertEqual(captured["command"],
                         ["lsof", "-nP", "-iTCP:8094", "-sTCP:LISTEN", "-Fpc"])

    def test_a_stray_command_line_before_any_pid_is_ignored(self):
        run, _ = self.track(stdout="cstray\np5\ncjava\n")
        self.assertEqual(MODULE.lsof_listeners(9200, runner=run), [{"pid": 5, "command": "java"}])

    def test_no_listener_is_an_empty_list_not_unverifiable(self):
        run, _ = self.track(returncode=1)
        self.assertEqual(MODULE.lsof_listeners(8094, runner=run), [])

    def test_missing_tool_and_timeouts_are_unverifiable(self):
        run, _ = self.track(raises=FileNotFoundError())
        self.assertIsNone(MODULE.lsof_listeners(8094, runner=run))
        run, _ = self.track(raises=subprocess.TimeoutExpired("lsof", 30))
        self.assertIsNone(MODULE.lsof_listeners(8094, runner=run))

    def test_any_other_exit_status_is_unverifiable(self):
        run, _ = self.track(returncode=2, stdout="p1\ncx\n")
        self.assertIsNone(MODULE.lsof_listeners(8094, runner=run))


class OwnershipTests(unittest.TestCase):
    """judge_listener_ownership is the fail-closed verdict per inventory item: an unavailable
    lookup and a port with no reported listener are both refusals, and an unexpected extra
    listener on the same port is a second writer candidate - never a pass."""

    def test_an_unavailable_lookup_stays_refused(self):
        verdict = MODULE.judge_listener_ownership(None, {7}, "the api")
        self.assertFalse(verdict["verified"])
        self.assertIn("unavailable", verdict["reason"])
        self.assertIn("refused", verdict["reason"])

    def test_no_reported_listener_is_refused(self):
        verdict = MODULE.judge_listener_ownership([], {7}, "the api")
        self.assertFalse(verdict["verified"])
        self.assertIn("no listening process", verdict["reason"])

    def test_a_foreign_listener_fails_the_item_even_next_to_the_expected_one(self):
        verdict = MODULE.judge_listener_ownership(
            [{"pid": 7, "command": "java"}, {"pid": 9, "command": "squatter"}], {7}, "the api")
        self.assertFalse(verdict["verified"])
        self.assertIn("pid 9 (squatter)", verdict["reason"])

    def test_a_wrong_pid_alone_fails_the_item(self):
        verdict = MODULE.judge_listener_ownership([{"pid": 9, "command": "java"}], {7}, "the api")
        self.assertFalse(verdict["verified"])

    def test_every_listener_belonging_to_the_expected_pids_verifies(self):
        verdict = MODULE.judge_listener_ownership(
            [{"pid": 7, "command": "java"}, {"pid": 8, "command": "java"}], {7, 8}, "the api")
        self.assertTrue(verdict["verified"])
        self.assertIn("the api", verdict["reason"])


class ReleaseDecisionTests(unittest.TestCase):
    """The P7-05 release boundary is fail-closed (无法保证则不放行): every guarantee must be an
    explicit True, a missing or non-true fact is unmet, and the recorded matrix must show
    every single removal flipping the decision to refused."""

    def verified_facts(self):
        return {key: True for key, _ in MODULE.RELEASE_REQUIREMENTS}

    def test_all_guarantees_true_allows_but_never_replaces_the_human_approval(self):
        decision = MODULE.release_decision(self.verified_facts())
        self.assertTrue(decision["allowed"])
        self.assertEqual(decision["unmet"], [])
        self.assertEqual(decision["reason"], MODULE.RELEASE_ALLOWED_REASON)
        self.assertIn("human approval", decision["reason"])

    def test_removing_any_single_guarantee_refuses_with_exactly_that_unmet(self):
        for key, label in MODULE.RELEASE_REQUIREMENTS:
            facts = self.verified_facts()
            facts[key] = False
            decision = MODULE.release_decision(facts)
            self.assertFalse(decision["allowed"], key)
            self.assertEqual(decision["unmet"], [label], key)
            self.assertEqual(decision["reason"], MODULE.RELEASE_REFUSED_REASON)

    def test_empty_and_non_true_facts_refuse(self):
        decision = MODULE.release_decision({})
        self.assertFalse(decision["allowed"])
        self.assertEqual(len(decision["unmet"]), len(MODULE.RELEASE_REQUIREMENTS))
        facts = self.verified_facts()
        facts["healthAllGreen"] = 1  # truthy is not True: an unverified fact never passes
        self.assertEqual(MODULE.release_decision(facts)["unmet"],
                         [dict(MODULE.RELEASE_REQUIREMENTS)["healthAllGreen"]])

    def test_the_refusal_reason_pins_the_gate_boundary(self):
        self.assertIn("无法保证则不放行", MODULE.RELEASE_REFUSED_REASON)
        self.assertIn("cutover.md G9", MODULE.RELEASE_REFUSED_REASON)

    def test_the_decision_matrix_removes_every_guarantee_one_at_a_time(self):
        matrix = MODULE.decision_matrix(self.verified_facts())
        self.assertEqual(len(matrix), 1 + len(MODULE.RELEASE_REQUIREMENTS))
        self.assertEqual(matrix[0]["case"], "all guarantees as verified live")
        self.assertTrue(matrix[0]["allowed"])
        for index, (key, label) in enumerate(MODULE.RELEASE_REQUIREMENTS):
            row = matrix[1 + index]
            self.assertEqual(row["case"], f"guarantee removed: {key}")
            self.assertFalse(row["allowed"])
            self.assertEqual(row["unmet"], [label])

    def test_the_retirement_note_requires_its_own_approval(self):
        self.assertIn("退役/停止旧服务另需明确批准", MODULE.RETIREMENT_NOTE)
        self.assertIn("同一时间只允许一个系统接受写入", MODULE.SINGLE_WRITER_BOUNDARY)


class ProbeRedactionTests(unittest.TestCase):
    """Probe bodies are archived into steps and the evidence; secret-named string fields must
    lose their value there (a live CSRF token in the P7-04 evidence was a blocking
    security-scan finding), while the keys and every non-secret field stay for the record."""

    def test_secret_named_fields_keep_their_key_and_lose_their_value(self):
        redacted = []
        cleaned = MODULE.redact_probe_body(
            {"headerName": "X-CSRF-TOKEN", "token": "live-value-123",
             "nested": {"password": "p", "note": "keep"},
             "items": [{"credentialId": 7, "credential": "c", "keep": True}]},
            redacted)
        self.assertEqual(cleaned["token"], "[redacted]")
        self.assertEqual(cleaned["headerName"], "X-CSRF-TOKEN")
        self.assertEqual(cleaned["nested"], {"password": "[redacted]", "note": "keep"})
        self.assertEqual(cleaned["items"][0], {"credentialId": 7, "credential": "[redacted]",
                                               "keep": True})
        self.assertEqual(redacted, ["token", "password", "credential"])

    def test_scalars_and_lists_pass_through_untouched(self):
        redacted = []
        self.assertEqual(MODULE.redact_probe_body("plain", redacted), "plain")
        self.assertEqual(MODULE.redact_probe_body([1, "two", None], redacted), [1, "two", None])
        self.assertEqual(redacted, [])


class LoopbackScanTests(unittest.TestCase):
    """The whole record is scanned for loopback ports: a connection to anything but the
    rehearsal's own stand-ins must be detectable in nested fields, so the tool's prose must
    keep the real legacy service, the development stack and the shared MySQL out of the
    colon form - otherwise the tool's own boundary notes would trip its own check."""

    def test_ports_are_found_sorted_and_deduplicated(self):
        self.assertEqual(MODULE.loopback_ports("a 127.0.0.1:8094 b 127.0.0.1:9200 c 127.0.0.1:8094"),
                         [8094, 9200])

    def test_only_loopback_ipv4_forms_are_matched(self):
        self.assertEqual(MODULE.loopback_ports("0.0.0.0:8094 and localhost:8094"), [])

    def test_the_forbidden_forms_would_be_caught(self):
        self.assertEqual(MODULE.loopback_ports("leak 127.0.0.1:3000 here"), [3000])
        self.assertEqual(MODULE.loopback_ports("shared 127.0.0.1:3306 and dev 127.0.0.1:33306"),
                         [3306, 33306])

    def test_the_tool_text_never_uses_the_forbidden_colon_form(self):
        source = TOOL.read_text()
        for forbidden in ("127.0.0.1:3000", "127.0.0.1:3306", "127.0.0.1:33306",
                          "127.0.0.1:8081", "127.0.0.1:5174"):
            self.assertNotIn(forbidden, source)


class LegacyStandInTests(unittest.TestCase):
    """The legacy stand-in is the double-write monitor: reads answer the old identity, every
    write attempt is refused 423 and recorded - and the monitor is proven live by a self-test
    before the rehearsal trusts its silence."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.attempts = Path(self.tmp.name) / "attempts.jsonl"
        MODULE.LegacyStandInHandler.state = {"getRequests": 0, "writeAttempts": 0,
                                             "startedAtUtc": MODULE.utc_now()}
        MODULE.LegacyStandInHandler.attempts_path = str(self.attempts)
        self.addCleanup(setattr, MODULE.LegacyStandInHandler, "attempts_path", None)
        self.server = start_loopback(MODULE.LegacyStandInHandler)
        self.addCleanup(stop_loopback, self.server)
        self.base = f"http://127.0.0.1:{self.server.server_address[1]}"

    def test_reads_answer_the_legacy_identity_and_control_state_counts_them(self):
        status, _, body = raw_call(self.base + "/api/projects")
        self.assertEqual(status, 200)
        self.assertEqual(body["system"], "legacy-stand-in")
        self.assertIn("not the real legacy service", body["note"])
        status, _, state = raw_call(self.base + MODULE.LEGACY_CONTROL_PATH)
        self.assertEqual(status, 200)
        self.assertEqual(state["getRequests"], 1)
        self.assertEqual(state["writeAttempts"], 0)

    def test_every_write_verb_is_refused_423_and_recorded(self):
        for method in ("POST", "PUT", "PATCH", "DELETE"):
            status, _, body = raw_call(self.base + "/api/projects", method=method, payload={"x": 1})
            self.assertEqual(status, 423, method)
            self.assertEqual(body["code"], "WRITE_FACE_FROZEN", method)
        status, _, state = raw_call(self.base + MODULE.LEGACY_CONTROL_PATH)
        self.assertEqual(state["writeAttempts"], 4)
        entries = [json.loads(line) for line in self.attempts.read_text().splitlines()
                   if line.strip()]
        self.assertEqual([entry["method"] for entry in entries],
                         ["POST", "PUT", "PATCH", "DELETE"])
        self.assertTrue(all(entry["atUtc"] for entry in entries))

    def test_the_monitor_self_test_reads_exactly_one_attempt_delta(self):
        _, _, before = raw_call(self.base + MODULE.LEGACY_CONTROL_PATH)
        status, _, body = raw_call(self.base + MODULE.MONITOR_SELF_TEST_PATH, method="POST",
                                   payload={"probe": True})
        _, _, after = raw_call(self.base + MODULE.LEGACY_CONTROL_PATH)
        self.assertEqual(status, 423)
        self.assertEqual(body["code"], "WRITE_FACE_FROZEN")
        self.assertEqual(after["writeAttempts"], before["writeAttempts"] + 1)


class NewStackStub(http.server.BaseHTTPRequestHandler):
    """Minimal stand-in for the new stack in the proxy tests."""

    def _answer(self, status, payload):
        data = json.dumps(payload).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):  # noqa: N802 - http.server API
        if self.path == "/api/v1/auth/csrf":
            self._answer(200, {"headerName": "X-CSRF-TOKEN", "token": "unit-test-token"})
            return
        self._answer(200, {"system": "new-stack-stub", "path": self.path})

    def do_POST(self):  # noqa: N802 - http.server API
        self._answer(202, {"system": "new-stack-stub", "path": self.path})

    def do_PUT(self):  # noqa: N802 - http.server API
        self._answer(202, {"system": "new-stack-stub", "path": self.path})

    def do_PATCH(self):  # noqa: N802 - http.server API
        self._answer(202, {"system": "new-stack-stub", "path": self.path})

    def do_DELETE(self):  # noqa: N802 - http.server API
        self._answer(202, {"system": "new-stack-stub", "path": self.path})

    def log_message(self, *args):
        pass


class EntranceProxyTests(unittest.TestCase):
    """The entrance stand-in proxy is the cutover mechanism under rehearsal: one authorized
    control call moves the upstream, every answer names the serving side, and a dead upstream
    answers 502 while still naming it - the signal that tells which side would be serving
    after a fault."""

    def setUp(self):
        MODULE.LegacyStandInHandler.state = {"getRequests": 0, "writeAttempts": 0,
                                             "startedAtUtc": MODULE.utc_now()}
        MODULE.LegacyStandInHandler.attempts_path = None
        self.legacy = start_loopback(MODULE.LegacyStandInHandler)
        self.addCleanup(stop_loopback, self.legacy)
        self.new = start_loopback(NewStackStub)
        self.addCleanup(stop_loopback, self.new)
        MODULE.EntranceHandler.upstreams = {
            "legacy": f"http://127.0.0.1:{self.legacy.server_address[1]}",
            "new": f"http://127.0.0.1:{self.new.server_address[1]}",
        }
        MODULE.EntranceHandler.state = {"upstream": MODULE.UPSTREAM_LEGACY, "switches": [],
                                        "requests": {MODULE.UPSTREAM_LEGACY: 0,
                                                     MODULE.UPSTREAM_NEW: 0}}
        self.entrance = start_loopback(MODULE.EntranceHandler)
        self.addCleanup(stop_loopback, self.entrance)
        self.base = f"http://127.0.0.1:{self.entrance.server_address[1]}"

    def switch(self, target, reason="unit test"):
        return raw_call(self.base + MODULE.ENTRANCE_SWITCH_PATH, method="POST",
                        payload={"upstream": target, "reason": reason})

    def test_the_switch_records_the_leg_and_rejects_an_unknown_upstream(self):
        status, _, state = self.switch(MODULE.UPSTREAM_NEW, "unit switch")
        self.assertEqual(status, 200)
        self.assertEqual(state["upstream"], MODULE.UPSTREAM_NEW)
        leg = state["switches"][-1]
        self.assertEqual((leg["from"], leg["to"], leg["reason"]),
                         (MODULE.UPSTREAM_LEGACY, MODULE.UPSTREAM_NEW, "unit switch"))
        status, _, body = self.switch("sideways")
        self.assertEqual(status, 400)
        self.assertEqual(body["code"], "UNKNOWN_UPSTREAM")
        _, _, state = raw_call(self.base + MODULE.ENTRANCE_CONTROL_PATH)
        self.assertEqual(state["upstream"], MODULE.UPSTREAM_NEW)
        self.assertEqual(len(state["switches"]), 1)

    def test_the_proxy_serves_the_named_upstream_and_stamps_it(self):
        self.switch(MODULE.UPSTREAM_NEW)
        status, headers, body = raw_call(self.base + "/api/v1/projects")
        self.assertEqual(status, 200)
        self.assertEqual(headers.get(MODULE.ENTRANCE_HEADER), MODULE.UPSTREAM_NEW)
        self.assertEqual(body["system"], "new-stack-stub")
        self.switch(MODULE.UPSTREAM_LEGACY)
        status, headers, body = raw_call(self.base + "/")
        self.assertEqual(status, 200)
        self.assertEqual(headers.get(MODULE.ENTRANCE_HEADER), MODULE.UPSTREAM_LEGACY)
        self.assertEqual(body["system"], "legacy-stand-in")

    def test_write_verbs_are_proxied_to_the_current_upstream(self):
        self.switch(MODULE.UPSTREAM_NEW)
        status, headers, body = raw_call(self.base + "/api/v1/projects/1/tags",
                                         method="PUT", payload={"tags": ["x"]})
        self.assertEqual(status, 202)
        self.assertEqual(headers.get(MODULE.ENTRANCE_HEADER), MODULE.UPSTREAM_NEW)
        self.assertEqual(body["system"], "new-stack-stub")

    def test_a_dead_upstream_answers_502_and_still_names_itself(self):
        MODULE.EntranceHandler.upstreams[MODULE.UPSTREAM_NEW] = (
            f"http://127.0.0.1:{dead_loopback_port()}")
        self.switch(MODULE.UPSTREAM_NEW, "fault rehearsal")
        status, headers, body = raw_call(self.base + "/api/v1/auth/csrf")
        self.assertEqual(status, 502)
        self.assertEqual(headers.get(MODULE.ENTRANCE_HEADER), MODULE.UPSTREAM_NEW)
        self.assertEqual(body["code"], "ENTRANCE_UPSTREAM_UNAVAILABLE")
        self.assertEqual(body["upstream"], MODULE.UPSTREAM_NEW)
        _, _, state = raw_call(self.base + MODULE.ENTRANCE_CONTROL_PATH)
        self.assertEqual(state["upstream"], MODULE.UPSTREAM_NEW)


class DrillProbeTests(unittest.TestCase):
    """The drill-level probes against the stand-ins: the archived entrance probe redacts
    secret-named fields, the legacy write probe is the isolation self-test the rehearsal
    records, and the monitor self-test stores its step only when the monitor proved live."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        MODULE.LegacyStandInHandler.state = {"getRequests": 0, "writeAttempts": 0,
                                             "startedAtUtc": MODULE.utc_now()}
        MODULE.LegacyStandInHandler.attempts_path = None
        self.legacy = start_loopback(MODULE.LegacyStandInHandler)
        self.addCleanup(stop_loopback, self.legacy)
        self.new = start_loopback(NewStackStub)
        self.addCleanup(stop_loopback, self.new)
        MODULE.EntranceHandler.upstreams = {
            "legacy": f"http://127.0.0.1:{self.legacy.server_address[1]}",
            "new": f"http://127.0.0.1:{self.new.server_address[1]}",
        }
        MODULE.EntranceHandler.state = {"upstream": MODULE.UPSTREAM_LEGACY, "switches": [],
                                        "requests": {MODULE.UPSTREAM_LEGACY: 0,
                                                     MODULE.UPSTREAM_NEW: 0}}
        self.entrance = start_loopback(MODULE.EntranceHandler)
        self.addCleanup(stop_loopback, self.entrance)
        with mock.patch.dict(os.environ, {"APPHUB_P705_STATE_DIR": self.tmp.name},
                             clear=False):
            self.drill = MODULE.SingleWriterInventory()
        self.drill.entrance_port = self.entrance.server_address[1]
        self.drill.legacy_port = self.legacy.server_address[1]

    def test_probe_entrance_redacts_secret_named_fields(self):
        raw_call(f"http://127.0.0.1:{self.entrance.server_address[1]}"
                 f"{MODULE.ENTRANCE_SWITCH_PATH}",
                 method="POST", payload={"upstream": MODULE.UPSTREAM_NEW, "reason": "unit"})
        probe = self.drill.probe_entrance("/api/v1/auth/csrf")
        self.assertEqual(probe["status"], 200)
        self.assertEqual(probe["upstream"], MODULE.UPSTREAM_NEW)
        self.assertEqual(probe["body"]["token"], "[redacted]")
        self.assertEqual(probe["body"]["headerName"], "X-CSRF-TOKEN")
        self.assertEqual(probe["redactedFields"], ["token"])

    def test_raw_probe_to_a_dead_port_is_an_unverifiable_answer(self):
        probe = self.drill.raw_probe(f"http://127.0.0.1:{dead_loopback_port()}/x")
        self.assertIsNone(probe["status"])
        self.assertIsNone(probe["upstream"])
        self.assertEqual(probe["redactedFields"], [])
        self.assertIsInstance(probe["body"], str)

    def test_probe_legacy_write_is_refused_423_with_the_frozen_code(self):
        probe = self.drill.probe_legacy_write("DELETE", "/api/projects/1")
        self.assertEqual(probe, {"method": "DELETE", "path": "/api/projects/1",
                                 "status": 423, "code": "WRITE_FACE_FROZEN"})

    def test_monitor_self_test_records_its_step_when_the_monitor_is_live(self):
        record = self.drill.monitor_self_test()
        self.assertTrue(record["works"])
        self.assertEqual(record["probeStatus"], 423)
        self.assertEqual(record["after"], record["before"] + 1)
        self.assertTrue((self.drill.steps / "monitor.json").is_file())
        state = raw_call(f"http://127.0.0.1:{self.legacy.server_address[1]}"
                         f"{MODULE.LEGACY_CONTROL_PATH}")[2]
        self.assertEqual(state["writeAttempts"], record["after"])


class ApiSessionTests(unittest.TestCase):
    """Every scenario record depends on ApiSession.last_upstream; it must be read from the
    entrance header on success and on refusal alike (the fault probe is an error answer)."""

    class StampedHandler(http.server.BaseHTTPRequestHandler):
        def _answer(self, status, payload, upstream):
            data = json.dumps(payload).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header(MODULE.ENTRANCE_HEADER, upstream)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self):  # noqa: N802 - http.server API
            if self.path == "/api/v1/auth/csrf":
                self._answer(200, {"headerName": "X-CSRF-TOKEN", "token": "tok"},
                             MODULE.UPSTREAM_NEW)
            else:
                self._answer(200, {"username": "p705-operator"}, MODULE.UPSTREAM_NEW)

        def do_PUT(self):  # noqa: N802 - http.server API
            self._answer(403, {"code": "REFUSED"}, MODULE.UPSTREAM_LEGACY)

        def log_message(self, *args):
            pass

    def test_last_upstream_is_recorded_on_success_and_on_refusal(self):
        server = start_loopback(self.StampedHandler)
        try:
            session = MODULE.ApiSession(f"http://127.0.0.1:{server.server_address[1]}")
            status, payload, _ = session.call("GET", "/api/v1/auth/me", expect=200)
            self.assertEqual((status, payload["username"]), (200, "p705-operator"))
            self.assertEqual(session.last_upstream, MODULE.UPSTREAM_NEW)
            status, _, _ = session.call("PUT", "/api/v1/projects/p1", {"a": 1}, expect=403)
            self.assertEqual(status, 403)
            self.assertEqual(session.last_upstream, MODULE.UPSTREAM_LEGACY)
        finally:
            stop_loopback(server)

    def test_an_unexpected_status_is_a_hard_failure(self):
        server = start_loopback(self.StampedHandler)
        try:
            session = MODULE.ApiSession(f"http://127.0.0.1:{server.server_address[1]}")
            with self.assertRaises(SystemExit):
                session.call("PUT", "/api/v1/projects/p1", {"a": 1}, expect=200)
        finally:
            stop_loopback(server)

    def test_a_login_that_is_refused_is_a_hard_failure(self):
        class RefusingLogin(http.server.BaseHTTPRequestHandler):
            def do_GET(self):  # noqa: N802 - http.server API
                data = json.dumps({"headerName": "X-CSRF-TOKEN", "token": "tok"}).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_POST(self):  # noqa: N802 - http.server API
                self.send_response(401)
                self.send_header("Content-Length", "0")
                self.end_headers()

            def log_message(self, *args):
                pass

        server = start_loopback(RefusingLogin)
        try:
            session = MODULE.ApiSession(f"http://127.0.0.1:{server.server_address[1]}")
            with self.assertRaises(SystemExit):
                session.login("p705-operator", "wrong")
        finally:
            stop_loopback(server)


class DrillInstanceTests(unittest.TestCase):
    def test_state_layout_and_ports_default_to_the_isolated_tree(self):
        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch.dict(os.environ, {"APPHUB_P705_STATE_DIR": tmp}, clear=False):
                drill = MODULE.SingleWriterInventory()
            self.assertEqual(drill.state, Path(tmp))
            for directory in (drill.shared, drill.workspace, drill.steps):
                self.assertTrue(directory.is_dir())
            self.assertEqual((drill.api_port, drill.mysql_port, drill.legacy_port,
                              drill.entrance_port),
                             (MODULE.DEFAULT_API_PORT, MODULE.DEFAULT_MYSQL_PORT,
                              MODULE.DEFAULT_LEGACY_PORT, MODULE.DEFAULT_ENTRANCE_PORT))
            self.assertEqual(drill.api_origin, f"http://127.0.0.1:{drill.api_port}")
            self.assertEqual(drill.entrance_origin, f"http://127.0.0.1:{drill.entrance_port}")
            self.assertFalse(drill.creds_path.exists())

    def test_step_round_trip_and_missing_step_refusal(self):
        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch.dict(os.environ, {"APPHUB_P705_STATE_DIR": tmp}, clear=False):
                drill = MODULE.SingleWriterInventory()
            with self.assertRaises(SystemExit):
                drill.require("up")
            drill.save_step("up", {"engine": "colima"})
            self.assertEqual(drill.require("up"), {"engine": "colima"})

    def test_resolve_jar_refuses_without_a_recorded_and_existing_jar(self):
        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch.dict(os.environ, {"APPHUB_P705_STATE_DIR": tmp}, clear=False):
                drill = MODULE.SingleWriterInventory()
            with self.assertRaises(SystemExit):
                drill.resolve_jar()
            drill.save_step("up", {"apiJar": "no-such-api.jar"})
            with self.assertRaises(SystemExit):
                drill.resolve_jar()
            drill.api_jar = MODULE.ROOT / "backend/apphub-api/target/not-really.jar"
            self.assertIsNone(drill.resolve_jar())

    def test_api_environment_is_loopback_only_with_flyway_disabled_and_no_runner(self):
        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch.dict(os.environ, {"APPHUB_P705_STATE_DIR": tmp}, clear=False):
                drill = MODULE.SingleWriterInventory()
            creds = MODULE.generate_creds()
            drill.creds = creds
            environment = drill.api_environment()
            self.assertEqual(environment["APPHUB_FLYWAY_ENABLED"], "false")
            self.assertEqual(environment["APPHUB_API_ADDRESS"], "127.0.0.1")
            self.assertEqual(environment["APPHUB_API_PORT"], str(drill.api_port))
            self.assertEqual(environment["APPHUB_DB_USERNAME"], "apphub_api")
            self.assertEqual(environment["APPHUB_DB_PASSWORD"], creds["APPHUB_DB_PASSWORD"])
            self.assertIn(f"127.0.0.1:{drill.mysql_port}", environment["APPHUB_DB_URL"])
            self.assertEqual(environment["APPHUB_AI_API_KEY"], "")
            self.assertFalse([key for key in environment if key.startswith("APPHUB_RUNNER")])


class ContractPinTests(unittest.TestCase):
    def test_evidence_path_is_the_checklist_target_plus_the_drill_suffix(self):
        self.assertEqual(MODULE.EVIDENCE_PATH,
                         MODULE.ROOT
                         / "docs/evidence/P7/single-writer-service-inventory-drill.json")
        cutover = MODULE.CUTOVER_DOC.read_text()
        self.assertIn("`E/P7/single-writer-service-inventory.json`", cutover)
        acceptance = (MODULE.ROOT / "docs/acceptance.md").read_text()
        self.assertIn("`E/P7/single-writer-service-inventory.json`", acceptance)
        self.assertIn("无法保证则不放行", acceptance)
        self.assertIn("旧无鉴权入口须经批准隔离写访问", acceptance)

    def test_cutover_doc_carries_the_pinned_g9_scheme_and_boundaries(self):
        text = MODULE.CUTOVER_DOC.read_text()
        self.assertIn("逐项核验方案（进程归属/健康/活动目标/审计）", text)
        self.assertIn("同一时间只允许一个系统接受写入", text)

    def test_the_cutover_plan_is_still_the_frozen_revision(self):
        self.assertEqual(MODULE.sha256_file(MODULE.CUTOVER_DOC), MODULE.CUTOVER_PLAN_SHA256)

    def test_default_ports_and_container_stay_off_every_other_stack(self):
        ports = (MODULE.DEFAULT_API_PORT, MODULE.DEFAULT_MYSQL_PORT, MODULE.DEFAULT_LEGACY_PORT,
                 MODULE.DEFAULT_ENTRANCE_PORT)
        self.assertEqual(ports, (8094, 33314, 9200, 8095))
        self.assertEqual(len(set(ports)), 4)
        for forbidden in (3000, 3306, 33306, 8081, 5174,     # legacy / dev / shared MySQL
                          8088, 33311, 5181, 9199,           # P7-02 trial
                          8093, 33313,                       # P7-03 final import drill
                          8089, 33312, 9198, 8092,           # P7-04 abort drill
                          8087, 33310,                       # P6-07 load drill
                          8084, 8085):                       # P6-06 restore drill
            self.assertNotIn(forbidden, ports)
        self.assertEqual(MODULE.MYSQL_CONTAINER, "apphub-p705-mysql")

    def test_loopback_control_traffic_bypasses_system_proxies(self):
        # A machine-level proxy (macOS reads it from system configuration, no env vars needed)
        # must never answer for the stand-ins: a proxied error page would replace the
        # stand-in's own answer and break the "which side served this" proof.
        self.assertIsInstance(MODULE.LOOPBACK_OPENER, urllib.request.OpenerDirector)
        source = TOOL.read_text()
        self.assertIn(
            "LOOPBACK_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))",
            source)
        self.assertNotIn("with urllib.request.urlopen(", source)
        self.assertIn("LOOPBACK_OPENER.open(request, timeout=15)",
                      inspect.getsource(MODULE.EntranceHandler._proxy))

    def test_preflight_fails_closed_without_lsof(self):
        source = inspect.getsource(MODULE.SingleWriterInventory.preflight)
        self.assertIn('shutil.which("lsof")', source)
        self.assertIn("failing closed before anything starts", source)

    def test_step_names_and_isolation_probes_are_pinned(self):
        self.assertEqual(MODULE.STEP_NAMES,
                         ("up", "seed", "monitor", "pre-cutover", "ownership", "health",
                          "active-target", "isolation", "inventory"))
        self.assertEqual(tuple(method for method, _ in MODULE.ISOLATION_PROBES),
                         ("POST", "PUT", "PATCH", "DELETE"))

    def test_the_entrance_starts_on_the_legacy_side(self):
        source = inspect.getsource(MODULE.SingleWriterInventory.start_entrance)
        self.assertIn('EntranceHandler.state = {"upstream": UPSTREAM_LEGACY', source)
        self.assertIn("the switch leg is part of the rehearsal", source)

    def test_drill_runs_the_phases_in_order_on_one_stack(self):
        source = inspect.getsource(MODULE.SingleWriterInventory.drill)
        order = ["self.seed()", "self.start_legacy()", "self.start_entrance()",
                 "self.monitor_self_test()", "self.pre_cutover_probe()",
                 "self.entrance_switch(UPSTREAM_NEW", "self.process_ownership()",
                 "self.health_batch()", "self.active_target()", "self.legacy_isolation()",
                 "release_decision(facts)", "decision_matrix(facts)"]
        positions = [source.index(token) for token in order]
        self.assertEqual(positions, sorted(positions))

    def test_the_audit_window_opens_before_the_operator_login(self):
        source = inspect.getsource(MODULE.SingleWriterInventory.active_target)
        self.assertLess(source.index("audit_baseline_id = self.audit_high_water()"),
                        source.index("operator = self.ensure_session(OPERATOR_USERNAME"))
        self.assertIn('== ["AUTH_LOGIN", "PROJECT_TAGS"]', source)
        self.assertIn('"Replaced project tags."', source)
        self.assertIn("favorite flag emits no audit row", source)

    def test_the_audit_window_query_selects_the_rehearsal_schema(self):
        # Caught live in the first P7-05 rehearsal: the raw audit read ran without '-D' and
        # MySQL answered "No database selected" (ERROR 1046). Every raw SQL call of the tool
        # must select the schema explicitly; the window query stays pinned to DB_NAME.
        source = inspect.getsource(MODULE.SingleWriterInventory.audit_window)
        self.assertIn("database=DB_NAME", source)

    def test_the_isolation_window_is_checked_for_silence_before_any_probe(self):
        source = inspect.getsource(MODULE.SingleWriterInventory.legacy_isolation)
        self.assertLess(source.index("if not window_silent:"),
                        source.index("probes = [self.probe_legacy_write"))
        # The refusal message is split across two string literals in the source; pin the
        # contiguous first half (a write reaching the old side aborts the rehearsal).
        self.assertIn("a write reached the old side", source)

    def test_the_monitor_self_test_refuses_a_dead_monitor(self):
        source = inspect.getsource(MODULE.SingleWriterInventory.monitor_self_test)
        self.assertIn('if not record["works"]:', source)
        self.assertIn("did not record the self-test attempt", source)

    def test_the_health_batch_proves_zero_business_writes(self):
        source = inspect.getsource(MODULE.SingleWriterInventory.health_batch)
        self.assertIn('if not zero["businessEqual"]:', source)
        self.assertIn("wrote business rows", source)
        self.assertIn("diagnosticDelta", source)

    def test_process_ownership_is_all_items_and_never_a_silent_pass(self):
        source = inspect.getsource(MODULE.SingleWriterInventory.process_ownership)
        self.assertIn('record["verified"] = all(item["verified"] for item in items)', source)
        self.assertIn('if state_name != "alive" or api_pid is None:', source)

    def test_up_brings_the_schema_through_the_production_entry_point(self):
        source = inspect.getsource(MODULE.SingleWriterInventory.up)
        self.assertLess(source.index('self.apply_accounts(scope="bootstrap")'),
                        source.index("self.migrate()"))
        self.assertLess(source.index("self.migrate()"),
                        source.index('self.apply_accounts(scope="full")'))
        self.assertLess(source.index('self.apply_accounts(scope="full")'),
                        source.index("self.start_api()"))
        self.assertIn("No Runner", source)
        self.assertFalse(hasattr(MODULE.SingleWriterInventory, "start_runner"))

    def test_evidence_check_names_cover_every_dimension(self):
        source = inspect.getsource(MODULE.SingleWriterInventory.evidence)
        for phrase in ("process ownership, item by item",
                       "health: the new system, the entrance, the database and the old read",
                       "reads through the entrance are served by the new stack",
                       "the operator's writes through the entrance are served by the new stack",
                       "the post-cutover writes exist in the new system's store only",
                       "the audit trail carries the post-cutover window, actor-attributed",
                       "the old unauthenticated write face is isolated"):
            self.assertIn(phrase, source)

    def test_the_fail_closed_matrix_and_release_are_recorded_in_the_evidence(self):
        source = inspect.getsource(MODULE.SingleWriterInventory.evidence)
        self.assertIn('payload["verdict"] = "pass" if passed else "fail"', source)
        self.assertIn("refusing to write the evidence", source)
        # Caught live: the first P7-05 run reached this phase with the switch leg unbound and
        # died on a NameError; the evidence phase must bind every value it judges.
        self.assertIn('cutover = inventory["cutover"]', source)
        self.assertIn("credential scan over this record", source)
        self.assertIn("the record names no connection beyond the rehearsal", source)
        self.assertIn("the fail-closed matrix: removing any single guarantee flips the", source)
        self.assertIn("无法保证则不放行的正例", source)
        self.assertIn("not a production post-cutover", source)
        self.assertIn("退役", source)

    def test_run_stops_at_the_first_failure_and_leaves_the_stack_for_inspection(self):
        source = inspect.getsource(MODULE.SingleWriterInventory.run)
        self.assertLess(source.index("self.up()"), source.index("self.drill()"))
        self.assertLess(source.index("self.drill()"), source.index("self.evidence()"))
        self.assertIn("left up for inspection", source)


if __name__ == "__main__":
    unittest.main(verbosity=2)
