"""Negative-fixture tests for tools/final-audit.py (P7-08).

Run: python3 -B tools/test_final_audit.py

Every case builds a throwaway tree carrying only the surface the audit reads (the acceptance
matrix, the evidence stage directories, the delivery manifest and payloads, the index ledger)
and injects one violation. Subprocess runners are substituted at the module level, and the
retest re-execution is exercised with tiny in-place suites. The last classes run the pure
real-tree checks (matrix parse, promised-evidence resolution, stage inventory, index agreement)
against the committed repository without executing anything outside this process.
"""

import hashlib
import importlib.util
import io
import json
import os
import sys
import tarfile
import tempfile
import types
import unittest
from pathlib import Path
from unittest import mock

sys.dont_write_bytecode = True

TOOLS = Path(__file__).resolve().parent
REPO = TOOLS.parent
TOOL = TOOLS / "final-audit.py"


def load_module():
    spec = importlib.util.spec_from_file_location("final_audit_tool", TOOL)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


MODULE = load_module()


def write(path, text):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")
    return path


def sha256_file(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def acceptance_row(acceptance_id, evidence_paths, status="passed-automated"):
    cells = " ".join(f"`{item}`" for item in evidence_paths)
    return f"| {acceptance_id} | condition text | {cells} | {status} | owner |"


def synthetic_row(acceptance_id, paths, status):
    return {"id": acceptance_id, "condition": "condition text", "evidenceCell": "",
            "statusWord": status, "paths": paths}


class StubRunner:
    """Module-level run_command replacement: records argv and optionally writes --json reports."""

    def __init__(self, stdout="", returncode=0, report=None):
        self.stdout = stdout
        self.returncode = returncode
        self.report = report
        self.calls = []

    def __call__(self, argv, timeout=900):
        argv = [str(part) for part in argv]
        self.calls.append(argv)
        if self.report is not None and "--json" in argv:
            report_path = Path(argv[argv.index("--json") + 1])
            report_path.parent.mkdir(parents=True, exist_ok=True)
            report_path.write_text(json.dumps(self.report), encoding="utf-8")
        return types.SimpleNamespace(returncode=self.returncode, stdout=self.stdout, stderr="")


class TreeCase(unittest.TestCase):
    """A temporary repository root plus the state-directory override."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.state = self.root / ".local/p708-audit"
        self._patches = [
            mock.patch.object(MODULE, "ROOT", self.root),
            mock.patch.dict(os.environ, {"APPHUB_P708_STATE_DIR": str(self.state)}),
        ]
        for patch in self._patches:
            patch.start()
        self.addCleanup(self._tmp.cleanup)
        for patch in reversed(self._patches):
            self.addCleanup(patch.stop)


def make_verify_payload(verdict="pass", pending_rows=()):
    by_status = {"passed-automated": 2 - len(pending_rows)}
    if pending_rows:
        by_status["pending"] = len(pending_rows)
    matrix = {
        "total": 2,
        "byStatus": by_status,
        "byStage": {"P0": {"total": 2, **by_status}},
        "pendingRows": list(pending_rows),
        "rows": [{"id": "P0-01", "statusWord": "passed-automated",
                  "promisedPaths": ["E/P0/a.json"]}],
    }
    facts = {
        "acceptanceMatrix": matrix,
        "evidenceResolution": {"total": 1, "exact": 1, "items": []},
        "stageInventory": {"stages": {"P0": {"files": 1, "bytes": 4, "sha256": "aa" * 32}},
                           "totals": {"files": 1, "bytes": 4},
                           "excludedRecords": list(MODULE.EVIDENCE_RECORDS)},
        "evidenceChecksums": {"docs/evidence/P0/a.json": "bb" * 32},
        "evidenceChecksumsNote": "record files excluded",
        "documentSnapshot": {document: "cc" * 32 for document in MODULE.DOCUMENT_SNAPSHOT},
        "deliveryPackage": {"manifest": {"path": MODULE.DELIVERY_MANIFEST, "status": "passed"}},
        "checkerRuns": [{"name": "ci-workflow", "exitCode": 0}],
        "retests": {"security": [{"suite": "tools/test_security_scan.py", "tests": 3,
                                  "failures": 0, "errors": 0, "skipped": 0, "passed": True,
                                  "durationSeconds": 0.01}]},
        "p7EvidenceChain": {"files": []},
        "runtime": {"python": "3.13", "pyyaml": "6"},
    }
    return {
        "id": MODULE.AUDIT_ID,
        "recordedAtUtc": MODULE.utc_now(),
        "executor": MODULE.EXECUTOR,
        "verdict": verdict,
        "checksPassed": len(MODULE.REQUIRED_CHECKS) if verdict == "pass" else 0,
        "checksTotal": len(MODULE.REQUIRED_CHECKS),
        "checks": [{"name": name, "passed": True, "detail": {}} for name in MODULE.REQUIRED_CHECKS],
        "problems": [],
        "facts": facts,
    }


OLD_DOCUMENT_UPDATE = {"recordedAt": "2026-09-13T17:18:12.336739+00:00",
                       "reason": "previous P1 update", "remainingP1Gates": []}
OLD_MATRIX_SUMMARY = {"P0ImplementationReviewed": 7, "P1PassedAutomated": 8,
                      "P2ThroughP7Pending": 48, "externallyAccepted": 0}


def make_index_fixture():
    return {
        "schemaVersion": 1,
        "recordedAt": "2026-09-13T17:18:12.336739+00:00",
        "executor": "Qoder automated implementation review",
        "scope": "old scope",
        "documentChecksums": {document: "00" * 32 for document in MODULE.INDEX_DOCUMENT_CHECKS},
        "additionalDocumentChecksums": {document: "00" * 32
                                        for document in MODULE.INDEX_ADDITIONAL_DOCUMENTS},
        "documentUpdate": dict(OLD_DOCUMENT_UPDATE),
        "matrixSummary": dict(OLD_MATRIX_SUMMARY),
        "entries": [{"acceptanceId": "P0-01", "status": "implementation-reviewed"}],
    }


class AcceptanceParsingTests(unittest.TestCase):
    def test_valid_rows_parse_with_stage_and_status_counts(self):
        text = "\n".join([
            acceptance_row("P0-01", ["E/P0/a.json"], "implementation-reviewed"),
            acceptance_row("P0-02", ["E/P0/b.json"], "implementation-reviewed"),
            acceptance_row("P1-01", ["E/P1/c.json", "E/P1/d.json"]),
            acceptance_row("P2-01", ["E/P2/e.json"], "pending"),
        ])
        rows = MODULE.parse_acceptance(text)
        self.assertEqual([row["id"] for row in rows], ["P0-01", "P0-02", "P1-01", "P2-01"])
        matrix = MODULE.acceptance_matrix(rows)
        self.assertEqual(matrix["total"], 4)
        self.assertEqual(matrix["byStatus"], {"implementation-reviewed": 2,
                                              "passed-automated": 1, "pending": 1})
        self.assertEqual(matrix["byStage"]["P0"]["total"], 2)
        self.assertEqual(matrix["pendingRows"], ["P2-01"])
        summary = MODULE.matrix_summary(matrix)
        self.assertEqual(summary["implementationReviewed"], 2)
        self.assertEqual(summary["passedAutomated"], 1)
        self.assertEqual(summary["pending"], 1)
        self.assertEqual(summary["externallyAccepted"], 0)
        self.assertEqual(summary["byStage"], matrix["byStage"])

    def test_status_note_suffix_is_tolerated(self):
        row = "| P0-01 | condition | `E/P0/a.json` | pending（needs the window） | owner |"
        rows = MODULE.parse_acceptance(row)
        self.assertEqual(rows[0]["statusWord"], "pending")

    def test_unknown_status_word_refuses(self):
        with self.assertRaises(SystemExit):
            MODULE.parse_acceptance(acceptance_row("P0-01", ["E/P0/a.json"], "done"))

    def test_duplicate_id_refuses(self):
        text = "\n".join([acceptance_row("P0-01", ["E/P0/a.json"]),
                          acceptance_row("P0-01", ["E/P0/b.json"])])
        with self.assertRaises(SystemExit):
            MODULE.parse_acceptance(text)

    def test_row_without_promised_evidence_refuses(self):
        with self.assertRaises(SystemExit):
            MODULE.parse_acceptance("| P0-01 | condition | no paths here | passed-automated | owner |")

    def test_malformed_row_refuses(self):
        with self.assertRaises(SystemExit):
            MODULE.parse_acceptance("| P0-01 | condition only |")

    def test_empty_text_refuses(self):
        with self.assertRaises(SystemExit):
            MODULE.parse_acceptance("no acceptance rows at all")


class EvidenceResolutionTests(TreeCase):
    def test_exact_file_resolves_with_digest(self):
        path = write(self.root / "docs/evidence/P0/a.json", "{}\n")
        items, problems = MODULE.resolve_promised_evidence(
            [synthetic_row("P0-01", ["E/P0/a.json"], "passed-automated")], self.root)
        self.assertEqual(problems, [])
        self.assertEqual(items[0]["resolution"], "exact")
        self.assertEqual(items[0]["sha256"], sha256_file(path))
        self.assertEqual(MODULE.resolution_summary(items), {"exact": 1})

    def test_pending_row_may_be_absent(self):
        items, problems = MODULE.resolve_promised_evidence(
            [synthetic_row("P3-09", ["E/P3/missing.json"], "pending")], self.root)
        self.assertEqual(problems, [])
        self.assertEqual(items[0]["resolution"], "pending-absent")

    def test_non_pending_row_without_file_refuses(self):
        items, problems = MODULE.resolve_promised_evidence(
            [synthetic_row("P0-01", ["E/P0/missing.json"], "passed-automated")], self.root)
        self.assertEqual(items[0]["resolution"], "missing")
        self.assertEqual(len(problems), 1)
        self.assertIn("P0-01", problems[0])

    def test_self_product_is_resolved_by_definition(self):
        items, problems = MODULE.resolve_promised_evidence(
            [synthetic_row("P7-08", ["E/index.json"], "pending")], self.root)
        self.assertEqual(problems, [])
        self.assertEqual(items[0]["resolution"], "self-produced")

    def test_registered_rehearsal_variant_resolves_with_reason(self):
        variant = write(self.root / "docs/evidence/P7/final-import-reconciliation-drill.json", "{}\n")
        items, problems = MODULE.resolve_promised_evidence(
            [synthetic_row("P7-03", ["E/P7/final-import-reconciliation.json"], "pending")],
            self.root)
        self.assertEqual(problems, [])
        self.assertEqual(items[0]["resolution"], "rehearsal-variant")
        self.assertEqual(items[0]["sha256"], sha256_file(variant))
        self.assertTrue(items[0]["reason"])

    def test_registered_variant_missing_refuses(self):
        items, problems = MODULE.resolve_promised_evidence(
            [synthetic_row("P7-05", ["E/P7/single-writer-service-inventory.json"], "pending")],
            self.root)
        self.assertEqual(items[0]["resolution"], "missing")
        self.assertEqual(len(problems), 1)
        self.assertIn("registered variant", problems[0])


class StageInventoryTests(TreeCase):
    def test_inventory_counts_excludes_the_two_record_files(self):
        for stage in MODULE.STAGE_DIRS:
            write(self.root / f"docs/evidence/{stage}/file.json", "{}\n")
        write(self.root / MODULE.FINAL_ACCEPTANCE, "{}\n")
        write(self.root / MODULE.INDEX_JSON, "{}\n")
        inventory = MODULE.stage_inventory(self.root)
        self.assertEqual(inventory["totals"]["files"], len(MODULE.STAGE_DIRS))
        self.assertEqual(sum(stage["files"] for stage in inventory["stages"].values()),
                         inventory["totals"]["files"])
        paths = [entry["path"] for entry in inventory["files"]]
        self.assertNotIn(MODULE.FINAL_ACCEPTANCE, paths)
        self.assertNotIn(MODULE.INDEX_JSON, paths)
        self.assertIn("docs/evidence/P7/file.json", paths)

    def test_missing_stage_directory_refuses(self):
        for stage in MODULE.STAGE_DIRS:
            if stage != "P5":
                write(self.root / f"docs/evidence/{stage}/file.json", "{}\n")
        with self.assertRaises(SystemExit):
            MODULE.stage_inventory(self.root)


class IndexAgreementTests(TreeCase):
    def fixture(self):
        first = write(self.root / "docs/evidence/P1/a.json", "a\n")
        second = write(self.root / "docs/evidence/P1/b.json", "b\n")
        write(self.root / MODULE.INDEX_JSON, json.dumps({
            "entries": [{
                "acceptanceId": "P1-01",
                "evidence": "docs/evidence/P1/a.json",
                "sha256": sha256_file(first),
                "supportingEvidence": [{"path": "docs/evidence/P1/b.json",
                                        "sha256": sha256_file(second)}],
            }],
        }))
        return first, second

    def test_matching_digests_are_recomputed_cleanly(self):
        self.fixture()
        facts, problems = MODULE.index_agreement(self.root)
        self.assertEqual(problems, [])
        self.assertEqual(facts, {"entries": 1, "filesChecked": 2})

    def test_changed_file_is_a_problem(self):
        first, _ = self.fixture()
        write(first, "tampered\n")
        facts, problems = MODULE.index_agreement(self.root)
        self.assertEqual(facts["filesChecked"], 1)
        self.assertEqual(len(problems), 1)
        self.assertIn("no longer matches", problems[0])

    def test_absent_file_is_a_problem(self):
        first, _ = self.fixture()
        first.unlink()
        facts, problems = MODULE.index_agreement(self.root)
        self.assertEqual(len(problems), 1)
        self.assertIn("absent", problems[0])

    def test_entry_without_digest_is_a_problem(self):
        write(self.root / "docs/evidence/P1/a.json", "a\n")
        write(self.root / MODULE.INDEX_JSON, json.dumps({
            "entries": [{"acceptanceId": "P1-01", "evidence": "docs/evidence/P1/a.json"}],
        }))
        facts, problems = MODULE.index_agreement(self.root)
        self.assertEqual(facts["filesChecked"], 0)
        self.assertEqual(len(problems), 1)
        self.assertIn("lacks an evidence path or digest", problems[0])


class DocumentSnapshotTests(unittest.TestCase):
    def test_snapshot_hashes_every_document(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for document in MODULE.DOCUMENT_SNAPSHOT:
                write(root / document, f"{document}\n")
            snapshot, missing = MODULE.document_snapshot(root)
            self.assertEqual(missing, [])
            self.assertEqual(len(snapshot), len(MODULE.DOCUMENT_SNAPSHOT))
            self.assertEqual(snapshot["docs/acceptance.md"], sha256_file(root / "docs/acceptance.md"))

    def test_missing_document_is_reported(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for document in MODULE.DOCUMENT_SNAPSHOT[1:]:
                write(root / document, "{}\n")
            snapshot, missing = MODULE.document_snapshot(root)
            self.assertEqual(missing, [MODULE.DOCUMENT_SNAPSHOT[0]])


class DeliveryPackageTests(TreeCase):
    def build(self, status="passed", release_body="jar-one\n", share_body="export tool\n",
              file_count=2, rebuild_text="steps complete [11/11]\nverdict: passed\n"):
        release = write(self.root / ".local/delivery/release/apphub-api.jar", release_body)
        share = write(self.root / ".local/delivery/share/legacy-export.ts", share_body)
        source = self.root / ".local/delivery/source/source.tar.gz"
        source.parent.mkdir(parents=True, exist_ok=True)
        with tarfile.open(source, "w:gz") as archive:
            for name in ("a.txt", "b.txt")[:file_count]:
                data = name.encode()
                info = tarfile.TarInfo(name)
                info.size = len(data)
                archive.addfile(info, io.BytesIO(data))
        write(self.root / MODULE.REBUILD_VERIFICATION, rebuild_text)
        write(self.root / MODULE.DELIVERY_MANIFEST, json.dumps({
            "status": status,
            "problems": [],
            "checks": [{"id": "sourceTree", "result": "passed"},
                       {"id": "releaseBytes", "result": "passed"}],
            "release": {"version": "0.9.0", "files": [{"path": "apphub-api.jar",
                                                       "sha256": sha256_file(release),
                                                       "bytes": release.stat().st_size}],
                        "sha256sums": {"verified": 1}},
            "share": {"files": [{"path": "share/legacy-export.ts", "group": "importer",
                                 "sha256": sha256_file(share),
                                 "bytes": share.stat().st_size}]},
            "sourceSnapshot": {"file": ".local/delivery/source/source.tar.gz",
                               "sha256": sha256_file(source),
                               "bytes": source.stat().st_size,
                               "fileCount": file_count},
        }))
        return release, share

    def test_clean_package_verifies(self):
        self.build()
        facts, problems = MODULE.delivery_package_facts(self.root)
        self.assertEqual(problems, [])
        self.assertEqual(facts["release"]["verified"], 1)
        self.assertEqual(facts["share"]["verified"], 1)
        self.assertEqual(facts["share"]["groups"], {"importer": 1})
        self.assertTrue(facts["source"]["matches"])
        self.assertTrue(facts["source"]["fileCountMatch"])
        self.assertEqual(facts["rebuildVerification"]["verdictLine"], "verdict: passed")

    def test_tampered_release_file_refuses(self):
        release, _ = self.build()
        write(release, "tampered\n")
        facts, problems = MODULE.delivery_package_facts(self.root)
        self.assertEqual(facts["release"]["verified"], 0)
        self.assertTrue(any("release file" in problem for problem in problems))

    def test_tampered_share_file_refuses(self):
        _, share = self.build()
        write(share, "tampered\n")
        facts, problems = MODULE.delivery_package_facts(self.root)
        self.assertEqual(facts["share"]["verified"], 0)
        self.assertTrue(any("share file" in problem for problem in problems))

    def test_source_member_count_drift_refuses(self):
        self.build(file_count=2)
        manifest_path = self.root / MODULE.DELIVERY_MANIFEST
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        manifest["sourceSnapshot"]["fileCount"] = 3
        write(manifest_path, json.dumps(manifest))
        facts, problems = MODULE.delivery_package_facts(self.root)
        self.assertFalse(facts["source"]["fileCountMatch"])
        self.assertTrue(any("member count" in problem for problem in problems))

    def test_failed_manifest_status_refuses(self):
        self.build(status="failed")
        facts, problems = MODULE.delivery_package_facts(self.root)
        self.assertTrue(any("status is not passed" in problem for problem in problems))

    def test_rebuild_record_without_verdict_refuses(self):
        self.build(rebuild_text="rebuild incomplete\n")
        facts, problems = MODULE.delivery_package_facts(self.root)
        self.assertIsNone(facts["rebuildVerification"]["verdictLine"])
        self.assertTrue(any("verdict: passed" in problem for problem in problems))


class MigrationFactsTests(TreeCase):
    """The delivered migration set stays tamper-evident; migrations added after the delivery
    (e.g. V6) register as postDelivery instead of failing the audit."""

    def build(self, source=("V1__identity_and_audit.sql", "V2__jdbc_sessions.sql"),
              delivered=("V1__identity_and_audit.sql", "V2__jdbc_sessions.sql")):
        directory = self.root / MODULE.MIGRATION_DIR
        digests = {}
        for name in source:
            path = write(directory / name, f"-- {name}\n")
            digests[name] = sha256_file(path)
        write(self.root / MODULE.DELIVERY_MANIFEST, json.dumps({
            "share": {"files": [{"path": f"share/migrations/{name}", "group": "migrations",
                                 "sha256": digests.get(name, "00" * 32)} for name in delivered]},
        }))
        return directory

    def test_later_migration_registers_as_post_delivery(self):
        self.build(source=("V1__identity_and_audit.sql", "V2__jdbc_sessions.sql",
                           "V6__portal_custom_apps_and_interactions.sql"))
        facts, problems = MODULE.migration_facts(self.root)
        self.assertEqual(problems, [])
        self.assertEqual(facts["deliveredCopies"], 2)
        self.assertEqual(facts["matchedDelivery"], 2)
        self.assertEqual(facts["postDelivery"],
                         ["V6__portal_custom_apps_and_interactions.sql"])

    def test_tampered_delivered_migration_refuses(self):
        directory = self.build()
        write(directory / "V1__identity_and_audit.sql", "-- rewritten\n")
        facts, problems = MODULE.migration_facts(self.root)
        self.assertEqual(facts["matchedDelivery"], 1)
        self.assertTrue(any("does not match the delivered copy" in problem
                            for problem in problems))

    def test_delivered_migration_absent_from_source_refuses(self):
        self.build(source=("V1__identity_and_audit.sql",))
        _, problems = MODULE.migration_facts(self.root)
        self.assertTrue(any("V2__jdbc_sessions.sql is absent from the source tree" in problem
                            for problem in problems))

    def test_manifest_without_migrations_refuses(self):
        self.build(delivered=())
        _, problems = MODULE.migration_facts(self.root)
        self.assertTrue(any("lists no migrations" in problem for problem in problems))


class CheckerStepTests(TreeCase):
    def test_openapi_structure_parses_the_pass_line(self):
        stub = StubRunner(stdout="PASS structural checks: 60 operations, 30 paths, 111 schemas\n")
        with mock.patch.object(MODULE, "run_command", stub):
            fact, problems = MODULE.run_openapi_structure(self.root)
        self.assertEqual(problems, [])
        self.assertEqual((fact["operations"], fact["paths"], fact["schemas"]), (60, 30, 111))
        self.assertEqual(fact["exitCode"], 0)

    def test_openapi_structure_refuses_without_the_pass_line(self):
        stub = StubRunner(stdout="INVALID: something went wrong\n", returncode=1)
        with mock.patch.object(MODULE, "run_command", stub):
            fact, problems = MODULE.run_openapi_structure(self.root)
        self.assertEqual(len(problems), 2)
        self.assertTrue(any("structural PASS line" in problem for problem in problems))

    def test_checker_json_clean_pass(self):
        stub = StubRunner(report={"status": "passed", "problems": [], "files": 7})
        with mock.patch.object(MODULE, "run_command", stub):
            fact, problems = MODULE.run_checker_json("deployConfigCheck",
                                                     "tools/check-deploy-config.py",
                                                     self.root, "deploy-config")
        self.assertEqual(problems, [])
        self.assertEqual(fact["reportStatus"], "passed")
        self.assertEqual(fact["reportProblems"], [])

    def test_checker_json_failed_report_refuses(self):
        stub = StubRunner(report={"status": "failed", "problems": ["broken"]})
        with mock.patch.object(MODULE, "run_command", stub):
            _, problems = MODULE.run_checker_json("monitoringConfigCheck",
                                                  "tools/check-monitoring-config.py",
                                                  self.root, "monitoring-config")
        self.assertEqual(len(problems), 1)
        self.assertIn("not a clean pass", problems[0])

    def test_checker_json_missing_report_refuses(self):
        stub = StubRunner(report=None)
        with mock.patch.object(MODULE, "run_command", stub):
            _, problems = MODULE.run_checker_json("cutoverPlanCheck", "tools/check-cutover-plan.py",
                                                  self.root, "cutover-plan")
        self.assertEqual(len(problems), 1)
        self.assertIn("was not written", problems[0])

    def test_ci_workflow_digest_equals_manifest(self):
        workflow = write(self.root / MODULE.CI_WORKFLOW, "name: ci\n")
        write(self.root / MODULE.DELIVERY_MANIFEST, json.dumps(
            {"ciArtifacts": {"workflowSha256": sha256_file(workflow)}}))
        stub = StubRunner(stdout='{"status": "passed", "jobs": 5}\n')
        with mock.patch.object(MODULE, "run_command", stub):
            fact, problems = MODULE.run_ci_workflow(self.root)
        self.assertEqual(problems, [])
        self.assertTrue(fact["matchesManifest"])
        self.assertEqual(fact["jobs"], 5)

    def test_ci_workflow_digest_mismatch_refuses(self):
        write(self.root / MODULE.CI_WORKFLOW, "name: ci\n")
        write(self.root / MODULE.DELIVERY_MANIFEST, json.dumps(
            {"ciArtifacts": {"workflowSha256": "00" * 32}}))
        stub = StubRunner(stdout='{"status": "passed", "jobs": 5}\n')
        with mock.patch.object(MODULE, "run_command", stub):
            _, problems = MODULE.run_ci_workflow(self.root)
        self.assertTrue(any("no longer matches the delivery manifest" in problem
                            for problem in problems))

    def test_ci_workflow_self_check_must_report_passed(self):
        write(self.root / MODULE.CI_WORKFLOW, "name: ci\n")
        write(self.root / MODULE.DELIVERY_MANIFEST, json.dumps(
            {"ciArtifacts": {"workflowSha256": sha256_file(self.root / MODULE.CI_WORKFLOW)}}))
        stub = StubRunner(stdout="all good\n")
        with mock.patch.object(MODULE, "run_command", stub):
            _, problems = MODULE.run_ci_workflow(self.root)
        self.assertTrue(any("did not report status passed" in problem for problem in problems))


class RetestTests(TreeCase):
    GREEN = "import unittest\nclass Green(unittest.TestCase):\n    def test_ok(self):\n        self.assertTrue(True)\n"
    RED = "import unittest\nclass Red(unittest.TestCase):\n    def test_bad(self):\n        self.assertTrue(False)\n"
    BROKEN = "raise RuntimeError('boom')\n"

    def test_green_suite_passes_with_counts(self):
        write(self.root / "tools/test_green.py", self.GREEN)
        fact = MODULE.run_test_suite("tools/test_green.py")
        self.assertTrue(fact["passed"])
        self.assertEqual((fact["tests"], fact["failures"], fact["errors"], fact["skipped"]),
                         (1, 0, 0, 0))

    def test_failing_suite_is_recorded(self):
        write(self.root / "tools/test_red.py", self.RED)
        fact = MODULE.run_test_suite("tools/test_red.py")
        self.assertFalse(fact["passed"])
        self.assertEqual(fact["failures"], 1)

    def test_broken_suite_records_a_load_error(self):
        write(self.root / "tools/test_broken.py", self.BROKEN)
        fact = MODULE.run_test_suite("tools/test_broken.py")
        self.assertFalse(fact["passed"])
        self.assertIn("RuntimeError", fact["loadError"])

    def test_missing_suite_is_a_problem(self):
        facts, problems = MODULE.retest_group_facts("security", ("tools/test_absent.py",),
                                                    self.root)
        self.assertEqual(len(problems), 1)
        self.assertIn("is absent", problems[0])
        self.assertEqual(facts[0]["loadError"], "suite file is absent")


class EvidenceWriterTests(TreeCase):
    def test_refuses_when_verify_step_is_not_a_clean_pass(self):
        MODULE.save_step("verify", make_verify_payload(verdict="refused"))
        self.assertEqual(MODULE.evidence(), 1)
        self.assertFalse((self.root / MODULE.FINAL_ACCEPTANCE).exists())

    def test_missing_verify_step_refuses(self):
        with self.assertRaises(SystemExit):
            MODULE.evidence()

    def test_writes_the_record_with_empty_human_fields(self):
        MODULE.save_step("verify", make_verify_payload())
        self.assertEqual(MODULE.evidence(), 0)
        record_path = self.root / MODULE.FINAL_ACCEPTANCE
        record = json.loads(record_path.read_text(encoding="utf-8"))
        self.assertEqual(record["verdict"], "pass")
        self.assertEqual(record["acceptanceId"], MODULE.AUDIT_ID)
        self.assertEqual(record["checks"][0],
                         {"name": MODULE.REQUIRED_CHECKS[0], "passed": True})
        self.assertEqual(record["humanReview"], MODULE.HUMAN_REVIEW_TEMPLATE)
        self.assertIsNone(record["humanReview"]["reviewer"])
        self.assertIsNone(record["humanReview"]["decision"])
        self.assertIsNone(record["humanApproval"])
        self.assertIsNone(record["externalAcceptance"])
        self.assertTrue(record["notCovered"])
        self.assertFalse(record["boundaries"]["productionTouched"])
        self.assertFalse(record["boundaries"]["cutoverExecuted"])
        self.assertEqual(record["reproduce"]["verifyStep"],
                         f"{MODULE.STATE_NAME}/steps/verify.json")
        step = json.loads((self.state / "steps" / "evidence.json").read_text(encoding="utf-8"))
        self.assertEqual(step["sha256"], sha256_file(record_path))
        self.assertEqual(step["path"], MODULE.FINAL_ACCEPTANCE)


class IndexRefreshTests(TreeCase):
    def prepare(self, verify=None, evidence_sha="auto", record_body=None):
        matrix = MODULE.acceptance_matrix(
            [synthetic_row("P0-01", ["E/P0/a.json"], "passed-automated"),
             synthetic_row("P2-04", ["E/P2/export-inventory.json"], "pending")])
        payload = make_verify_payload(pending_rows=("P2-04",))
        payload["facts"]["acceptanceMatrix"] = matrix
        MODULE.save_step("verify", verify or payload)
        record_path = self.root / MODULE.FINAL_ACCEPTANCE
        write(record_path, record_body or json.dumps({"verdict": "pass"}))
        MODULE.save_step("evidence", {"id": MODULE.AUDIT_ID, "step": "evidence",
                                      "verdict": "pass",
                                      "sha256": (sha256_file(record_path)
                                                 if evidence_sha == "auto" else evidence_sha)})
        write(self.root / MODULE.INDEX_JSON,
              json.dumps(make_index_fixture(), indent=2) + "\n")
        self.expected_matrix = matrix
        return record_path

    def test_refuses_when_verify_step_is_not_a_clean_pass(self):
        record = self.prepare(verify=make_verify_payload(verdict="refused"))
        before = (self.root / MODULE.INDEX_JSON).read_text(encoding="utf-8")
        self.assertEqual(MODULE.refresh_index(), 1)
        self.assertEqual((self.root / MODULE.INDEX_JSON).read_text(encoding="utf-8"), before)
        self.assertTrue(record.exists())

    def test_refuses_when_evidence_step_is_missing(self):
        MODULE.save_step("verify", make_verify_payload())
        with self.assertRaises(SystemExit):
            MODULE.refresh_index()

    def test_refuses_when_the_record_changed_after_the_evidence_step(self):
        self.prepare(evidence_sha="f" * 64)
        before = (self.root / MODULE.INDEX_JSON).read_text(encoding="utf-8")
        self.assertEqual(MODULE.refresh_index(), 1)
        self.assertEqual((self.root / MODULE.INDEX_JSON).read_text(encoding="utf-8"), before)

    def test_refreshes_matrix_checksums_and_the_audit_section(self):
        record_path = self.prepare()
        digest = sha256_file(record_path)
        self.assertEqual(MODULE.refresh_index(), 0)
        index_path = self.root / MODULE.INDEX_JSON
        index = json.loads(index_path.read_text(encoding="utf-8"))

        original_order = list(make_index_fixture())
        self.assertEqual(list(index)[:len(original_order)], original_order)
        self.assertEqual(list(index)[-1], "finalAudit")
        self.assertIn("documentUpdateHistory", list(index))

        self.assertEqual([entry["reason"] for entry in index["documentUpdateHistory"]],
                         [OLD_DOCUMENT_UPDATE["reason"]])
        self.assertEqual(index["documentUpdate"]["remainingGates"], ["P2-04"])
        self.assertIn("P7-08", index["documentUpdate"]["reason"])
        self.assertEqual(index["matrixSummary"]["pending"], 1)
        self.assertEqual(index["matrixSummary"]["passedAutomated"], 1)
        self.assertEqual(index["matrixSummary"]["byStage"], self.expected_matrix["byStage"])
        self.assertEqual(index["entries"], [{"acceptanceId": "P0-01",
                                             "status": "implementation-reviewed"}])
        self.assertIn("P2-04", index["scope"])
        self.assertIn(MODULE.AUDIT_ID, index["scope"])

        final_audit = index["finalAudit"]
        self.assertEqual(final_audit["evidenceSha256"], digest)
        self.assertEqual(final_audit["evidence"], MODULE.FINAL_ACCEPTANCE)
        self.assertEqual(final_audit["verdict"], "pass")
        self.assertEqual(final_audit["previousMatrixSummary"], OLD_MATRIX_SUMMARY)
        self.assertEqual(final_audit["documentUpdateHistoryCount"], 1)
        self.assertIsNone(final_audit["humanReview"]["reviewer"])
        self.assertIsNone(final_audit["humanApproval"])
        self.assertIsNone(final_audit["externalAcceptance"])
        self.assertEqual(final_audit["evidenceChecksums"],
                         {"docs/evidence/P0/a.json": "bb" * 32})
        self.assertEqual(final_audit["acceptanceCounts"]["pendingRows"], ["P2-04"])
        self.assertEqual(index["documentChecksums"],
                         {document: "cc" * 32 for document in MODULE.INDEX_DOCUMENT_CHECKS})
        self.assertEqual(index["additionalDocumentChecksums"],
                         {document: "cc" * 32 for document in MODULE.INDEX_ADDITIONAL_DOCUMENTS})

        step = json.loads((self.state / "steps" / "index.json").read_text(encoding="utf-8"))
        self.assertEqual(step["sha256"], sha256_file(index_path))
        self.assertEqual(step["evidenceSha256"], digest)
        self.assertEqual(step["documentUpdateHistoryCount"], 1)


class RunSequencingTests(unittest.TestCase):
    def test_run_stops_when_verify_fails(self):
        with mock.patch.object(MODULE, "verify", return_value=1), \
                mock.patch.object(MODULE, "evidence") as evidence_mock, \
                mock.patch.object(MODULE, "refresh_index") as index_mock:
            self.assertEqual(MODULE.run(), 1)
            evidence_mock.assert_not_called()
            index_mock.assert_not_called()

    def test_run_stops_when_evidence_fails(self):
        with mock.patch.object(MODULE, "verify", return_value=0), \
                mock.patch.object(MODULE, "evidence", return_value=1), \
                mock.patch.object(MODULE, "refresh_index") as index_mock:
            self.assertEqual(MODULE.run(), 1)
            index_mock.assert_not_called()

    def test_run_completes_all_three_steps(self):
        with mock.patch.object(MODULE, "verify", return_value=0) as verify_mock, \
                mock.patch.object(MODULE, "evidence", return_value=0) as evidence_mock, \
                mock.patch.object(MODULE, "refresh_index", return_value=0) as index_mock:
            self.assertEqual(MODULE.run(), 0)
            verify_mock.assert_called_once()
            evidence_mock.assert_called_once()
            index_mock.assert_called_once()


class WiringPinTests(unittest.TestCase):
    """Cheap pins catching list drift (typos, renamed files) before a real run."""

    def test_required_checks_are_unique_and_cover_every_group(self):
        self.assertEqual(len(MODULE.REQUIRED_CHECKS), 23)
        self.assertEqual(len(set(MODULE.REQUIRED_CHECKS)), 23)
        for name in MODULE.RETEST_CHECK_NAMES.values():
            self.assertIn(name, MODULE.REQUIRED_CHECKS)
        for name, _, _, _ in MODULE.CHECKER_STEPS:
            self.assertIn(name, MODULE.REQUIRED_CHECKS)
        self.assertEqual(list(MODULE.RETEST_GROUPS),
                         ["security", "recovery", "writeFaceBoundary"])

    def test_pinned_files_exist_in_the_repository(self):
        for suite_paths in MODULE.RETEST_GROUPS.values():
            for relative in suite_paths:
                self.assertTrue((REPO / relative).is_file(), relative)
        for _, script, _, _ in MODULE.CHECKER_STEPS:
            self.assertTrue((REPO / script).is_file(), script)
        for name, _, _ in MODULE.P7_CHAIN:
            self.assertTrue((REPO / MODULE.EVIDENCE_DIR / "P7" / name).is_file(), name)
        for document in MODULE.DOCUMENT_SNAPSHOT:
            self.assertTrue((REPO / document).is_file(), document)
        for promised, variant in MODULE.REHEARSAL_VARIANTS.items():
            self.assertTrue((REPO / variant["variant"]).is_file(), promised)
            self.assertTrue(variant["reason"])
        self.assertTrue((REPO / MODULE.ACCEPTANCE_MD).is_file())
        self.assertTrue((REPO / MODULE.DELIVERY_MANIFEST).is_file())
        self.assertTrue((REPO / MODULE.CI_WORKFLOW).is_file())

    def test_record_files_and_human_template_stay_empty(self):
        self.assertEqual(MODULE.EVIDENCE_RECORDS,
                         (MODULE.FINAL_ACCEPTANCE, MODULE.INDEX_JSON))
        self.assertNotIn(MODULE.FINAL_ACCEPTANCE, MODULE.REHEARSAL_VARIANTS)
        self.assertEqual(MODULE.HUMAN_REVIEW_TEMPLATE["reviewer"], None)
        self.assertEqual(MODULE.HUMAN_REVIEW_TEMPLATE["decision"], None)
        self.assertEqual(MODULE.HUMAN_REVIEW_TEMPLATE["recordedAt"], None)


class RealTreeTests(unittest.TestCase):
    """Pure real-tree checks: no subprocess, no writes; the heavy end-to-end run is p708-run."""

    def test_acceptance_matrix_has_the_frozen_shape(self):
        rows = MODULE.parse_acceptance((REPO / MODULE.ACCEPTANCE_MD).read_text(encoding="utf-8"))
        matrix = MODULE.acceptance_matrix(rows)
        self.assertEqual(matrix["total"], 63)
        self.assertEqual(set(matrix["byStage"]), set(MODULE.STAGE_DIRS))
        # P2-04 was approved and executed on 2026-09-17 (passed-automated); P3-09 stays the
        # one row held back by explicit user instruction.
        pending = set(matrix["pendingRows"])
        self.assertEqual(pending, {"P3-09"})

    def test_every_promised_evidence_path_resolves(self):
        rows = MODULE.parse_acceptance((REPO / MODULE.ACCEPTANCE_MD).read_text(encoding="utf-8"))
        items, problems = MODULE.resolve_promised_evidence(rows, REPO)
        self.assertEqual(problems, [])
        counts = MODULE.resolution_summary(items)
        self.assertEqual(counts.get("rehearsal-variant"), 2)
        self.assertEqual(counts.get("self-produced"), 2)
        self.assertEqual(counts.get("pending-absent"), 1)
        self.assertNotIn("missing", counts)

    def test_index_agreement_recomputes_cleanly(self):
        facts, problems = MODULE.index_agreement(REPO)
        self.assertEqual(problems, [])
        self.assertGreater(facts["filesChecked"], 0)

    def test_stage_inventory_totals_are_internally_consistent(self):
        inventory = MODULE.stage_inventory(REPO)
        self.assertEqual(set(inventory["stages"]), set(MODULE.STAGE_DIRS))
        self.assertEqual(inventory["totals"]["files"], len(inventory["files"]))
        self.assertEqual(inventory["totals"]["bytes"],
                         sum(entry["bytes"] for entry in inventory["files"]))
        self.assertEqual(inventory["totals"]["files"],
                         sum(stage["files"] for stage in inventory["stages"].values()))


if __name__ == "__main__":
    unittest.main()
