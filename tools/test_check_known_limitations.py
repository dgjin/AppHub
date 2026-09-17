#!/usr/bin/env python3
"""Negative-fixture tests for tools/check-known-limitations.py (P7-06).

Run: python3 -B tools/test_check_known_limitations.py

Every case copies docs/known-limitations.md plus stub files for the repository
paths the statement promises (the stub list is read from the checker's own
constants, so the two cannot drift apart), injects exactly one violation and
asserts the checker exits non-zero with a meaningful message. The last case
runs the checker against the real repository root. Nothing outside the
temporary directories is touched.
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
CHECKER = TOOLS / "check-known-limitations.py"
DOC = "docs/known-limitations.md"


def load_checker():
    spec = importlib.util.spec_from_file_location("check_known_limitations", CHECKER)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


CHECK = load_checker()
STUB_PATHS = tuple(dict.fromkeys((*CHECK.PROMISED_PATHS, *(path for _, path in CHECK.EXISTING_EVIDENCE))))


def build_fixture(container: Path) -> Path:
    root = container / "repo"
    doc_target = root / DOC
    doc_target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(REPO / DOC, doc_target)
    for relative in STUB_PATHS:
        stub = root / relative
        stub.parent.mkdir(parents=True, exist_ok=True)
        stub.write_text("stub; the checker only verifies that this path exists\n", encoding="utf-8")
    return root


class KnownLimitationsCheckTests(unittest.TestCase):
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

    def assert_rejected(self, keyword):
        result = self.run_checker()
        self.assertEqual(result.returncode, 1, f"checker unexpectedly passed:\n{result.stdout}")
        self.assertIn(keyword, result.stdout)

    def test_baseline_passes(self):
        result = self.run_checker()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("known-limitations check passed", result.stdout)
        self.assertIn("out-of-scope capabilities: 6", result.stdout)

    def test_json_report_written(self):
        report_path = Path(self._tmp.name) / "report.json"
        result = self.run_checker("--json", str(report_path))
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        report = json.loads(report_path.read_text(encoding="utf-8"))
        self.assertEqual(report["status"], "passed")
        self.assertEqual(report["problems"], [])
        self.assertEqual(len(report["sections"]), 10)
        self.assertEqual([row["id"] for row in report["limitations"]], [f"L{i}" for i in range(1, 7)])
        self.assertEqual(len(report["outOfScope"]), 6)
        self.assertTrue(all(row["status"] == "不做" for row in report["outOfScope"]))
        self.assertIsNone(report["humanApproval"])
        self.assertIsNone(report["externalAcceptance"])
        self.assertEqual(
            report["document"]["sha256"],
            hashlib.sha256((self.root / DOC).read_bytes()).hexdigest(),
        )
        self.assertTrue(all(report["constraints"].values()))

    def test_missing_section_rejected(self):
        self.mutate(DOC, "## 密钥缺失限制", "## 密钥边界")
        self.assert_rejected("missing required section '## 密钥缺失限制'")

    def test_short_section_rejected(self):
        path = self.root / DOC
        text = path.read_text(encoding="utf-8")
        start = text.index("## 旧历史不可恢复")
        end = text.index("## legacy 不可回滚")
        path.write_text(text[:start] + "## 旧历史不可恢复\n\n仅保留一句。\n\n" + text[end:], encoding="utf-8")
        self.assert_rejected("section '旧历史不可恢复' has only 1 non-empty line(s)")

    def test_missing_limitation_row_rejected(self):
        self.mutate(DOC, "| L5 |", "| LL5 |")
        self.assert_rejected("limitations: missing limitation L5")

    def test_empty_limitation_cell_rejected(self):
        self.mutate(DOC, "受信脚本、依赖安装和 compose 仍可执行代码；同机低权限进程不是恶意租户沙箱", "")
        self.assert_rejected("limitation L1: empty 事实边界")

    def test_missing_out_of_scope_capability_rejected(self):
        self.mutate(DOC, "| PTY |", "| PTTY |")
        self.assert_rejected("out-of-scope: missing capability 'PTY'")

    def test_out_of_scope_status_rejected(self):
        self.mutate(DOC, "| 多租户 | 不做 |", "| 多租户 | 已支持 |")
        self.assert_rejected("status '已支持' must start with 不做")

    def test_out_of_scope_empty_carrier_rejected(self):
        self.mutate(DOC, "单组织部署；隔离维度仅为项目与成员/能力", "")
        self.assert_rejected("out-of-scope: 多租户 has an empty 当前真实载体 cell")

    def test_required_fragment_removed_rejected(self):
        self.mutate(DOC, "不能简单切回 Express", "不可简单切回旧系统")
        self.assert_rejected("missing required fragment '不能简单切回 Express'")

    def test_acceptance_reference_removed_rejected(self):
        self.mutate(DOC, "P7-02", "P702")
        self.assert_rejected("missing acceptance reference P7-02")

    def test_planned_evidence_typo_rejected(self):
        self.mutate(DOC, "E/P7/scope-consistency-review.json", "E/P7/scope-consistency-review-2.json")
        self.assert_rejected("missing required fragment 'E/P7/scope-consistency-review.json'")

    def test_forbidden_overclaim_rejected(self):
        path = self.root / DOC
        text = path.read_text(encoding="utf-8")
        path.write_text(text + "\n本季度已支持容器制品发布，二期再见。\n", encoding="utf-8")
        self.assert_rejected("forbidden fragment '支持容器制品发布'")

    def test_referenced_path_missing_rejected(self):
        (self.root / "docs/backup-restore.md").unlink()
        self.assert_rejected("referenced path missing on disk: docs/backup-restore.md")

    def test_real_repository_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            report_path = Path(tmp) / "limitations-acknowledgement.json"
            result = subprocess.run(
                [sys.executable, "-B", str(CHECKER), "--root", str(REPO), "--json", str(report_path)],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            report = json.loads(report_path.read_text(encoding="utf-8"))
            self.assertEqual(report["status"], "passed")
            self.assertEqual(len(report["sections"]), 10)
            self.assertEqual([row["id"] for row in report["limitations"]], [f"L{i}" for i in range(1, 7)])
            self.assertEqual(len(report["outOfScope"]), 6)
            self.assertTrue(all(row["status"] == "不做" for row in report["outOfScope"]))
            self.assertTrue(all(report["constraints"].values()))


if __name__ == "__main__":
    unittest.main(verbosity=2)
