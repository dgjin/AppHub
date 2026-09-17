#!/usr/bin/env python3
"""Negative-fixture tests for tools/check-monitoring-config.py (P6-04).

Run: python3 -B tools/test_check_monitoring_config.py

Every case builds a throwaway copy of the repository surface the checker reads
(deploy/monitoring/, docs/operations.md, docs/deployment.md and the two API
operations sources that define the metric families), injects exactly one
violation and asserts the checker exits non-zero with a meaningful message.
Nothing outside the temporary directory is touched and nothing is executed.
"""

import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.dont_write_bytecode = True

TOOLS = Path(__file__).resolve().parent
REPO = TOOLS.parent
CHECKER = TOOLS / "check-monitoring-config.py"

FIXTURE_PATHS = (
    "deploy/monitoring",
    "docs/operations.md",
    "docs/deployment.md",
    "backend/apphub-api/src/main/java/dev/apphub/api/operations/OperationsConfiguration.java",
    "backend/apphub-api/src/main/java/dev/apphub/api/operations/OperationsSnapshotService.java",
)


def build_fixture(container: Path) -> Path:
    root = container / "repo"
    for relative in FIXTURE_PATHS:
        source = REPO / relative
        target = root / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        if source.is_dir():
            shutil.copytree(source, target)
        else:
            shutil.copy2(source, target)
    return root


