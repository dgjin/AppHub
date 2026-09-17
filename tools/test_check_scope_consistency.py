#!/usr/bin/env python3
"""Negative-fixture tests for tools/check-scope-consistency.py (P7-07).

Run: python3 -B tools/test_check_scope_consistency.py

Every case copies the checker's declared inputs (documents, contract, backend
refusal sources, frontend sources, evidence files; the input list is read from
the checker's own constants so the two cannot drift apart) into a temporary
repository, injects exactly one violation and asserts the checker exits
non-zero with a meaningful message. The last case runs the checker against the
real repository root. Nothing outside the temporary directories is touched.
"""

import hashlib
import importlib.util
import json
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.dont_write_bytecode = True

TOOLS = Path(__file__).resolve().parent
REPO = TOOLS.parent
CHECKER = TOOLS / "check-scope-consistency.py"


def load_checker():
    spec = importlib.util.spec_from_file_location("check_scope_consistency", CHECKER)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


CHECK = load_checker()
INPUT_FILES = tuple(
    dict.fromkeys(
        (
            CHECK.DOC_STATEMENT,
            CHECK.DOC_CUTOVER,
            CHECK.DOC_USER_GUIDE,
            CHECK.DOC_HTTP_API,
            CHECK.DOC_ACCEPTANCE,
            CHECK.API_SPEC,
            *CHECK.BACKEND_REFUSALS,
            *(path for path, _ in CHECK.FRONTEND_DISCLOSURES),
            CHECK.EVIDENCE_P4,
            CHECK.EVIDENCE_P5,
            CHECK.EVIDENCE_P7_06,
        )
    )
)


def build_fixture(container: Path) -> Path:
    root = container / "repo"
    for relative in INPUT_FILES:
        target = root / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(REPO / relative, target)
    shutil.copytree(
        REPO / CHECK.FRONTEND_SOURCE_ROOT,
        root / CHECK.FRONTEND_SOURCE_ROOT,
        dirs_exist_ok=True,
    )
    return root


class ScopeConsistencyCheckTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls._baseline_tmp = tempfile.TemporaryDirectory()
        cls.baseline = build_fixture(Path(cls._baseline_tmp.name))

    @classmethod
    def tearDownClass(cls):
        cls._baseline_tmp.cleanup()

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name) / "repo"
        shutil.copytree(self.baseline, self.root)

    def tearDown(self):
        self._tmp.cleanup()

    def run_checker(self, *extra):
        return subprocess.run(
            [sys.executable, "-B", str(CHECKER), "--root", str(self.root), *extra],
            capture_output=True,
            text=True,
            check=False,
        )

    def mutate(self, relative, old, new):
        """Replace every occurrence of the anchor with the violation."""
        path = self.root / relative
        text = path.read_text(encoding="utf-8")
        self.assertIn(old, text, f"fixture is missing the anchor to replace in {relative}")
        path.write_text(text.replace(old, new), encoding="utf-8")

    def mutate_json(self, relative, mutate_fn):
        path = self.root / relative
        payload = json.loads(path.read_text(encoding="utf-8"))
        mutate_fn(payload)
        path.write_text(json.dumps(payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")

    def assert_rejected(self, keyword):
        result = self.run_checker()
        self.assertEqual(result.returncode, 1, f"checker unexpectedly passed:\n{result.stdout}")
        self.assertIn(keyword, result.stdout)

    def test_baseline_passes(self):
        result = self.run_checker()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("scope-consistency check passed", result.stdout)
        self.assertIn("excluded capabilities: 6", result.stdout)

    def test_json_report_written(self):
        report_path = Path(self._tmp.name) / "report.json"
        result = self.run_checker("--json", str(report_path))
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        report = json.loads(report_path.read_text(encoding="utf-8"))
        self.assertEqual(report["id"], "P7-07")
        self.assertEqual(report["status"], "passed")
        self.assertEqual(report["problems"], [])
        self.assertEqual(len(report["capabilities"]), 6)
        self.assertTrue(all(all(c.values()) for c in report["capabilities"]))
        self.assertTrue(all(report["constraints"].values()))
        self.assertTrue(all(item.get("passed") for item in report["evidenceChain"].values()))
        self.assertIsNone(report["humanApproval"])
        self.assertIsNone(report["externalAcceptance"])
        self.assertEqual(
            report["inputs"][CHECK.DOC_STATEMENT],
            hashlib.sha256((self.root / CHECK.DOC_STATEMENT).read_bytes()).hexdigest(),
        )

    def test_missing_capability_rejected(self):
        self.mutate(CHECK.DOC_STATEMENT, "| PTY |", "| PTTY |")
        self.assert_rejected("out-of-scope: missing capability 'PTY'")

    def test_out_of_scope_status_claim_rejected(self):
        self.mutate(CHECK.DOC_STATEMENT, "| 多租户 | 不做 |", "| 多租户 | 已支持 |")
        self.assert_rejected("status '已支持' must start with 不做")

    def test_cutover_sentence_rejected(self):
        self.mutate(
            CHECK.DOC_CUTOVER,
            "PTY、蓝绿零停机、容器制品发布——前端/文档/API 表述一致",
            "PTY、蓝绿零停机——前端/文档/API 表述一致",
        )
        self.assert_rejected("out-of-scope sentence is missing capability '容器制品发布'")

    def test_cutover_terminal_row_rejected(self):
        self.mutate(
            CHECK.DOC_CUTOVER,
            "| 终端 | PTY | 无端点 | 说明不可用 |",
            "| 终端 | PTY | 真实端点 | 交互可用 |",
        )
        self.assert_rejected("terminal takeover row is missing")

    def test_user_guide_pty_rejected(self):
        self.mutate(CHECK.DOC_USER_GUIDE, "不提供 PTY/自由 shell", "提供 PTY/自由 shell")
        self.assert_rejected("missing required fragment '不提供 PTY/自由 shell'")

    def test_user_guide_container_refusal_rejected(self):
        self.mutate(CHECK.DOC_USER_GUIDE, "会被明确拒绝（400）", "由操作者按需启用")
        self.assert_rejected("missing required fragment '驱动会被明确拒绝（400）'")

    def test_http_api_statement_rejected(self):
        self.mutate(CHECK.DOC_HTTP_API, "一期仅 LOCAL_PROCESS", "一期支持 LOCAL_PROCESS")
        self.assert_rejected("missing required fragment '一期仅 LOCAL_PROCESS'")

    def test_openapi_driver_enum_rejected(self):
        def mutate(payload):
            payload["components"]["schemas"]["Driver"]["enum"].append("DOCKER")

        self.mutate_json(CHECK.API_SPEC, mutate)
        self.assert_rejected("Driver enum is")

    def test_openapi_refusal_description_rejected(self):
        def mutate(payload):
            description = payload["paths"][CHECK.PUT_TARGETS_PATH]["put"]["description"]
            payload["paths"][CHECK.PUT_TARGETS_PATH]["put"]["description"] = description.replace(
                "400 UNSUPPORTED_DRIVER", "a friendly message"
            )

        self.mutate_json(CHECK.API_SPEC, mutate)
        self.assert_rejected("must state the CONTAINER 400 UNSUPPORTED_DRIVER refusal")

    def test_openapi_forbidden_path_rejected(self):
        def mutate(payload):
            payload["paths"]["/webhooks/deploy"] = {"post": {}}

        self.mutate_json(CHECK.API_SPEC, mutate)
        self.assert_rejected("names excluded-capability word 'webhook'")

    def test_backend_refusal_removed_rejected(self):
        self.mutate(CHECK.BACKEND_REFUSALS[0], '400, "UNSUPPORTED_DRIVER"', '200, "OK"')
        self.assert_rejected('is missing \'400, "UNSUPPORTED_DRIVER"\'')

    def test_frontend_disclosure_removed_rejected(self):
        self.mutate("src/components/TerminalDrawer.tsx", "非交互式 PTY", "交互式终端")
        self.assert_rejected("missing disclosure '非交互式 PTY'")

    def test_frontend_overclaim_rejected(self):
        extra = self.root / "src/components/NewFeature.tsx"
        extra.write_text(
            "export const Banner = () => <p>本平台支持蓝绿零停机与多租户发布。</p>;\n",
            encoding="utf-8",
        )
        self.assert_rejected("advertises excluded capability")

    def test_compose_boundary_rejected(self):
        self.mutate(CHECK.DOC_STATEMENT, "不是容器制品发布或镜像回滚能力", "支持容器编排能力")
        result = self.run_checker()
        self.assertEqual(result.returncode, 1, f"checker unexpectedly passed:\n{result.stdout}")
        self.assertIn("compose boundary", result.stdout)

    def test_overclaim_phrase_rejected(self):
        path = self.root / CHECK.DOC_USER_GUIDE
        path.write_text(
            path.read_text(encoding="utf-8") + "\n本版本全面支持多租户与多主机调度。\n",
            encoding="utf-8",
        )
        self.assert_rejected("overclaim:")

    def test_evidence_chain_rejected(self):
        def mutate(payload):
            payload["status"] = "failed"

        self.mutate_json(CHECK.EVIDENCE_P7_06, mutate)
        self.assert_rejected("no longer show the passed acknowledgement")

    def test_real_repository_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            report_path = Path(tmp) / "scope-consistency-review.json"
            result = subprocess.run(
                [sys.executable, "-B", str(CHECKER), "--root", str(REPO), "--json", str(report_path)],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            report = json.loads(report_path.read_text(encoding="utf-8"))
            self.assertEqual(report["status"], "passed")
            self.assertEqual(len(report["capabilities"]), 6)
            self.assertTrue(all(all(c.values()) for c in report["capabilities"]))
            self.assertTrue(all(report["constraints"].values()))


if __name__ == "__main__":
    unittest.main(verbosity=2)
