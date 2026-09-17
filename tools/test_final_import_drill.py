"""Refusal and contract tests for tools/final-import-drill.py (P7-03).

Run: python3 -B tools/test_final_import_drill.py

Nothing here needs Docker, MySQL or the network beyond loopback stand-ins: the pure
helpers, the package/digest discipline, the credential-file discipline, the legacy
stand-in's write monitor and the import call shapes are exercised directly. Every case
proves a refusal (SystemExit / 423 / a mismatched status) or a verifiable artifact inside
a temporary directory; the real end-to-end rehearsal stays with `final-import-drill.py
run`.
"""

import hashlib
import http.server
import importlib.util
import json
import os
import re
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
TOOL = TOOLS / "final-import-drill.py"
CUTOVER_TOOL = TOOLS / "cutover-abort-drill.py"


def load_module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


MODULE = load_module("final_import_drill", TOOL)

# The tests talk to loopback stubs only; bypass any system-wide proxy the same way the
# tool does, so a machine-level proxy configuration cannot colour the results either way.
NO_PROXY_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def make_drill(tmp, **env):
    """One tool instance whose state directory is a temporary directory; the environment
    overrides ride along with the state dir exactly as the real invocations do."""
    with mock.patch.dict(os.environ, {"APPHUB_P703_STATE_DIR": str(tmp), **env}):
        return MODULE.FinalImportDrill()


def free_port():
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


def start_loopback(handler):
    """One ThreadingHTTPServer on an ephemeral loopback port, torn down by the caller."""
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server


def stop_loopback(server):
    server.shutdown()
    server.server_close()


def raw_call(url, method="GET", payload=None):
    """One HTTP call that tolerates 4xx/5xx and returns (status, parsed body)."""
    data = json.dumps(payload).encode() if payload is not None else None
    headers = {"Content-Type": "application/json"} if data is not None else {}
    request = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with NO_PROXY_OPENER.open(request, timeout=5) as response:
            status, body = response.status, response.read()
    except urllib.error.HTTPError as error:
        status, body = error.code, error.read()
    return status, (json.loads(body) if body else None)


class SilentHandler(http.server.BaseHTTPRequestHandler):
    """A listener that answers nothing: used only to occupy a port."""

    def log_message(self, *args):  # noqa: N802 - http.server API
        pass