class MonitoringConfigCheckTests(unittest.TestCase):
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

    def run_checker(self):
        return subprocess.run(
            [sys.executable, "-B", str(CHECKER), "--root", str(self.root)],
            capture_output=True,
            text=True,
            check=False,
        )

    def mutate(self, relative, old, new):
        path = self.root / relative
        text = path.read_text(encoding="utf-8")
        self.assertIn(old, text, f"fixture is missing the anchor to replace in {relative}")
        path.write_text(text.replace(old, new, 1), encoding="utf-8")

    def assert_rejected(self, *keywords):
        result = self.run_checker()
        self.assertNotEqual(result.returncode, 0, f"checker accepted a violation\n{result.stdout}")
        self.assertIn("FAILED", result.stdout)
        for keyword in keywords:
            self.assertIn(keyword, result.stdout, f"expected {keyword!r} in\n{result.stdout}")

    # ------------------------------------------------------------------ cases

    def test_baseline_passes(self):
        result = self.run_checker()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("monitoring config check passed", result.stdout)
        self.assertIn("alerts: 15", result.stdout)

    def test_expression_with_unknown_metric_is_rejected(self):
        self.mutate("deploy/monitoring/apphub-alerts.yml", "apphub_jobs_queued > 20", "apphub_jobs_queue > 20")
        self.assert_rejected("unknown metric 'apphub_jobs_queue'")

    def test_duplicate_alert_name_is_rejected(self):
        self.mutate("deploy/monitoring/apphub-alerts.yml", "alert: ApphubNoRunners", "alert: ApphubFrozenJobs")
        self.assert_rejected("duplicate alert name ApphubFrozenJobs")

    def test_runbook_anchor_mismatch_is_rejected(self):
        self.mutate("deploy/monitoring/apphub-alerts.yml",
                    "docs/operations.md#apphubbackupstale", "docs/operations.md#backup-stale")
        self.assert_rejected("runbook must be 'docs/operations.md#apphubbackupstale'")

    def test_missing_runbook_heading_is_rejected(self):
        self.mutate("docs/operations.md", "### ApphubDiskUnknown\n", "")
        self.assert_rejected("no `### ApphubDiskUnknown` runbook heading")

    def test_orphan_runbook_heading_is_rejected(self):
        self.mutate("docs/operations.md", "### ApphubFrozenJobs\n", "### ApphubGhostRunbook\n### ApphubFrozenJobs\n")
        self.assert_rejected("ApphubGhostRunbook: runbook heading", "no matching rule")

    def test_signal_coverage_gap_is_rejected(self):
        self.mutate("deploy/monitoring/apphub-alerts.yml",
                    "apphub_backup_age_seconds > 93600", "apphub_backup_present > 93600")
        self.assert_rejected("no rule references backup age")

    def test_budget_drift_is_rejected(self):
        # The shipped rule must keep the confirmed P6-07 number: 0.85, not the older 0.9.
        self.mutate("deploy/monitoring/apphub-alerts.yml",
                    "apphub_disk_used_ratio > 0.85", "apphub_disk_used_ratio > 0.9")
        self.assert_rejected("must stay the confirmed P6-07 budget 'apphub_disk_used_ratio > 0.85'")

    def test_missing_confirmed_budget_rule_is_rejected(self):
        self.mutate("deploy/monitoring/apphub-alerts.yml", "alert: ApphubDiskPressure", "alert: ApphubDiskFull")
        self.assert_rejected("confirmed P6-07 rule ApphubDiskPressure is missing")

    def test_invalid_severity_is_rejected(self):
        self.mutate("deploy/monitoring/apphub-alerts.yml", "severity: critical", "severity: page")
        self.assert_rejected("severity must be one of")

    def test_too_short_for_is_rejected(self):
        self.mutate("deploy/monitoring/apphub-alerts.yml", "for: 15m", "for: 30s")
        self.assert_rejected("below 1m")

    def test_scrape_path_drift_is_rejected(self):
        self.mutate("deploy/monitoring/prometheus.yml", "metrics_path: /actuator/prometheus", "metrics_path: /metrics")
        self.assert_rejected("metrics_path must be /actuator/prometheus")

    def test_non_loopback_target_is_rejected(self):
        self.mutate("deploy/monitoring/prometheus.yml", 'targets: ["127.0.0.1:8081"]', 'targets: ["0.0.0.0:8081"]')
        self.assert_rejected("127.0.0.1:8081")

    def test_rule_files_drift_is_rejected(self):
        self.mutate("deploy/monitoring/prometheus.yml", "- apphub-alerts.yml", "- alerts.yml")
        self.assert_rejected("rule_files must be exactly")

    def test_undefined_route_receiver_is_rejected(self):
        self.mutate("deploy/monitoring/alertmanager.yml", "receiver: apphub-ops", "receiver: apphub-pager")
        self.assert_rejected("not a defined receiver")

    def test_disabled_resolved_notifications_are_rejected(self):
        self.mutate("deploy/monitoring/alertmanager.yml", "send_resolved: true", "send_resolved: false")
        self.assert_rejected("must send resolved notifications")

    def test_inhibit_rule_naming_unknown_alert_is_rejected(self):
        self.mutate("deploy/monitoring/alertmanager.yml",
                    '"ApphubMetricsMissing|ApphubObservationStale|ApphubDatabaseUnreachable"',
                    '"ApphubMetricsMissing|ApphubObservationStale|ApphubDatabaseUnreachable|ApphubGhost"')
        self.assert_rejected("unknown alert 'ApphubGhost'")

    def test_secret_material_is_rejected(self):
        self.mutate("deploy/monitoring/alertmanager.yml", "receivers:\n",
                    "receivers:\n# relay credential: AKIAIOSFODNN7EXAMPLEAKIAIOSFODNN7EXAMPLE\n")
        self.assert_rejected("possible secret material")

    def test_missing_monitoring_file_is_rejected(self):
        (self.root / "deploy/monitoring/alertmanager.yml").unlink()
        self.assert_rejected("deploy/monitoring/alertmanager.yml is missing")

    def test_deployment_doc_losing_reference_is_rejected(self):
        self.mutate("docs/deployment.md", "`deploy/monitoring/prometheus.yml`", "`prometheus.yml`")
        self.assert_rejected("must reference deploy/monitoring/prometheus.yml")

    def test_metric_source_drift_is_rejected(self):
        # The API no longer exports the metric one rule depends on.
        self.mutate("backend/apphub-api/src/main/java/dev/apphub/api/operations/OperationsConfiguration.java",
                    '"apphub_backup_present"', '"apphub_backup_presence"')
        self.assert_rejected("unknown metric 'apphub_backup_present'")


if __name__ == "__main__":
    unittest.main(verbosity=2)
