#!/usr/bin/env python3
"""Negative-fixture tests for tools/check-cutover-plan.py (P7-01).

Run: python3 -B tools/test_check_cutover_plan.py

Every case copies docs/cutover.md plus stub files for the repository paths the
plan promises (the stub list is read from the checker's own constants, so the
two cannot drift apart), injects exactly one violation and asserts the checker
exits non-zero with a meaningful message. The last case runs the checker
against the real repository root. Nothing outside the temporary directories is
touched.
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
CHECKER = TOOLS / "check-cutover-plan.py"
PLAN = "docs/cutover.md"


def load_checker():
    spec = importlib.util.spec_from_file_location("check_cutover_plan", CHECKER)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


CHECK = load_checker()
STUB_PATHS = tuple(dict.fromkeys((*CHECK.PROMISED_PATHS, *(path for _, path in CHECK.EXISTING_EVIDENCE))))


def build_fixture(container: Path) -> Path:
    root = container / "repo"
    plan_target = root / PLAN
    plan_target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(REPO / PLAN, plan_target)
    for relative in STUB_PATHS:
        stub = root / relative
        stub.parent.mkdir(parents=True, exist_ok=True)
        stub.write_text("stub; the checker only verifies that this path exists\n", encoding="utf-8")
    return root


class CutoverPlanCheckTests(unittest.TestCase):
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
        path = self.root / relative
        text = path.read_text(encoding="utf-8")
        self.assertIn(old, text, f"fixture is missing the anchor to replace in {relative}")
        path.write_text(text.replace(old, new, 1), encoding="utf-8")

    def assert_rejected(self, keyword):
        result = self.run_checker()
        self.assertEqual(result.returncode, 1, f"checker unexpectedly passed:\n{result.stdout}")
        self.assertIn(keyword, result.stdout)

    def test_baseline_passes(self):
        result = self.run_checker()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("cutover plan check passed", result.stdout)
        self.assertIn("service takeovers: 16", result.stdout)

    def test_json_report_written(self):
        report_path = Path(self._tmp.name) / "report.json"
        result = self.run_checker("--json", str(report_path))
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        report = json.loads(report_path.read_text(encoding="utf-8"))
        self.assertEqual(report["status"], "passed")
        self.assertEqual(report["problems"], [])
        self.assertEqual(len(report["sections"]), 10)
        self.assertEqual([gate["id"] for gate in report["gates"]], [f"G{i}" for i in range(1, 11)])
        self.assertEqual(len(report["owners"]), 5)
        self.assertTrue(all(owner["assignee"] == "用户" for owner in report["owners"]))
        self.assertTrue(all(owner["approval"] == "待定" and owner["approvedAt"] == "待定"
                            for owner in report["owners"]))
        self.assertEqual(len(report["serviceTakeovers"]), 16)
        self.assertEqual(len(report["failureBranches"]), 6)
        self.assertIsNone(report["humanApproval"])
        self.assertIsNone(report["externalAcceptance"])
        self.assertEqual(
            report["plan"]["sha256"],
            hashlib.sha256((self.root / PLAN).read_bytes()).hexdigest(),
        )
        self.assertTrue(all(report["constraints"].values()))

    def test_missing_section_rejected(self):
        self.mutate(PLAN, "## 失败分支", "## 异常分支")
        self.assert_rejected("missing required section '## 失败分支'")

    def test_short_section_rejected(self):
        path = self.root / PLAN
        text = path.read_text(encoding="utf-8")
        start = text.index("## 观察窗")
        end = text.index("## 失败分支")
        path.write_text(text[:start] + "## 观察窗\n\n仅保留一句。\n\n" + text[end:], encoding="utf-8")
        self.assert_rejected("section '观察窗' has only 1 non-empty line(s)")

    def test_missing_gate_rejected(self):
        self.mutate(PLAN, "| G2 ", "| GG2 ")
        self.assert_rejected("gates: missing gate G2")

    def test_gate_status_vocabulary_rejected(self):
        self.mutate(PLAN, "部分完成（导入器已实现；真实包未跑）", "进行中")
        self.assert_rejected("must start with one of")

    def test_owner_unregistered_assignee_rejected(self):
        self.mutate(PLAN, "| 业务负责人 | 用户 |", "| 业务负责人 | 张三 |")
        self.assert_rejected("assignee must stay 待定 or the registered assignee")

    def test_owner_approval_prefilled_rejected(self):
        self.mutate(PLAN, "| 观察窗负责人 | 用户 | 待定 |", "| 观察窗负责人 | 用户 | 已批准 |")
        self.assert_rejected("approval must stay 待定")

    def test_service_row_empty_verification_rejected(self):
        self.mutate(PLAN, "登录/登出/超时到期实测", "")
        self.assert_rejected("empty 核验方法")

    def test_missing_failure_branch_rejected(self):
        self.mutate(PLAN, "| B6 ", "| BB6 ")
        self.assert_rejected("failure branches: missing branch B6")

    def test_branch_empty_action_rejected(self):
        self.mutate(PLAN, "冻结写入 → 对账 → 以新系统恢复/审核回迁；不能简单切回 Express", "")
        self.assert_rejected("failure branch B5: empty 立即动作")

    def test_double_write_permissive_phrase_rejected(self):
        self.mutate(PLAN, "3. **不得双写**：冻结到切入口之间", "3. **允许双写**：冻结到切入口之间")
        self.assert_rejected("permits double-writing")

    def test_required_reference_removed_rejected(self):
        self.mutate(PLAN, "（工具 `tools/legacy-export.ts`）", "（导出工具）")
        self.mutate(PLAN, "node tools/legacy-export.ts --base-url", "node legacy-export.ts --base-url")
        self.assert_rejected("path not referenced in the plan: tools/legacy-export.ts")

    def test_forbidden_claim_rejected(self):
        self.mutate(
            PLAN,
            "deploy/nginx/apphub.conf`。",
            "deploy/nginx/apphub.conf`。\n\n业务负责人已批准本计划。",
        )
        self.assert_rejected("forbidden fragment '已批准'")

    def test_referenced_path_missing_rejected(self):
        (self.root / "docs/runner-recovery.md").unlink()
        self.assert_rejected("referenced path missing on disk: docs/runner-recovery.md")

    def test_real_repository_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            report_path = Path(tmp) / "cutover-checklist.json"
            result = subprocess.run(
                [sys.executable, "-B", str(CHECKER), "--root", str(REPO), "--json", str(report_path)],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            report = json.loads(report_path.read_text(encoding="utf-8"))
            self.assertEqual(report["status"], "passed")
            self.assertEqual(len(report["gates"]), 10)
            self.assertEqual(len(report["serviceTakeovers"]), 16)
            self.assertEqual(len(report["failureBranches"]), 6)
            self.assertTrue(all(owner["assignee"] == "用户" for owner in report["owners"]))
            self.assertTrue(all(owner["approval"] == "待定" for owner in report["owners"]))


if __name__ == "__main__":
    unittest.main(verbosity=2)
