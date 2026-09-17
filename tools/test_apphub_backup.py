#!/usr/bin/env python3
"""Tests for tools/apphub-backup.py (P6-05).

Run: python3 -B tools/test_apphub_backup.py

The database clients are stubbed on PATH (a fake mysqldump/mysql recording every
invocation), so the whole backup lifecycle runs without Docker or MySQL while the
tool's own behavior is exercised for real: the consistency-point order, the
reference check, the key-separation scan, digest verification, restore refusals
and the retention plan. Every case asserts a refusal (non-zero exit) or a
verifiable artifact; nothing outside the temporary directory is touched.
"""

import importlib.util
import json
import os
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile
import unittest
from datetime import datetime, timezone
from io import BytesIO
from pathlib import Path

sys.dont_write_bytecode = True

TOOLS = Path(__file__).resolve().parent
TOOL = TOOLS / "apphub-backup.py"

STAMP = "20260916T000000Z"

DUMP_STUB = """#!/bin/sh
echo "mysqldump" >> "$STUB_TRACE"
if [ "${STUB_DUMP_EXIT:-0}" -ne 0 ]; then echo "stub dump failure" >&2; exit "$STUB_DUMP_EXIT"; fi
printf 'CREATE DATABASE /*!32312 IF NOT EXISTS*/ `apphub`;\\nUSE `apphub`;\\n'
"""

MYSQL_STUB = """#!/bin/sh
echo "mysql" >> "$STUB_TRACE"
case "$*" in
  *information_schema*) printf '%s\\n' "${STUB_TABLE_COUNT:-0}" ;;
  *secret_versions*) cat "$STUB_REFS" ;;
  *execution_jobs*) cat "$STUB_JOBS" ;;
  *) cat >> "${STUB_IMPORT_SINK:-/dev/null}" ;;
esac
exit 0
"""


