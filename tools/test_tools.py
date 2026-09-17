import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import urllib.request
import xml.etree.ElementTree as ET


TOOLS = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("pull_image", TOOLS / "pull-image.py")
pull_image = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pull_image)


class RedirectTests(unittest.TestCase):
    def redirect(self, target):
        request = urllib.request.Request("https://registry.example/blob", headers={"Authorization": "Bearer test-token", "Accept": "application/json"})
        return pull_image.SafeRedirectHandler().redirect_request(request, None, 302, "Found", {}, target)

    def test_cross_host_strips_token(self):
        result = self.redirect("https://cdn.example/blob")
        self.assertIsNone(result.get_header("Authorization"))
        self.assertEqual(result.get_header("Accept"), "application/json")

    def test_same_host_preserves_token(self):
        self.assertEqual(self.redirect("https://registry.example/next").get_header("Authorization"), "Bearer test-token")

    def test_downgrade_is_rejected(self):
        with self.assertRaises(RuntimeError):
            self.redirect("http://registry.example/blob")


class EvidenceTests(unittest.TestCase):
    def collect(self, failure=False, missing=False):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            report = root / "TEST-example.xml"
            if not missing:
                report.write_text('<testsuite name="sample" tests="1" failures="' + str(int(failure)) + '" errors="0" skipped="0">'
                                 '<properties><property name="secret" value="PRIVATE-MARKER"/></properties>'
                                 '<testcase name="example" classname="ExampleTest" time="0.1">'
                                 + ('<failure message="PRIVATE-MARKER">PRIVATE-MARKER</failure>' if failure else '')
                                 + '</testcase><system-out>PRIVATE-MARKER</system-out><system-err>PRIVATE-MARKER</system-err></testsuite>')
            output = root / "results" / "sanitized.xml"
            result = subprocess.run([sys.executable, str(TOOLS / "collect-test-evidence.py"), str(root),
                                     "--output", str(output), "--environment", "isolated-test"], capture_output=True, text=True)
            content = output.read_text() if output.exists() else None
            manifest = json.loads(output.with_suffix(".json").read_text()) if output.exists() else None
            return result, content, manifest

    def test_success_redacts_properties_and_output(self):
        result, content, manifest = self.collect()
        self.assertEqual(result.returncode, 0)
        self.assertNotIn("PRIVATE-MARKER", content)
        self.assertNotIn("PRIVATE-MARKER", json.dumps(manifest))
        self.assertEqual(manifest["status"], "passed")
        self.assertEqual(manifest["totals"]["tests"], 1)
        self.assertEqual(len(ET.fromstring(content).findall("testsuite/testcase")), 1)

    def test_failure_is_preserved_without_stack_or_message(self):
        result, content, manifest = self.collect(failure=True)
        self.assertEqual(result.returncode, 1)
        self.assertNotIn("PRIVATE-MARKER", content)
        self.assertIsNotNone(ET.fromstring(content).find("testsuite/testcase/failure"))
        self.assertEqual(manifest["status"], "not-passed")

    def test_missing_reports_cannot_pass(self):
        result, content, manifest = self.collect(missing=True)
        self.assertEqual(result.returncode, 1)
        self.assertIsNone(content)
        self.assertIsNone(manifest)

    def test_suite_selection_includes_only_requested_classes(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for name in ("FirstTest", "SecondTest", "ThirdTest"):
                (root / f"TEST-{name}.xml").write_text(
                    f'<testsuite name="{name}" tests="1" failures="0" errors="0" skipped="0">'
                    f'<testcase name="example" classname="{name}"/></testsuite>')
            output = root / "selected.xml"
            result = subprocess.run([sys.executable, str(TOOLS / "collect-test-evidence.py"), str(root),
                                     "--output", str(output), "--environment", "isolated-test",
                                     "--suite", "FirstTest", "--suite", "ThirdTest"], capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual([suite.get("name") for suite in ET.parse(output).getroot()], ["FirstTest", "ThirdTest"])
            manifest = json.loads(output.with_suffix(".json").read_text())
            self.assertEqual(manifest["totals"]["tests"], 2)
            self.assertEqual(manifest["selectedSuites"], ["FirstTest", "ThirdTest"])
            self.assertEqual([report["file"] for report in manifest["reports"]], ["TEST-FirstTest.xml", "TEST-ThirdTest.xml"])

    def test_missing_requested_suite_cannot_pass(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "TEST-present.xml").write_text(
                '<testsuite name="PresentTest" tests="1" failures="0" errors="0" skipped="0">'
                '<testcase name="example" classname="PresentTest"/></testsuite>')
            output = root / "selected.xml"
            result = subprocess.run([sys.executable, str(TOOLS / "collect-test-evidence.py"), str(root),
                                     "--output", str(output), "--environment", "isolated-test",
                                     "--suite", "PresentTest", "--suite", "MissingTest"], capture_output=True, text=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("Requested JUnit suites are missing", result.stderr)
            self.assertFalse(output.exists())
            self.assertFalse(output.with_suffix(".json").exists())

    def test_vitest_testsuites_root_is_supported_and_filtered(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "TEST-frontend.xml").write_text(
                '<testsuites name="vitest tests" tests="3" failures="0" errors="0">'
                '<testsuite name="src/api/client.test.ts" tests="2" failures="0" errors="0" skipped="0">'
                '<testcase name="first" classname="src/api/client.test.ts" time="0.01"/>'
                '<testcase name="second" classname="src/api/client.test.ts" time="0.02"/>'
                '<system-out>PRIVATE-MARKER</system-out></testsuite>'
                '<testsuite name="src/api/session.test.ts" tests="1" failures="0" errors="0" skipped="0">'
                '<testcase name="third" classname="src/api/session.test.ts" time="0.03"/></testsuite>'
                '</testsuites>')
            output = root / "collected.xml"
            result = subprocess.run([sys.executable, str(TOOLS / "collect-test-evidence.py"), str(root),
                                     "--output", str(output), "--environment", "isolated-test",
                                     "--suite", "src/api/client.test.ts"], capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            content = output.read_text()
            self.assertNotIn("PRIVATE-MARKER", content)
            self.assertEqual([suite.get("name") for suite in ET.parse(output).getroot()], ["src/api/client.test.ts"])
            manifest = json.loads(output.with_suffix(".json").read_text())
            self.assertEqual(manifest["totals"]["tests"], 2)
            self.assertEqual([report["file"] for report in manifest["reports"]], ["TEST-frontend.xml"])

    def test_vitest_inconsistent_suite_counts_cannot_pass(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "TEST-frontend.xml").write_text(
                '<testsuites><testsuite name="src/api/client.test.ts" tests="2" failures="0" errors="0" skipped="0">'
                '<testcase name="only-one" classname="src/api/client.test.ts"/></testsuite></testsuites>')
            output = root / "collected.xml"
            result = subprocess.run([sys.executable, str(TOOLS / "collect-test-evidence.py"), str(root),
                                     "--output", str(output), "--environment", "isolated-test"], capture_output=True, text=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("counts do not match", result.stderr)
            self.assertFalse(output.exists())

    def test_vitest_root_without_testsuites_cannot_pass(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "TEST-empty.xml").write_text('<testsuites name="vitest tests" tests="0" failures="0"/>')
            output = root / "collected.xml"
            result = subprocess.run([sys.executable, str(TOOLS / "collect-test-evidence.py"), str(root),
                                     "--output", str(output), "--environment", "isolated-test"], capture_output=True, text=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("no testsuite entries", result.stderr)
            self.assertFalse(output.exists())

    def test_duplicate_suite_across_reports_cannot_pass(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for run in ("first", "second"):
                (root / f"TEST-{run}.xml").write_text(
                    '<testsuite name="SameTest" tests="1" failures="0" errors="0" skipped="0">'
                    '<testcase name="example" classname="SameTest"/></testsuite>')
            output = root / "collected.xml"
            result = subprocess.run([sys.executable, str(TOOLS / "collect-test-evidence.py"), str(root),
                                     "--output", str(output), "--environment", "isolated-test"],
                                    capture_output=True, text=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("Duplicate JUnit suite", result.stderr)
            self.assertFalse(output.exists())

    def test_mismatched_or_empty_counts_cannot_pass(self):
        for tests, case in ((1, '<testcase name="bad"><failure>PRIVATE-MARKER</failure></testcase>'), (1, ''), (0, '')):
            with self.subTest(tests=tests, case=case), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                (root / 'TEST-invalid.xml').write_text(f'<testsuite tests="{tests}" failures="0" errors="0" skipped="0">{case}</testsuite>')
                output = root / 'sanitized.xml'
                result = subprocess.run([sys.executable, str(TOOLS / 'collect-test-evidence.py'), str(root),
                                         '--output', str(output), '--environment', 'isolated-test'], capture_output=True, text=True)
                self.assertNotEqual(result.returncode, 0)
                self.assertNotIn('PRIVATE-MARKER', result.stdout + result.stderr)
                if output.with_suffix('.json').exists():
                    self.assertEqual(json.loads(output.with_suffix('.json').read_text())['status'], 'not-passed')


if __name__ == "__main__":
    unittest.main()