class FakeSession:
    """Answers one canned (status, payload, etag) tuple and records every call."""

    def __init__(self, answer):
        self.answer = answer
        self.calls = []

    def call(self, method, path, body=None, headers=None, expect=None):
        self.calls.append({"method": method, "path": path, "body": body, "headers": headers,
                           "expect": expect})
        return self.answer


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

    def test_round_trip_missing_key_and_leak_scan(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "creds.env"
            creds = MODULE.generate_creds()
            MODULE.write_creds(path, creds)
            self.assertEqual(MODULE.read_creds(path), creds)
            self.assertEqual(MODULE.credential_leaks(creds, "clean text"), [])
            self.assertEqual(
                MODULE.credential_leaks(creds, f"leak {creds['P703_USER_PASSWORD']}"),
                ["P703_USER_PASSWORD"])
            path.write_text("\n".join(f"{key}=value" for key in MODULE.CRED_KEYS[:-1]) + "\n")
            with self.assertRaises(SystemExit):
                MODULE.read_creds(path)


class PackageDisciplineTests(unittest.TestCase):
    def test_canonical_records_digest_is_stable_and_prefixed(self):
        records = [{"b": 1, "a": [2]}, {"kind": "PROJECT"}]
        digest = MODULE.canonical_records_digest(records)
        self.assertRegex(digest, r"^sha256:[a-f0-9]{64}$")
        recomputed = "sha256:" + hashlib.sha256(
            json.dumps(records, separators=(",", ":"), sort_keys=True).encode()).hexdigest()
        self.assertEqual(digest, recomputed)
        shuffled = [{"a": [2], "b": 1}, {"kind": "PROJECT"}]
        self.assertEqual(MODULE.canonical_records_digest(shuffled), digest)
        self.assertNotEqual(MODULE.canonical_records_digest(records[:1]), digest)

    def test_bare_digest_strips_only_the_algorithm_prefix(self):
        digest = "sha256:" + "ab" * 32
        self.assertEqual(MODULE.bare_digest(digest), "ab" * 32)
        self.assertEqual(MODULE.bare_digest("ab" * 32), "ab" * 32)

    def test_build_package_document_carries_the_import_contract(self):
        records = [{"kind": "PROJECT"}, {"kind": "FAVORITE"}]
        document = MODULE.build_package_document(MODULE.PACKAGE_PLAN, records)
        self.assertEqual(document["formatVersion"], 1)
        self.assertEqual(document["packageId"], MODULE.PACKAGE_PLAN)
        self.assertEqual(document["sourceDigest"], MODULE.canonical_records_digest(records))
        self.assertEqual(document["records"], records)

    def test_deployment_record_carries_only_present_fields_and_refuses_no_id(self):
        record = MODULE.deployment_record_from_payload(
            {"id": "dep-1", "environment": "production", "pid": 4242, "status": "SUCCEEDED",
             "extra": "never carried"})
        self.assertEqual(record, {"kind": "DEPLOYMENT", "sourceRecordId": "dep-1",
                                  "sourceProjectId": "proj-1", "environment": "production",
                                  "pid": 4242, "status": "SUCCEEDED"})
        without_pid = MODULE.deployment_record_from_payload({"id": "dep-3", "environment": "prod"})
        self.assertNotIn("pid", without_pid)
        self.assertNotIn("status", without_pid)
        with self.assertRaises(SystemExit):
            MODULE.deployment_record_from_payload({"environment": "production"})

    def test_payload_by_id_refuses_a_missing_deployment(self):
        payload = [{"id": "dep-1"}, {"id": "dep-2"}]
        self.assertEqual(MODULE.payload_by_id(payload, "dep-2"), {"id": "dep-2"})
        with self.assertRaises(SystemExit):
            MODULE.payload_by_id(payload, "dep-9")

    def test_derive_delta_classifies_added_removed_changed_and_untouched(self):
        before = list(MODULE.LEGACY_DEPLOYMENTS_V1)
        after = list(MODULE.LEGACY_DEPLOYMENTS_V2)
        self.assertEqual(MODULE.derive_delta_deployments(before, after),
                         {"addedIds": ["dep-3"], "removedIds": [], "changedIds": [],
                          "untouchedIds": ["dep-1", "dep-2"]})
        self.assertEqual(MODULE.derive_delta_deployments(after, before)["removedIds"], ["dep-3"])
        changed = [dict(item) for item in after]
        changed[0]["status"] = "FAILED"
        self.assertEqual(MODULE.derive_delta_deployments(before, changed)["changedIds"], ["dep-1"])
        with self.assertRaises(SystemExit):
            MODULE.derive_delta_deployments({"not": "a list"}, after)
        with self.assertRaises(SystemExit):
            MODULE.derive_delta_deployments([{"no": "id"}], after)

    def test_merge_endpoint_digests_reports_changes_and_refuses_set_mismatch(self):
        def endpoint(path, sha, item_count):
            return {"path": path, "sha256": sha, "bytes": 10, "itemCount": item_count,
                    "status": 200}

        before = {"endpoints": [endpoint("/api/system/info", "a" * 64, None),
                                endpoint("/api/deployments", "b" * 64, 2)]}
        after = {"endpoints": [endpoint("/api/system/info", "c" * 64, None),
                               endpoint("/api/deployments", "b" * 64, 3)]}
        diff = MODULE.merge_endpoint_digests(before, after)
        self.assertEqual(set(diff["changedEndpoints"]), {"/api/system/info", "/api/deployments"})
        self.assertEqual(diff["unchangedEndpoints"], [])
        self.assertTrue(diff["changedEndpoints"]["/api/system/info"]["contentChanged"])
        self.assertEqual(diff["changedEndpoints"]["/api/deployments"]["itemCountAfter"], 3)
        same = MODULE.merge_endpoint_digests(before, before)
        self.assertEqual(same["changedEndpoints"], {})
        self.assertEqual(same["unchangedEndpoints"],
                         ["/api/deployments", "/api/system/info"])
        with self.assertRaises(SystemExit):
            MODULE.merge_endpoint_digests(before, {"endpoints": [before["endpoints"][0]]})

    def test_redact_probe_body_masks_secret_named_fields_only(self):
        redacted = []
        cleaned = MODULE.redact_probe_body(
            {"token": "abc", "nested": {"password": "xyz"}, "keep": "value",
             "list": [{"secret": "s"}]},
            redacted)
        self.assertEqual(cleaned["token"], "[redacted]")
        self.assertEqual(cleaned["nested"]["password"], "[redacted]")
        self.assertEqual(cleaned["keep"], "value")
        self.assertEqual(cleaned["list"][0]["secret"], "[redacted]")
        self.assertEqual(sorted(redacted), ["password", "secret", "token"])

    def test_package_names_and_keys_match_the_server_side_patterns(self):
        package_pattern = re.compile(r"^[A-Za-z0-9_-]{1,128}$")
        for name in (MODULE.PACKAGE_PLAN, MODULE.PACKAGE_PLAN_NEGATIVE, MODULE.PACKAGE_DELTA,
                     "p703-delta-minimal"):
            self.assertRegex(name, package_pattern)
        key_pattern = re.compile(r"^[A-Za-z0-9._:-]{1,128}$")
        for key in (MODULE.IMPORT_KEY_PLAN, MODULE.IMPORT_KEY_DELTA):
            self.assertRegex(key, key_pattern)

    def test_legacy_states_do_not_share_mutable_state(self):
        first = MODULE.legacy_state_v1()
        second = MODULE.legacy_state_v1()
        first["deployments"].append({"id": "mutated"})
        first["systemInfo"]["uptimeSeconds"] = -1
        self.assertEqual(len(second["deployments"]), 2)
        self.assertEqual(len(MODULE.LEGACY_DEPLOYMENTS_V1), 2)
        self.assertEqual(MODULE.LEGACY_SYSTEM_V1["uptimeSeconds"], 4200)

    def test_baseline_records_resolve_inside_one_package(self):
        project = MODULE.baseline_project_record()
        self.assertEqual(project["kind"], "PROJECT")
        self.assertEqual(project["sourceRoot"], MODULE.SOURCE_ROOT)
        self.assertEqual(project["relativePath"], MODULE.PROJECT_RELATIVE)
        for record in (MODULE.baseline_script_record(), MODULE.baseline_favorite_record()):
            self.assertEqual(record["sourceProjectId"], project["sourceProjectId"])
        self.assertEqual(MODULE.baseline_favorite_record()["kind"], "FAVORITE")


class StandInTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        MODULE.LegacyStandInHandler.state = MODULE.legacy_state_v1()
        MODULE.LegacyStandInHandler.attempts_path = Path(self.tmp.name) / "attempts.jsonl"
        self.server = start_loopback(MODULE.LegacyStandInHandler)
        self.addCleanup(stop_loopback, self.server)
        self.addCleanup(self.reset_handler)
        self.port = self.server.server_address[1]
        self.origin = f"http://127.0.0.1:{self.port}"

    def reset_handler(self):
        MODULE.LegacyStandInHandler.state = None
        MODULE.LegacyStandInHandler.attempts_path = None

    def test_reads_follow_the_state_and_writes_are_refused_and_recorded(self):
        status, body = raw_call(self.origin + "/api/system/info")
        self.assertEqual(status, 200)
        self.assertEqual(body["version"], "legacy-1.4.0")
        status, body = raw_call(self.origin + "/api/deployments")
        self.assertEqual(status, 200)
        self.assertEqual([item["id"] for item in body], ["dep-1", "dep-2"])
        for method in ("POST", "PUT", "PATCH", "DELETE"):
            status, body = raw_call(self.origin + "/api/projects/favorite", method=method,
                                    payload={"path": "/tmp/x"})
            self.assertEqual(status, 423, method)
            self.assertEqual(body["code"], "WRITE_FACE_FROZEN")
        state = MODULE.LegacyStandInHandler.state
        self.assertEqual(state["writeAttempts"], 4)
        self.assertEqual(len(state["attemptLog"]), 4)
        lines = Path(self.tmp.name, "attempts.jsonl").read_text().strip().splitlines()
        self.assertEqual(len(lines), 4)
        self.assertEqual(json.loads(lines[0])["path"], "/api/projects/favorite")
        self.assertEqual({json.loads(line)["method"] for line in lines},
                         {"POST", "PUT", "PATCH", "DELETE"})

    def test_control_path_serves_the_state_and_read_counter_skips_it(self):
        status, body = raw_call(self.origin + MODULE.LEGACY_CONTROL_PATH)
        self.assertEqual(status, 200)
        self.assertEqual(body["writeAttempts"], 0)
        raw_call(self.origin + "/api/system/info")
        raw_call(self.origin + "/api/deployments")
        self.assertEqual(MODULE.LegacyStandInHandler.state["getRequests"], 2)

    def test_probe_records_the_refusal_against_the_frozen_face(self):
        drill = make_drill(self.tmp.name)
        drill.legacy_port = self.port
        before = MODULE.LegacyStandInHandler.state["writeAttempts"]
        record = drill.probe_legacy_write("self test", "/api/projects/favorite",
                                          {"path": "/tmp/x"})
        self.assertEqual(record["status"], 423)
        self.assertEqual(record["code"], "WRITE_FACE_FROZEN")
        self.assertEqual(record["requestBody"], {"path": "/tmp/x"})
        self.assertEqual(MODULE.LegacyStandInHandler.state["writeAttempts"], before + 1)

    def test_start_legacy_and_stop_stubs_lifecycle(self):
        port = free_port()
        drill = make_drill(self.tmp.name, APPHUB_P703_LEGACY_PORT=str(port))
        drill.start_legacy(MODULE.legacy_state_v1())
        try:
            status, body = raw_call(f"http://127.0.0.1:{port}/api/deployments")
            self.assertEqual(status, 200)
            self.assertEqual(len(body), 2)
        finally:
            drill.stop_stubs()
        self.assertIsNone(drill._legacy_server)


class DrillGuardTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.drill = make_drill(self.tmp.name)

    def test_default_ports_stay_distinct_from_the_p7_04_rehearsal(self):
        cutover = load_module("p704_cutover_constants", CUTOVER_TOOL)
        ours = (MODULE.DEFAULT_API_PORT, MODULE.DEFAULT_MYSQL_PORT, MODULE.DEFAULT_LEGACY_PORT)
        self.assertEqual(ours, (8093, 33313, 9199))
        theirs = (cutover.DEFAULT_API_PORT, cutover.DEFAULT_MYSQL_PORT,
                  cutover.DEFAULT_LEGACY_PORT)
        self.assertFalse(set(ours) & set(theirs),
                         f"the P7-03 ports must not collide with P7-04: {ours} vs {theirs}")

    def test_evidence_path_is_the_drill_variant_never_the_production_file(self):
        self.assertEqual(MODULE.EVIDENCE_PATH,
                         MODULE.ROOT / "docs/evidence/P7/final-import-reconciliation-drill.json")
        production = MODULE.EVIDENCE_PATH.parent / "final-import-reconciliation.json"
        self.assertNotEqual(MODULE.EVIDENCE_PATH, production)

    def test_cutover_plan_pin_matches_the_document(self):
        self.assertTrue(MODULE.CUTOVER_DOC.is_file())
        self.assertEqual(MODULE.sha256_file(MODULE.CUTOVER_DOC), MODULE.CUTOVER_PLAN_SHA256)

    def test_docstring_states_the_boundary(self):
        doc = MODULE.__doc__
        self.assertIn("not a production freeze, export or import", doc)
        self.assertIn("approval matrix in cutover.md", doc)
        self.assertIn("never the real legacy service", doc)
        self.assertIn("APPHUB_P703_STATE_DIR", doc)

    def test_steps_guard_and_round_trip(self):
        with self.assertRaises(SystemExit):
            self.drill.require("up")
        with self.assertRaises(SystemExit):
            self.drill.evidence()
        self.drill.save_step("up", {"apiPort": 1})
        self.assertEqual(self.drill.load_step("up"), {"apiPort": 1})
        with self.assertRaises(SystemExit):
            self.drill.resolve_jar()

    def test_stop_process_without_a_pid_file_is_a_no_op(self):
        self.drill.stop_process("api")

    def test_port_probe_distinguishes_free_and_occupied(self):
        self.assertTrue(MODULE.port_is_free(free_port()))
        server = start_loopback(SilentHandler)
        self.addCleanup(stop_loopback, server)
        self.assertFalse(MODULE.port_is_free(server.server_address[1]))

    def test_preflight_refuses_an_occupied_port_before_touching_java(self):
        server = start_loopback(SilentHandler)
        self.addCleanup(stop_loopback, server)
        drill = make_drill(self.tmp.name, APPHUB_P703_LEGACY_PORT=str(server.server_address[1]),
                           APPHUB_P703_MYSQL_PORT=str(free_port()),
                           APPHUB_P703_API_PORT=str(free_port()))
        fake_docker = mock.Mock(return_value=mock.Mock(stdout="8.4.0\n"))
        with mock.patch.object(drill, "docker", fake_docker):
            with self.assertRaises(SystemExit) as caught:
                drill.preflight()
        self.assertIn("already in use", str(caught.exception))

    def test_import_request_carries_the_seeded_mapping_and_owner(self):
        self.drill.save_step("seed", {"rootId": "7",
                                      "accounts": {"favoritesOwnerUserId": "42"}})
        digest = "sha256:" + "ab" * 32
        request = self.drill.import_request(MODULE.PACKAGE_PLAN, {"sourceDigest": digest}, 3)
        self.assertEqual(request, {"packageId": MODULE.PACKAGE_PLAN, "sourceDigest": digest,
                                   "rootMappings": [{"sourceRoot": MODULE.SOURCE_ROOT,
                                                     "rootId": "7"}],
                                   "favoritesOwnerId": "42", "batchSize": 3})

    def test_submit_import_sends_the_key_and_optional_resume(self):
        self.drill.save_step("seed", {"rootId": "7",
                                      "accounts": {"favoritesOwnerUserId": "42"}})
        digest = "sha256:" + "ab" * 32
        session = FakeSession((201, {"id": "1", "status": "PARTIAL"}, None))
        result = self.drill.submit_import(session, MODULE.PACKAGE_PLAN,
                                          {"sourceDigest": digest}, 3, "key-1")
        self.assertEqual(result["status"], "PARTIAL")
        first = session.calls[0]
        self.assertEqual(first["method"], "POST")
        self.assertEqual(first["path"], "/api/v1/admin/imports")
        self.assertEqual(first["headers"], {"Idempotency-Key": "key-1"})
        self.assertEqual(first["expect"], 201)
        self.assertNotIn("resumeAfter", first["body"])
        self.drill.submit_import(session, MODULE.PACKAGE_PLAN, {"sourceDigest": digest}, 3, "key-1",
                                 resume_after="2:dep-1")
        self.assertEqual(session.calls[1]["body"]["resumeAfter"], "2:dep-1")

    def test_preview_posts_to_the_dry_run_endpoint(self):
        self.drill.save_step("seed", {"rootId": "7",
                                      "accounts": {"favoritesOwnerUserId": "42"}})
        session = FakeSession((200, {"valid": True}, None))
        self.drill.preview(session, MODULE.PACKAGE_PLAN, {"sourceDigest": "sha256:" + "ab" * 32},
                           3)
        self.assertEqual(session.calls[0]["path"], "/api/v1/admin/imports/preview")
        self.assertEqual(session.calls[0]["expect"], 200)

    def test_import_negative_is_strict_on_both_status_and_code(self):
        good = FakeSession((409, {"code": "CONFLICT", "detail": "d"}, None))
        record = self.drill.import_negative(good, "conflict", {}, 409, "CONFLICT")
        self.assertEqual(record, {"label": "conflict", "status": 409, "code": "CONFLICT",
                                  "detail": "d"})
        wrong_code = FakeSession((409, {"code": "OTHER"}, None))
        with self.assertRaises(SystemExit):
            self.drill.import_negative(wrong_code, "conflict", {}, 409, "CONFLICT")
        wrong_status = FakeSession((400, {"code": "CONFLICT"}, None))
        with self.assertRaises(SystemExit):
            self.drill.import_negative(wrong_status, "conflict", {}, 409, "CONFLICT")


if __name__ == "__main__":
    unittest.main()