def load_module():
    spec = importlib.util.spec_from_file_location("apphub_backup", TOOL)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class BackupTestCase(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="apphub-backup-test-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.bin = self.tmp / "bin"
        self.bin.mkdir()
        for name, body in (("mysqldump", DUMP_STUB), ("mysql", MYSQL_STUB)):
            path = self.bin / name
            path.write_text(body, encoding="utf-8")
            path.chmod(path.stat().st_mode | stat.S_IXUSR)

        self.state = self.tmp / "state"
        (self.state / "secrets/1/1").mkdir(parents=True)
        (self.state / "secrets/1/1/1.enc").write_bytes(b"ciphertext-one")
        (self.state / "configs/1/3").mkdir(parents=True)
        (self.state / "configs/1/3/1.json").write_text('{"fields":{}}', encoding="utf-8")
        (self.state / "artifacts/2/4/v1").mkdir(parents=True)
        (self.state / "artifacts/2/4/v1/9.bin").write_bytes(b"artifact-bytes")
        (self.state / "logs").mkdir(parents=True)
        (self.state / "logs/4.log").write_text("job four output\n", encoding="utf-8")

        self.refs = self.tmp / "refs.tsv"
        self.jobs = self.tmp / "jobs.txt"
        self.trace = self.tmp / "trace"
        self.write_references()
        self.backup_dir = self.tmp / "backups"

    def write_references(self, extra=""):
        self.refs.write_text("secret_versions\t1/1/1.enc\n"
                             "config_versions\t1/3/1.json\n"
                             "releases\t2/4/v1/9.bin\n"
                             "script_versions\tscripts/1/5/1.json\n" + extra, encoding="utf-8")
        self.jobs.write_text("4\n9\n", encoding="utf-8")

    def env(self, **overrides):
        env = {
            **os.environ,
            "PATH": f"{self.bin}:{os.environ['PATH']}",
            "MYSQL_PWD": "stub-secret",
            "STUB_TRACE": str(self.trace),
            "STUB_REFS": str(self.refs),
            "STUB_JOBS": str(self.jobs),
            "STUB_DUMP_EXIT": "0",
            "STUB_TABLE_COUNT": "0",
        }
        env.update({key: value for key, value in overrides.items() if value is not None})
        for key, value in overrides.items():
            if value is None:
                env.pop(key, None)
        return env

    def run_tool(self, *args, env=None):
        return subprocess.run([sys.executable, str(TOOL), *args],
                              env=env or self.env(), capture_output=True, text=True)

    def create_args(self):
        return ["create", "--backup-dir", str(self.backup_dir), "--stamp", STAMP,
                "--secrets-dir", str(self.state / "secrets"),
                "--configs-dir", str(self.state / "configs"),
                "--artifacts-dir", str(self.state / "artifacts"),
                "--logs-dir", str(self.state / "logs")]

    def set_dir(self):
        return self.backup_dir / f"apphub-backup-{STAMP}"

    def manifest(self):
        return json.loads((self.set_dir() / "manifest.json").read_text(encoding="utf-8"))

    def trace_lines(self):
        return [line for line in self.trace.read_text(encoding="utf-8").splitlines() if line]

    def test_create_writes_a_passing_set_and_verify_accepts_it(self):
        created = self.run_tool(*self.create_args())
        self.assertEqual(created.returncode, 0, created.stderr)
        summary = json.loads(created.stdout)
        self.assertEqual(summary["status"], "passed")
        manifest = self.manifest()
        self.assertEqual(manifest["status"], "passed")
        self.assertEqual(manifest["references"]["secrets"]["matched"], 1)
        self.assertEqual(manifest["references"]["configs"]["matched"], 1)
        self.assertEqual(manifest["references"]["artifacts"]["matched"], 1)
        self.assertEqual(manifest["references"]["logs"]["jobsWithFile"], 1)
        self.assertEqual(manifest["references"]["logs"]["jobsWithoutFile"], 1)
        self.assertEqual(manifest["references"]["scripts"]["registered"], 1)
        self.assertEqual(manifest["references"]["scripts"]["invalid"], [])
        self.assertTrue(manifest["keySeparation"]["absent"])
        self.assertEqual(manifest["permissions"], {"directoryMode": "750", "fileMode": "600"})
        self.assertEqual(stat.S_IMODE(self.set_dir().stat().st_mode), 0o750)
        for name in ("apphub.sql.gz", "secrets.tar.gz", "configs.tar.gz", "artifacts.tar.gz",
                     "logs.tar.gz", "manifest.json"):
            self.assertEqual(stat.S_IMODE((self.set_dir() / name).stat().st_mode), 0o600, name)

        verified = self.run_tool("verify", "--backup", str(self.set_dir()))
        self.assertEqual(verified.returncode, 0, verified.stderr)
        self.assertEqual(json.loads(verified.stdout)["status"], "passed")

    def test_create_defaults_to_the_current_utc_stamp(self):
        args = list(self.create_args())
        index = args.index("--stamp")
        del args[index:index + 2]
        created = self.run_tool(*args)
        self.assertEqual(created.returncode, 0, created.stderr)
        names = [child.name for child in self.backup_dir.iterdir()]
        self.assertEqual(len(names), 1)
        self.assertRegex(names[0], r"^apphub-backup-\d{8}T\d{6}Z$")
        today = datetime.now(timezone.utc).strftime("%Y%m%d")
        self.assertTrue(names[0].startswith(f"apphub-backup-{today}"), names[0])

    def test_create_dumps_before_querying_references(self):
        self.assertEqual(self.run_tool(*self.create_args()).returncode, 0)
        trace = self.trace_lines()
        self.assertEqual(trace[0], "mysqldump")
        self.assertEqual(trace.count("mysql"), 2)
        manifest = self.manifest()
        moments = [manifest["consistencyPoint"][key] for key in
                   ("dumpStartedUtc", "dumpFinishedUtc", "referenceQueriedUtc", "archiveFinishedUtc")]
        self.assertEqual(moments, sorted(moments))

    def test_create_fails_when_a_referenced_file_is_missing(self):
        self.write_references(extra="secret_versions\t1/1/9.enc\n")
        created = self.run_tool(*self.create_args())
        self.assertEqual(created.returncode, 1)
        summary = json.loads(created.stdout)
        self.assertEqual(summary["status"], "failed")
        self.assertIn("1/1/9.enc", summary["missing"]["secrets"])
        self.assertTrue(any("missing" in problem for problem in summary["problems"]))

    def test_create_reports_storage_keys_that_do_not_match_the_store_shape(self):
        self.write_references(extra="secret_versions\t../../escape.enc\n")
        created = self.run_tool(*self.create_args())
        self.assertEqual(created.returncode, 1)
        summary = json.loads(created.stdout)
        self.assertIn("../../escape.enc", summary["references"]["secrets"]["invalid"])

    def test_create_reports_script_keys_that_do_not_match_the_registered_shape(self):
        self.write_references(extra="script_versions\tlegacy/fixture-script.json\n")
        created = self.run_tool(*self.create_args())
        self.assertEqual(created.returncode, 1)
        summary = json.loads(created.stdout)
        self.assertIn("legacy/fixture-script.json", summary["references"]["scripts"]["invalid"])
        self.assertTrue(any("scripts" in problem for problem in summary["problems"]))

    def test_create_refuses_an_environment_file_inside_the_state(self):
        (self.state / "secrets/api.secrets.env").write_text("APPHUB_SECRET_MASTER_KEY=x", encoding="utf-8")
        created = self.run_tool(*self.create_args())
        self.assertEqual(created.returncode, 1)
        summary = json.loads(created.stdout)
        self.assertFalse(summary["keySeparation"]["absent"])
        self.assertTrue(any("environment-file" in finding for finding in summary["keySeparation"]["findings"]))

    def test_create_refuses_a_forbidden_value_found_in_the_state(self):
        (self.state / "configs/1/3/1.json").write_text('{"token":"top-secret-token-value"}', encoding="utf-8")
        created = self.run_tool(*(self.create_args() + ["--forbid-value-env", "APP_TEST_TOKEN"]),
                                env=self.env(APP_TEST_TOKEN="top-secret-token-value"))
        self.assertEqual(created.returncode, 1)
        summary = json.loads(created.stdout)
        self.assertTrue(any("forbidden value" in finding
                            for finding in summary["keySeparation"]["findings"]))
        self.assertNotIn("top-secret-token-value", created.stdout)

    def test_create_refuses_to_verify_an_unset_value(self):
        created = self.run_tool(*(self.create_args() + ["--forbid-value-env", "APP_TEST_TOKEN"]),
                                env=self.env(APP_TEST_TOKEN=None))
        self.assertEqual(created.returncode, 1)
        self.assertIn("APP_TEST_TOKEN", created.stderr)

    def test_create_refuses_a_symlink_and_leaves_no_partial_set(self):
        (self.state / "artifacts/2/4/v1/link.bin").symlink_to("/etc/hosts")
        created = self.run_tool(*self.create_args())
        self.assertEqual(created.returncode, 1)
        self.assertIn("non-regular file", created.stderr)
        self.assertFalse(self.set_dir().exists())

    def test_create_removes_the_set_when_the_dump_fails(self):
        created = self.run_tool(*self.create_args(), env=self.env(STUB_DUMP_EXIT="3"))
        self.assertEqual(created.returncode, 1)
        self.assertIn("mysqldump exited 3", created.stderr)
        self.assertFalse(self.set_dir().exists())

    def test_create_refuses_without_the_password_variable(self):
        created = self.run_tool(*self.create_args(), env=self.env(MYSQL_PWD=None))
        self.assertEqual(created.returncode, 1)
        self.assertIn("MYSQL_PWD", created.stderr)

    def test_verify_detects_a_tampered_archive(self):
        self.assertEqual(self.run_tool(*self.create_args()).returncode, 0)
        archive = self.set_dir() / "configs.tar.gz"
        data = bytearray(archive.read_bytes())
        data[len(data) // 2] ^= 0x01
        archive.write_bytes(bytes(data))
        verified = self.run_tool("verify", "--backup", str(self.set_dir()))
        self.assertEqual(verified.returncode, 1)
        self.assertTrue(any("configs.tar.gz" in error for error in json.loads(verified.stdout)["errors"]))

    def test_verify_detects_a_missing_file(self):
        self.assertEqual(self.run_tool(*self.create_args()).returncode, 0)
        (self.set_dir() / "apphub.sql.gz").unlink()
        verified = self.run_tool("verify", "--backup", str(self.set_dir()))
        self.assertEqual(verified.returncode, 1)
        self.assertTrue(any("missing" in error for error in json.loads(verified.stdout)["errors"]))

    def test_restore_extracts_verified_files_and_imports_the_dump(self):
        self.assertEqual(self.run_tool(*self.create_args()).returncode, 0)
        into = self.tmp / "restored"
        sink = self.tmp / "imported.sql"
        restored = self.run_tool("restore", "--backup", str(self.set_dir()), "--into", str(into),
                                 env=self.env(STUB_IMPORT_SINK=str(sink)))
        self.assertEqual(restored.returncode, 0, restored.stderr)
        summary = json.loads(restored.stdout)
        self.assertEqual(summary["files"]["secrets"]["restored"], 1)
        self.assertTrue(summary["database"]["imported"])
        self.assertEqual((into / "secrets/1/1/1.enc").read_bytes(), b"ciphertext-one")
        self.assertEqual((into / "configs/1/3/1.json").read_text(encoding="utf-8"), '{"fields":{}}')
        mode = stat.S_IMODE((into / "secrets/1/1/1.enc").stat().st_mode)
        self.assertEqual(mode, 0o600)
        # The client must receive the decompressed dump: gzip.GzipFile exposes the compressed
        # file's fileno(), so a stdin handed straight through would leak gzip bytes into mysql.
        payload = sink.read_bytes()
        self.assertIn(b"CREATE DATABASE", payload)
        self.assertFalse(payload.startswith(b"\x1f\x8b"),
                         "mysql received gzip bytes instead of SQL text")

    def test_restore_refuses_a_nonempty_target_directory(self):
        self.assertEqual(self.run_tool(*self.create_args()).returncode, 0)
        into = self.tmp / "occupied"
        into.mkdir()
        (into / "keep.txt").write_text("do not touch", encoding="utf-8")
        restored = self.run_tool("restore", "--backup", str(self.set_dir()), "--into", str(into))
        self.assertEqual(restored.returncode, 1)
        self.assertIn("not empty", restored.stderr)
        self.assertEqual((into / "keep.txt").read_text(encoding="utf-8"), "do not touch")

    def test_restore_refuses_a_nonempty_database(self):
        self.assertEqual(self.run_tool(*self.create_args()).returncode, 0)
        into = self.tmp / "restored-db"
        restored = self.run_tool("restore", "--backup", str(self.set_dir()), "--into", str(into),
                                 env=self.env(STUB_TABLE_COUNT="5"))
        self.assertEqual(restored.returncode, 1)
        summary = json.loads(restored.stdout)
        self.assertEqual(summary["status"], "failed")
        self.assertIn("5 table(s)", restored.stderr)

    def test_restore_detects_a_member_tamper_even_when_the_archive_hash_was_refreshed(self):
        self.assertEqual(self.run_tool(*self.create_args()).returncode, 0)
        archive = self.set_dir() / "configs.tar.gz"
        original = self.set_dir() / "configs-original.tar.gz"
        with tarfile.open(archive, "r:gz") as tar:
            members = [(member, tar.extractfile(member).read() if member.isfile() else None)
                       for member in tar.getmembers()]
        with tarfile.open(original, "w:gz") as tar:
            for member, content in members:
                if member.name == "1/3/1.json":
                    content = b'{"fields":{"tampered":true}}'
                if content is None:
                    continue
                member.size = len(content)
                tar.addfile(member, BytesIO(content))
        shutil.move(str(original), str(archive))
        manifest_path = self.set_dir() / "manifest.json"
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        digest = load_module().sha256_file(archive)
        manifest["directories"]["configs"]["archiveSha256"] = digest
        manifest["directories"]["configs"]["archiveBytes"] = archive.stat().st_size
        manifest_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")

        verified = self.run_tool("verify", "--backup", str(self.set_dir()))
        self.assertEqual(verified.returncode, 0, "the refreshed archive hash is consistent")
        target = self.tmp / "restored-tamper"
        restored = self.run_tool("restore", "--backup", str(self.set_dir()),
                                 "--into", str(target), "--files-only")
        self.assertEqual(restored.returncode, 1)
        self.assertIn("does not match the manifest digest", restored.stderr)
        self.assertFalse((target / "configs/1/3/1.json").exists(),
                         "mismatching bytes must not land on disk")
        self.assertEqual(list((target / "configs/1/3").glob("*.partial")), [])

    def test_prune_plan_keeps_the_newest_set_per_day_and_week(self):
        module = load_module()
        stamps = sorted((datetime(2026, 9, day, hour, tzinfo=timezone.utc)
                         for day in (8, 9, 10, 14, 15, 16) for hour in (6, 12)), reverse=True)
        # 2026-09-14..16 is ISO week 38, 2026-09-07..13 is week 37 (Monday-start).
        keep, drop = module.prune_plan(stamps, keep_daily=2, keep_weekly=2)
        self.assertEqual(set(keep), {datetime(2026, 9, 16, 12, tzinfo=timezone.utc),
                                     datetime(2026, 9, 15, 12, tzinfo=timezone.utc),
                                     datetime(2026, 9, 10, 12, tzinfo=timezone.utc)})
        self.assertEqual(set(drop), set(stamps) - set(keep))
        self.assertEqual(len(keep) + len(drop), len(stamps), "every set is either kept or dropped")

        narrow_keep, _ = module.prune_plan(stamps, keep_daily=1, keep_weekly=1)
        self.assertEqual(narrow_keep, [datetime(2026, 9, 16, 12, tzinfo=timezone.utc)],
                         "with one day and one week, only the newest set of the newest week survives")

    def test_prune_dry_run_lists_without_deleting_and_apply_deletes(self):
        old = self.backup_dir / "apphub-backup-20260101T000000Z"
        new = self.backup_dir / "apphub-backup-20260102T000000Z"
        unknown = self.backup_dir / "not-a-backup"
        for directory in (old, new, unknown):
            directory.mkdir(parents=True)
        dry = self.run_tool("prune", "--backup-dir", str(self.backup_dir),
                            "--keep-daily", "1", "--keep-weekly", "1")
        self.assertEqual(dry.returncode, 0)
        summary = json.loads(dry.stdout)
        self.assertEqual(summary["delete"], [old.name])
        self.assertIn(unknown.name, summary["untouched"])
        self.assertTrue(old.exists() and new.exists())

        applied = self.run_tool("prune", "--backup-dir", str(self.backup_dir),
                                "--keep-daily", "1", "--keep-weekly", "1", "--apply")
        self.assertEqual(applied.returncode, 0)
        self.assertFalse(old.exists())
        self.assertTrue(new.exists())
        self.assertTrue(unknown.exists())

    def test_prune_refuses_to_delete_everything(self):
        self.backup_dir.mkdir()
        refused = self.run_tool("prune", "--backup-dir", str(self.backup_dir),
                                "--keep-daily", "0", "--keep-weekly", "0")
        self.assertEqual(refused.returncode, 1)
        self.assertIn("refusing to delete every backup", refused.stderr)


if __name__ == "__main__":
    unittest.main(verbosity=2)
