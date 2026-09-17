"""Refusal and contract tests for tools/cutover-abort-drill.py (P7-04).

Run: python3 -B tools/test_cutover_abort_drill.py

Nothing here needs Docker, MySQL or the network beyond loopback stand-ins: the pure
helpers, the credential-file discipline, the business watermark arithmetic, the B3/B4
boundary decision and both loopback stand-ins (legacy write monitor, entrance proxy) are
exercised directly. Every case proves a refusal (SystemExit / 400 / 423 / 502) or a
verifiable artifact inside a temporary directory; the real end-to-end rehearsal stays with
`cutover-abort-drill.py run`.
"""

import http.server
import importlib.util
import inspect
import json
import os
import socket
import stat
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
TOOL = TOOLS / "cutover-abort-drill.py"


def load_module():
    spec = importlib.util.spec_from_file_location("cutover_abort_drill", TOOL)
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
        self.assertEqual(MODULE.credential_leaks(creds, f"leak {creds['P704_USER_PASSWORD']}"),
                         ["P704_USER_PASSWORD"])
        self.assertEqual(MODULE.credential_leaks({}, "anything at all"), [])


class PrimitiveTests(unittest.TestCase):
    def test_display_path_falls_back_for_paths_outside_the_tree(self):
        self.assertEqual(MODULE.display_path(MODULE.ROOT / "tools"), "tools")
        self.assertEqual(MODULE.display_path("/tmp/p704-outside-the-tree"),
                         "/tmp/p704-outside-the-tree")

    def test_port_probe_sees_an_occupied_and_a_released_loopback_port(self):
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            port = listener.getsockname()[1]
            listener.listen(1)
            self.assertFalse(MODULE.port_is_free(port))
        self.assertTrue(MODULE.port_is_free(port))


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
        # every integer row a fractional tail (".000000"), so no bare UNIX_TIMESTAMP may
        # remain in the diagnostic set.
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


class BoundaryTests(unittest.TestCase):
    """The B3/B4 boundary (cutover.md): a withdrawal is only allowed while the new system holds
    no new business writes or side effects; once any exist it is refused, fail-closed."""

    def test_zero_delta_allows_the_withdrawal(self):
        allowed, reason = MODULE.withdrawal_decision({})
        self.assertTrue(allowed)
        self.assertIn("no new business writes", reason)

    def test_a_row_insert_refuses_the_withdrawal(self):
        allowed, reason = MODULE.withdrawal_decision({"projects": {"rows": 1, "versionSum": 0}})
        self.assertFalse(allowed)
        self.assertEqual(reason, MODULE.WITHDRAWAL_REFUSED_REASON)

    def test_an_in_place_version_step_alone_refuses_the_withdrawal(self):
        allowed, reason = MODULE.withdrawal_decision({"projects": {"rows": 0, "versionSum": 1}})
        self.assertFalse(allowed)
        self.assertEqual(reason, MODULE.WITHDRAWAL_REFUSED_REASON)

    def test_the_refusal_reason_pins_the_b5_boundary(self):
        self.assertIn("must not be withdrawn", MODULE.WITHDRAWAL_REFUSED_REASON)
        self.assertIn("cutover.md B5", MODULE.WITHDRAWAL_REFUSED_REASON)


class ProbeRedactionTests(unittest.TestCase):
    """Probe bodies are archived into steps and the evidence; secret-named string fields must
    lose their value there (a live CSRF token in the evidence was a blocking security-scan
    finding), while the keys and every non-secret field stay for the record."""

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
        entries = [json.loads(line) for line in self.attempts.read_text().splitlines() if line.strip()]
        self.assertEqual([entry["method"] for entry in entries],
                         ["POST", "PUT", "PATCH", "DELETE"])
        self.assertTrue(all(entry["atUtc"] for entry in entries))

    def test_the_monitor_self_test_reads_exactly_one_attempt_delta(self):
        _, _, before = raw_call(self.base + MODULE.LEGACY_CONTROL_PATH)
        status, _, body = raw_call(self.base + "/api/projects", method="POST", payload={"probe": True})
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

    def log_message(self, *args):
        pass


