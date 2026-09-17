import importlib.util
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

TOOLS = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("verify_ci_gates", TOOLS / "verify-ci-gates.py")
verify_ci_gates = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verify_ci_gates)

CI_WORKFLOW = TOOLS.parent / ".github" / "workflows" / "ci.yml"


def run(*arguments):
    return subprocess.run([sys.executable, str(TOOLS / "verify-ci-gates.py"), *map(str, arguments)],
                          capture_output=True, text=True)


def surefire(name, tests, extra=""):
    cases = "".join(f'<testcase name="case-{index}" classname="{name}"/>' for index in range(tests))
    return f'<testsuite name="{name}" tests="{tests}" failures="0" errors="0" skipped="0">{cases}{extra}</testsuite>'


class BackendVerificationTests(unittest.TestCase):
    def test_exact_inventory_passes_and_reports_totals(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "TEST-SampleMySqlTest.xml").write_text(surefire("dev.apphub.core.SampleMySqlTest", 2))
            (root / "TEST-OtherTest.xml").write_text(surefire("dev.apphub.core.OtherTest", 1))
            result = run("backend", "--surefire-dir", root, "--expected-reports", 2,
                         "--expected-tests", 3, "--require-suite", "dev.apphub.core.SampleMySqlTest")
            self.assertEqual(result.returncode, 0, result.stderr)
            summary = json.loads(result.stdout)
            self.assertEqual(summary["status"], "passed")
            self.assertEqual(summary["tests"], 3)

    def test_drifted_test_count_is_refused(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "TEST-Only.xml").write_text(surefire("dev.apphub.core.OnlyTest", 1))
            result = run("backend", "--surefire-dir", root, "--expected-reports", 1, "--expected-tests", 2)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("REFUSING CI PASS", result.stderr)
            self.assertIn("expected 2 backend tests", result.stderr)

    def test_skipped_test_is_refused(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "TEST-Skip.xml").write_text(
                '<testsuite name="dev.apphub.core.SkipTest" tests="1" failures="0" errors="0" skipped="1">'
                '<testcase name="case-1" classname="dev.apphub.core.SkipTest"><skipped/></testcase></testsuite>')
            result = run("backend", "--surefire-dir", root, "--expected-reports", 1, "--expected-tests", 1)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("not clean", result.stderr)

    def test_tampered_attribute_counts_are_refused(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "TEST-Tampered.xml").write_text(
                '<testsuite name="dev.apphub.core.TamperedTest" tests="2" failures="0" errors="0" skipped="0">'
                '<testcase name="case-1" classname="dev.apphub.core.TamperedTest"/></testsuite>')
            result = run("backend", "--surefire-dir", root, "--expected-reports", 1, "--expected-tests", 1)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("do not match test outcomes", result.stderr)

    def test_missing_required_suite_is_refused(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "TEST-Present.xml").write_text(surefire("dev.apphub.core.PresentTest", 1))
            result = run("backend", "--surefire-dir", root, "--expected-reports", 1, "--expected-tests", 1,
                         "--require-suite", "dev.apphub.core.MissingMySqlTest")
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("required suites missing", result.stderr)


class JunitVerificationTests(unittest.TestCase):
    def write_vitest(self, root, skipped=False):
        (root / "TEST-frontend.xml").write_text(
            '<testsuites name="vitest tests" tests="3" failures="0" errors="0">'
            '<testsuite name="src/api/client.test.ts" tests="2" failures="0" errors="0" skipped="' + ("1" if skipped else "0") + '">'
            '<testcase name="first" classname="src/api/client.test.ts"/>'
            f'<testcase name="second" classname="src/api/client.test.ts">{"<skipped/>" if skipped else ""}</testcase>'
            '</testsuite>'
            '<testsuite name="src/api/session.test.ts" tests="1" failures="0" errors="0" skipped="0">'
            '<testcase name="third" classname="src/api/session.test.ts"/></testsuite></testsuites>')
        return root / "TEST-frontend.xml"

    def test_frontend_exact_counts_pass_and_drift_is_refused(self):
        with tempfile.TemporaryDirectory() as directory:
            junit = self.write_vitest(Path(directory))
            passed = run("frontend", "--junit", junit, "--expected-suites", 2, "--expected-tests", 3)
            self.assertEqual(passed.returncode, 0, passed.stderr)
            drifted = run("frontend", "--junit", junit, "--expected-tests", 4)
            self.assertNotEqual(drifted.returncode, 0)
            self.assertIn("expected 4 frontend tests", drifted.stderr)

    def test_frontend_skips_are_refused(self):
        with tempfile.TemporaryDirectory() as directory:
            junit = self.write_vitest(Path(directory), skipped=True)
            result = run("frontend", "--junit", junit, "--expected-tests", 3)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("not clean", result.stderr)

    def test_missing_e2e_artifact_cannot_pass(self):
        with tempfile.TemporaryDirectory() as directory:
            result = run("e2e", "--junit", Path(directory) / "absent.xml", "--expected-tests", 6)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("does not exist", result.stderr)


class WorkflowVerificationTests(unittest.TestCase):
    def test_checked_in_workflow_keeps_every_required_gate(self):
        result = run("workflow", "--file", CI_WORKFLOW)
        self.assertEqual(result.returncode, 0, result.stderr)
        summary = json.loads(result.stdout)
        self.assertEqual(summary["jobs"], ["backend", "frontend", "contracts", "e2e", "gate"])

    def test_removed_preflight_step_is_refused(self):
        with tempfile.TemporaryDirectory() as directory:
            tampered = Path(directory) / "ci.yml"
            tampered.write_text(CI_WORKFLOW.read_text().replace("Docker preflight", "Something else"))
            result = run("workflow", "--file", tampered)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("lost required step", result.stderr)

    def test_continue_on_error_is_refused(self):
        with tempfile.TemporaryDirectory() as directory:
            tampered = Path(directory) / "ci.yml"
            tampered.write_text(CI_WORKFLOW.read_text().replace(
                "  gate:\n", "  gate:\n    continue-on-error: true\n", 1))
            result = run("workflow", "--file", tampered)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("continue-on-error", result.stderr)


class NeedsVerificationTests(unittest.TestCase):
    def payload(self, **results):
        return json.dumps({name: {"result": result} for name, result in results.items()})

    def test_all_success_passes(self):
        result = run("needs", "--env-json", self.payload(backend="success", frontend="success",
                                                         contracts="success", e2e="success"))
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_failed_or_missing_job_is_refused(self):
        refused = run("needs", "--env-json", self.payload(backend="success", frontend="failure",
                                                          contracts="success", e2e="skipped"))
        self.assertNotEqual(refused.returncode, 0)
        self.assertIn("frontend=failure", refused.stderr)
        self.assertIn("e2e=skipped", refused.stderr)
        incomplete = run("needs", "--env-json", self.payload(backend="success"))
        self.assertNotEqual(incomplete.returncode, 0)
        self.assertIn("no result for", incomplete.stderr)


if __name__ == "__main__":
    unittest.main()
