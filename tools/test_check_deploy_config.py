#!/usr/bin/env python3
"""Negative-fixture tests for tools/check-deploy-config.py (P6-03).

Run: python3 -B tools/test_check_deploy_config.py

Every case builds a throwaway copy of the repository surface the checker reads
(deploy/, docs/deployment.md, both application ymls, SchemaMigrator and the Flyway
migrations), injects exactly one violation and asserts the checker exits non-zero
with a meaningful message. Nothing outside the temporary directory is touched and
no script under deploy/ is ever executed.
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
CHECKER = TOOLS / "check-deploy-config.py"

FIXTURE_PATHS = (
    "deploy",
    "docs/deployment.md",
    "backend/apphub-api/src/main/resources/application.yml",
    "backend/apphub-runner/src/main/resources/application.yml",
    "backend/apphub-runner/src/main/java",
    "backend/apphub-core/src/main/java/dev/apphub/core/SchemaMigrator.java",
    "backend/apphub-core/src/main/java/dev/apphub/core/execution/JobLeaseService.java",
    "backend/apphub-core/src/main/java/dev/apphub/core/execution/JobRecoveryService.java",
    "backend/apphub-core/src/main/java/dev/apphub/core/execution/JobLogStore.java",
    "backend/apphub-core/src/main/java/dev/apphub/core/execution/HealthProbe.java",
    "backend/apphub-core/src/main/java/dev/apphub/core/release/TargetLeaseService.java",
    "backend/apphub-core/src/main/java/dev/apphub/core/release/ArtifactStore.java",
    "backend/apphub-core/src/main/resources/db/migration",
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


class DeployConfigCheckTests(unittest.TestCase):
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

    def assert_rejected(self, keyword):
        result = self.run_checker()
        self.assertEqual(result.returncode, 1, f"checker unexpectedly passed:\n{result.stdout}")
        self.assertIn(keyword, result.stdout)

    def test_baseline_passes(self):
        result = self.run_checker()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("deploy config check passed", result.stdout)

    def test_secret_key_in_plain_template_rejected(self):
        self.mutate(
            "deploy/env/api.env.template",
            "APPHUB_BOOTSTRAP_ADMIN_USERNAME=admin",
            "APPHUB_BOOTSTRAP_ADMIN_USERNAME=admin\nAPPHUB_DB_PASSWORD=placeholder",
        )
        self.assert_rejected("may only appear in *.secrets.env.template")

    def test_unknown_env_key_rejected(self):
        self.mutate(
            "deploy/env/api.env.template",
            "APPHUB_BOOTSTRAP_ADMIN_USERNAME=admin",
            "APPHUB_BOOTSTRAP_ADMIN_USERNAME=admin\nAPPHUB_FOO=bar",
        )
        self.assert_rejected("not read by any application yml")

    def test_missing_required_env_key_rejected(self):
        self.mutate("deploy/env/api.env.template", "APPHUB_API_PORT=8081\n", "")
        self.assert_rejected("missing required keys: ['APPHUB_API_PORT']")

    def test_generated_secret_value_rejected(self):
        self.mutate(
            "deploy/env/api.secrets.env.template",
            "APPHUB_SECRET_MASTER_KEY=__REPLACE_32_BYTE_BASE64__",
            "APPHUB_SECRET_MASTER_KEY=0123456789abcdef0123456789abcdef0123456789abcdef",
        )
        self.assert_rejected("looks like generated secret material")

    def test_immutable_table_update_rejected(self):
        self.mutate(
            "deploy/sql/grants.sql.template",
            "GRANT SELECT, INSERT ON apphub.script_versions TO 'apphub_api'@'__DB_CLIENT_HOST__';",
            "GRANT SELECT, INSERT, UPDATE ON apphub.script_versions TO 'apphub_api'@'__DB_CLIENT_HOST__';",
        )
        self.assert_rejected("append-only table script_versions")

    def test_append_only_visits_update_rejected(self):
        # Access records are append-only by design: no trigger guards them, so the grant
        # layer is the whole enforcement and the checker must keep it that way.
        self.mutate(
            "deploy/sql/grants.sql.template",
            "GRANT SELECT, INSERT ON apphub.portal_app_visits TO 'apphub_api'@'__DB_CLIENT_HOST__';",
            "GRANT SELECT, INSERT, UPDATE ON apphub.portal_app_visits TO 'apphub_api'@'__DB_CLIENT_HOST__';",
        )
        self.assert_rejected("append-only table portal_app_visits")

    def test_ddl_grant_for_api_rejected(self):
        self.mutate(
            "deploy/sql/grants.sql.template",
            "GRANT ALL PRIVILEGES ON apphub.* TO 'apphub_migrate'@'__DB_CLIENT_HOST__';",
            "GRANT ALL PRIVILEGES ON apphub.* TO 'apphub_migrate'@'__DB_CLIENT_HOST__';\n"
            "GRANT CREATE ON apphub.projects TO 'apphub_api'@'__DB_CLIENT_HOST__';",
        )
        self.assert_rejected("illegal privileges")

    def test_runner_delete_rejected(self):
        self.mutate(
            "deploy/sql/grants.sql.template",
            "GRANT SELECT, INSERT, UPDATE ON apphub.projects TO 'apphub_runner'@'__DB_CLIENT_HOST__';",
            "GRANT SELECT, INSERT, UPDATE, DELETE ON apphub.projects TO 'apphub_runner'@'__DB_CLIENT_HOST__';",
        )
        self.assert_rejected("must not hold DELETE")

    def test_runner_code_table_reference_outside_grants_rejected(self):
        # A new query on a table the runner account does not hold must fail the cross-check
        # even when both RUNNER_* sets and the template agree with each other.
        self.mutate(
            "backend/apphub-runner/src/main/java/dev/apphub/runner/execution/RunnerJobLoop.java",
            '"SELECT cancel_requested FROM execution_jobs WHERE id = ?", Boolean.class, jobId));',
            '"SELECT cancel_requested FROM execution_jobs JOIN secret_versions '
            'ON secret_versions.id = execution_jobs.id WHERE id = ?", Boolean.class, jobId));',
        )
        self.assert_rejected("references tables outside its grants: ['secret_versions']")

    def test_runner_grant_removed_rejected(self):
        self.mutate(
            "deploy/sql/grants.sql.template",
            "GRANT SELECT ON apphub.project_roots TO 'apphub_runner'@'__DB_CLIENT_HOST__';\n",
            "",
        )
        self.assert_rejected("apphub_runner SELECT set drifted")

    def test_runner_scan_write_grant_removed_rejected(self):
        # The scan registration write path is pinned: demoting projects back to SELECT+INSERT
        # must fail the drift check instead of shipping a runner that cannot refresh a row.
        self.mutate(
            "deploy/sql/grants.sql.template",
            "GRANT SELECT, INSERT, UPDATE ON apphub.projects TO 'apphub_runner'@'__DB_CLIENT_HOST__';",
            "GRANT SELECT, INSERT ON apphub.projects TO 'apphub_runner'@'__DB_CLIENT_HOST__';",
        )
        self.assert_rejected("apphub_runner UPDATE set drifted")

    def test_unknown_account_rejected(self):
        self.mutate(
            "deploy/sql/grants.sql.template",
            "GRANT ALL PRIVILEGES ON apphub.* TO 'apphub_migrate'@'__DB_CLIENT_HOST__';",
            "GRANT ALL PRIVILEGES ON apphub.* TO 'apphub_migrate'@'__DB_CLIENT_HOST__';\n"
            "GRANT SELECT ON apphub.projects TO 'apphub_other'@'__DB_CLIENT_HOST__';",
        )
        self.assert_rejected("unexpected account 'apphub_other'")

    def test_hardening_removed_rejected(self):
        self.mutate("deploy/systemd/apphub-api.service", "NoNewPrivileges=yes\n", "")
        self.assert_rejected("missing hardening directive NoNewPrivileges=yes")

    def test_optional_environment_file_rejected(self):
        self.mutate(
            "deploy/systemd/apphub-api.service",
            "EnvironmentFile=/etc/apphub/api.secrets.env",
            "EnvironmentFile=-/etc/apphub/api.secrets.env",
        )
        self.assert_rejected("EnvironmentFile must be exactly")

    def test_unexpected_read_write_path_rejected(self):
        self.mutate(
            "deploy/systemd/apphub-api.service",
            "ReadWritePaths=/var/lib/apphub/configs /var/lib/apphub/secrets",
            "ReadWritePaths=/var/lib/apphub/configs /var/lib/apphub/secrets /var/lib/apphub/logs",
        )
        self.assert_rejected("ReadWritePaths set")

    def test_nginx_upstream_redirected_rejected(self):
        self.mutate(
            "deploy/nginx/apphub.conf",
            "proxy_pass http://127.0.0.1:8081;",
            "proxy_pass http://127.0.0.1:3000;",
        )
        self.assert_rejected("unexpected proxy_pass target")

    def test_bash_syntax_error_rejected(self):
        self.mutate(
            "deploy/bin/apphub-install.sh",
            'if [ "$start_now" -eq 1 ]; then',
            'if [ "$start_now" -eq 1 ];',
        )
        self.assert_rejected("bash -n failed")

    def test_private_key_marker_rejected(self):
        self.mutate(
            "deploy/nginx/apphub.conf",
            "server_tokens off;",
            "server_tokens off;\n    # -----BEGIN RSA PRIVATE KEY-----",
        )
        self.assert_rejected("private key material")

    def test_documented_read_write_path_removed_rejected(self):
        self.mutate("docs/deployment.md", "`/var/lib/apphub/workspace`", "`/var/lib/workspace`")
        self.assert_rejected("/var/lib/apphub/workspace not documented")

    def test_provision_migrate_grant_hardcoded_rejected(self):
        # The schema-level migrate grant has exactly one source: the grants template.
        self.mutate(
            "deploy/bin/apphub-provision-db.sh",
            "migrate_grant_line=$(grep -E \"^GRANT ALL PRIVILEGES ON apphub\\.\\* TO 'apphub_migrate'@'__DB_CLIENT_HOST__';$\" \\\n"
            "    \"$grants_template\" | head -n 1)",
            "migrate_grant_line=\"GRANT ALL PRIVILEGES ON apphub.* TO 'apphub_migrate'@'__DB_CLIENT_HOST__';\"",
        )
        self.assert_rejected("must be extracted from")

    def test_provision_empty_schema_guard_removed_rejected(self):
        # Applying the per-table grants on an empty schema is exactly the ERROR 1146 defect.
        self.mutate(
            "deploy/bin/apphub-provision-db.sh",
            "[ \"$table_count\" -gt 0 ] || fail \"schema 'apphub' has no tables yet: "
            "run '--bootstrap-only', then migrate, then '--grants-only' again\"",
            ":",
        )
        self.assert_rejected("the grants phase must refuse an empty schema")

    def test_provision_phase_flags_not_mutually_exclusive_rejected(self):
        # Both phase flags exist but no guard rejects combining them anymore.
        guard_line = (
            '            [ "$mode" = "auto" ] || fail '
            '"--bootstrap-only and --grants-only are mutually exclusive"\n'
        )
        self.mutate("deploy/bin/apphub-provision-db.sh", guard_line, "")
        self.mutate("deploy/bin/apphub-provision-db.sh", guard_line, "")
        self.assert_rejected("missing phase flag or guard 'mutually exclusive'")


if __name__ == "__main__":
    unittest.main(verbosity=2)