class EntranceProxyTests(unittest.TestCase):
    """The entrance stand-in proxy is the cutover mechanism under rehearsal: one authorized
    control call moves the upstream, every answer names the serving side, and a dead upstream
    answers 502 while still naming it - exactly the signal that tells a withdrawn entrance
    (legacy answering) apart from an unwithdrawn one after a fault."""

    def setUp(self):
        self.legacy = start_loopback(MODULE.LegacyStandInHandler)
        self.addCleanup(stop_loopback, self.legacy)
        self.new = start_loopback(NewStackStub)
        self.addCleanup(stop_loopback, self.new)
        MODULE.LegacyStandInHandler.state = {"getRequests": 0, "writeAttempts": 0,
                                             "startedAtUtc": MODULE.utc_now()}
        MODULE.LegacyStandInHandler.attempts_path = None
        MODULE.EntranceHandler.upstreams = {
            "legacy": f"http://127.0.0.1:{self.legacy.server_address[1]}",
            "new": f"http://127.0.0.1:{self.new.server_address[1]}",
        }
        MODULE.EntranceHandler.state = {"upstream": MODULE.UPSTREAM_LEGACY, "switches": [],
                                        "requests": {MODULE.UPSTREAM_LEGACY: 0, MODULE.UPSTREAM_NEW: 0}}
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
        status, headers, body = raw_call(self.base + "/api/v1/projects/p1/commands",
                                         method="POST", payload={"scriptId": "1"})
        self.assertEqual(status, 202)
        self.assertEqual(headers.get(MODULE.ENTRANCE_HEADER), MODULE.UPSTREAM_NEW)
        self.assertEqual(body["system"], "new-stack-stub")

    def test_probe_entrance_redacts_secret_named_fields(self):
        # The identity probe archives a foreign body; a live CSRF token must not land in the
        # steps or the evidence (an earlier version did, and the repository security scan
        # blocked the evidence file for it).
        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch.dict(os.environ, {"APPHUB_P704_STATE_DIR": tmp}, clear=False):
                drill = MODULE.CutoverDrill()
        drill.entrance_port = self.entrance.server_address[1]
        self.switch(MODULE.UPSTREAM_NEW)
        probe = drill.probe_entrance("/api/v1/auth/csrf")
        self.assertEqual(probe["status"], 200)
        self.assertEqual(probe["upstream"], MODULE.UPSTREAM_NEW)
        self.assertEqual(probe["body"]["token"], "[redacted]")
        self.assertEqual(probe["body"]["headerName"], "X-CSRF-TOKEN")
        self.assertEqual(probe["redactedFields"], ["token"])

    def test_a_dead_upstream_answers_502_and_still_names_itself(self):
        MODULE.EntranceHandler.upstreams[MODULE.UPSTREAM_NEW] = f"http://127.0.0.1:{dead_loopback_port()}"
        self.switch(MODULE.UPSTREAM_NEW, "fault rehearsal")
        status, headers, body = raw_call(self.base + "/api/v1/auth/csrf")
        self.assertEqual(status, 502)
        self.assertEqual(headers.get(MODULE.ENTRANCE_HEADER), MODULE.UPSTREAM_NEW)
        self.assertEqual(body["code"], "ENTRANCE_UPSTREAM_UNAVAILABLE")
        self.assertEqual(body["upstream"], MODULE.UPSTREAM_NEW)
        _, _, state = raw_call(self.base + MODULE.ENTRANCE_CONTROL_PATH)
        self.assertEqual(state["upstream"], MODULE.UPSTREAM_NEW)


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
                self._answer(200, {"username": "p704-maint-1"}, MODULE.UPSTREAM_NEW)

        def do_PUT(self):  # noqa: N802 - http.server API
            self._answer(403, {"code": "REFUSED"}, MODULE.UPSTREAM_LEGACY)

        def log_message(self, *args):
            pass

    def test_last_upstream_is_recorded_on_success_and_on_refusal(self):
        server = start_loopback(self.StampedHandler)
        try:
            session = MODULE.ApiSession(f"http://127.0.0.1:{server.server_address[1]}")
            status, payload, _ = session.call("GET", "/api/v1/auth/me", expect=200)
            self.assertEqual((status, payload["username"]), (200, "p704-maint-1"))
            self.assertEqual(session.last_upstream, MODULE.UPSTREAM_NEW)
            status, _, _ = session.call("PUT", "/api/v1/projects/p1", {"a": 1}, expect=403)
            self.assertEqual(status, 403)
            self.assertEqual(session.last_upstream, MODULE.UPSTREAM_LEGACY)
        finally:
            stop_loopback(server)


class DrillInstanceTests(unittest.TestCase):
    def test_state_layout_and_ports_default_to_the_isolated_tree(self):
        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch.dict(os.environ, {"APPHUB_P704_STATE_DIR": tmp}, clear=False):
                drill = MODULE.CutoverDrill()
            self.assertEqual(drill.state, Path(tmp))
            for directory in (drill.shared, drill.workspace, drill.steps):
                self.assertTrue(directory.is_dir())
            self.assertEqual((drill.api_port, drill.mysql_port, drill.legacy_port,
                              drill.entrance_port),
                             (MODULE.DEFAULT_API_PORT, MODULE.DEFAULT_MYSQL_PORT,
                              MODULE.DEFAULT_LEGACY_PORT, MODULE.DEFAULT_ENTRANCE_PORT))
            self.assertFalse(drill.creds_path.exists())

    def test_step_round_trip_and_missing_step_refusal(self):
        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch.dict(os.environ, {"APPHUB_P704_STATE_DIR": tmp}, clear=False):
                drill = MODULE.CutoverDrill()
            with self.assertRaises(SystemExit):
                drill.require("up")
            drill.save_step("up", {"engine": "colima"})
            self.assertEqual(drill.require("up"), {"engine": "colima"})


class ContractPinTests(unittest.TestCase):
    def test_evidence_path_is_the_cutover_checklist_target(self):
        self.assertEqual(MODULE.EVIDENCE_PATH,
                         MODULE.ROOT / "docs/evidence/P7/cutover-abort-and-recovery.json")
        text = MODULE.CUTOVER_DOC.read_text()
        self.assertIn("cutover-abort-and-recovery.json", text)
        self.assertIn("P7-04 撤回与写入后恢复两分支演练完成且结论可复现", text)

    def test_cutover_doc_carries_both_branch_rules_of_the_rehearsal(self):
        text = MODULE.CUTOVER_DOC.read_text()
        self.assertIn("撤入口回旧系统（须批准）", text)
        self.assertIn("不满足「无写入」即不得撤销入口", text)

    def test_default_ports_stay_off_the_shared_and_development_stacks(self):
        ports = (MODULE.DEFAULT_API_PORT, MODULE.DEFAULT_MYSQL_PORT, MODULE.DEFAULT_LEGACY_PORT,
                 MODULE.DEFAULT_ENTRANCE_PORT)
        self.assertEqual(len(set(ports)), 4)
        for forbidden in (3000, 3306, 33306, 8081, 5174):
            self.assertNotIn(forbidden, ports)
        # The P7-02 trial owns its own ports; the two rehearsals must never collide.
        for trial in (8088, 33311, 5181, 9199):
            self.assertNotIn(trial, ports)

    def test_loopback_control_traffic_bypasses_system_proxies(self):
        # A machine-level proxy (macOS reads it from system configuration, no env vars needed)
        # must never answer for the stand-ins: while writing this suite a proxied
        # "502 Bad Gateway" with an empty body replaced the entrance stand-in's own 502 and
        # broke the "which upstream served this" proof.
        self.assertIsInstance(MODULE.LOOPBACK_OPENER, urllib.request.OpenerDirector)
        source = TOOL.read_text()
        self.assertIn("LOOPBACK_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))",
                      source)
        self.assertNotIn("with urllib.request.urlopen(", source)
        self.assertIn("LOOPBACK_OPENER.open(request, timeout=15)",
                      inspect.getsource(MODULE.EntranceHandler._proxy))

    def test_drill_runs_the_two_branches_in_order_on_one_stack(self):
        source = inspect.getsource(MODULE.CutoverDrill.drill)
        self.assertLess(source.index("self.seed()"), source.index("self.start_legacy()"))
        self.assertLess(source.index("self.start_legacy()"), source.index("self.start_entrance()"))
        self.assertLess(source.index("self.start_entrance()"), source.index("self.scenario_a()"))
        self.assertLess(source.index("self.scenario_a()"), source.index("self.scenario_b()"))

    def test_scenario_a_verifies_zero_writes_before_the_withdrawal_and_residue_after(self):
        source = inspect.getsource(MODULE.CutoverDrill.scenario_a)
        zero_check = source.index('if not zero["businessEqual"]:')
        fault = source.index("fault = self.inject_fault(")
        decision = source.index("withdrawal_decision(zero[\"changed\"])")
        switch_back = source.index("withdrawal = self.entrance_switch(UPSTREAM_LEGACY")
        residue = source.index("residue = self.watermark()")
        self.assertLess(zero_check, fault)
        self.assertLess(fault, decision)
        self.assertLess(decision, switch_back)
        self.assertLess(switch_back, residue)

    def test_scenario_b_needs_real_writes_and_fails_closed_if_the_boundary_allows(self):
        source = inspect.getsource(MODULE.CutoverDrill.scenario_b)
        self.assertLess(source.index('if not delta:'), source.index("withdrawal_decision(delta)"))
        self.assertIn("the boundary allowed a withdrawal although writes exist", source)
        self.assertIn("if attempt[\"entranceUpstream\"] != UPSTREAM_NEW:", source)
        self.assertIn("不满足「无写入」即不得撤销入口", source)
        freeze = source.index("freeze = self.watermark()")
        reconciliation = source.index("recon = self.watermark()")
        recovery = source.index("recovery_record = self.restart_api(")
        self.assertLess(freeze, reconciliation)
        self.assertLess(reconciliation, recovery)

    def test_evidence_refuses_to_write_a_leaking_record_and_never_softens_a_failure(self):
        source = inspect.getsource(MODULE.CutoverDrill.evidence)
        self.assertIn("refusing to write the evidence", source)
        self.assertIn('payload["verdict"] = "pass" if passed else "fail"', source)
        self.assertIn("credential scan over this record", source)
        self.assertIn("zero business writes and zero side effects", source)
        self.assertIn("the boundary refused the simple withdrawal once writes existed", source)
        self.assertIn("the counterfactual is recorded", source)
        self.assertIn("not a production cutover", source)

    def test_the_counterfactual_check_binds_to_the_recorded_write_effects(self):
        # Written live: the first rehearsal version demanded versionDelta >= 1 and failed
        # 15/16 - the tags/favorite/command writes are sub-resource row writes and the
        # project version only guards the tags If-Match precondition, so no version step is
        # owed. The check now binds to each recorded write's row effect instead.
        source = inspect.getsource(MODULE.CutoverDrill.evidence)
        self.assertIn('counterfactual_delta = counterfactual["businessDelta"]', source)
        self.assertIn('for table in ("tags", "project_tags", "user_favorites",', source)
        self.assertIn('counterfactual["rowDelta"] >= 3 and write_effects', source)
        self.assertNotIn('["versionDelta"] >= 1', source)
        self.assertIn('"versionNote"', inspect.getsource(MODULE.CutoverDrill.scenario_b))

    def test_scenario_ids_stay_separate(self):
        self.assertEqual(MODULE.SCENARIO_A_ID, "scenario-a-withdrawal")
        self.assertEqual(MODULE.SCENARIO_B_ID, "scenario-b-write-recovery")
        self.assertNotEqual(MODULE.SCENARIO_A_ID, MODULE.SCENARIO_B_ID)

    def test_run_stops_at_the_first_failure_and_leaves_the_stack_for_inspection(self):
        source = inspect.getsource(MODULE.CutoverDrill.run)
        self.assertLess(source.index("self.up()"), source.index("self.drill()"))
        self.assertLess(source.index("self.drill()"), source.index("self.evidence()"))
        self.assertIn("left up for inspection", source)


if __name__ == "__main__":
    unittest.main(verbosity=2)
