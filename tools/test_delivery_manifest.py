#!/usr/bin/env python3
"""Negative-path tests for tools/delivery-manifest.py.

Every check that guards the delivery claim gets a deliberate counterexample: a tampered
digest, a missing SHA256SUMS entry, a version mismatch, a launcher-less jar, a CI upload
path outside the reviewed allowlist, a raw-secret file dragged into an upload path, and a
planted token inside a covered surface. Secret literals are assembled at runtime so this
test file itself never contains one.
"""

import importlib.util
import json
import shutil
import tarfile
import tempfile
import unittest
import zipfile
from argparse import Namespace
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

spec = importlib.util.spec_from_file_location("delivery_manifest",
                                              ROOT / "tools/delivery-manifest.py")
delivery = importlib.util.module_from_spec(spec)
spec.loader.exec_module(delivery)


def write_jar(path: Path, version="1.2.3", launcher=True):
    with zipfile.ZipFile(path, "w") as archive:
        manifest = ("Manifest-Version: 1.0\r\n"
                    f"Implementation-Version: {version}\r\n"
                    "Start-Class: dev.apphub.test.Fixture\r\n"
                    "Spring-Boot-Version: 4.0.8\r\n"
                    "Build-Jdk-Spec: 21\r\n")
        archive.writestr("META-INF/MANIFEST.MF", manifest)
        if launcher:
            archive.writestr(
                "org/springframework/boot/loader/launch/PropertiesLauncher.class", "x")


def build_release(root: Path, version="1.2.3", launcher=True):
    release = root / "release"
    (release / "web/assets").mkdir(parents=True)
    write_jar(release / "apphub-api.jar", version, launcher)
    write_jar(release / "apphub-runner.jar", version)
    (release / "web/index.html").write_text("<html></html>\n")
    (release / "web/assets/a.js").write_text("console.log(1)\n")
    (release / "VERSION").write_text(version + "\n")
    entries = []
    for name in ("apphub-api.jar", "apphub-runner.jar"):
        entries.append((delivery.sha256_file(release / name), name))
    for path in sorted((release / "web").rglob("*")):
        if path.is_file():
            entries.append((delivery.sha256_file(path), path.relative_to(release).as_posix()))
    (release / "SHA256SUMS").write_text(delivery.render_sha256sums(entries))
    return release


def fixture_root(test_case) -> Path:
    temporary = tempfile.TemporaryDirectory()
    test_case.addCleanup(temporary.cleanup)
    return Path(temporary.name)


def build_repo_fixture(root: Path):
    """A miniature source tree with real deploy/bin/apphub-lib.sh and real share payload."""
    (root / "backend/apphub-api/target").mkdir(parents=True)
    (root / "backend/apphub-runner/target").mkdir(parents=True)
    (root / "backend/apphub-core/src/main/resources/db/migration").mkdir(parents=True)
    (root / "dist/assets").mkdir(parents=True)
    (root / "deploy/bin").mkdir(parents=True)
    write_jar(root / "backend/apphub-api/target/apphub-api-1.2.3.jar")
    write_jar(root / "backend/apphub-runner/target/apphub-runner-1.2.3.jar")
    (root / "backend/pom.xml").write_text(
        "  <artifactId>apphub-parent</artifactId>\n  <version>1.2.3</version>\n")
    (root / "dist/index.html").write_text("<html><script src=/assets/a.js></script></html>\n")
    (root / "dist/assets/a.js").write_text("console.log(1)\n")
    (root / "backend/apphub-core/src/main/resources/db/migration/V1__fixture.sql").write_text(
        "SELECT 1;\n")
    shutil.copy2(ROOT / "deploy/bin/apphub-lib.sh", root / "deploy/bin/apphub-lib.sh")
    for source_name, _ in delivery.SHARE_COPY:
        destination = root / source_name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / source_name, destination)
    return root


def build_ci_fixture(root: Path):
    """The real ci.yml plus the local equivalent of every uploaded surface."""
    workflow = root / ".github/workflows/ci.yml"
    workflow.parent.mkdir(parents=True)
    shutil.copy2(ROOT / ".github/workflows/ci.yml", workflow)
    gates = root / ".local/ci-gates"
    gates.mkdir(parents=True)
    (gates / "tools-unittest.txt").write_text("OK\n")
    (gates / "vitest-junit.xml").write_text("<testsuite tests=\"1\"/>\n")
    e2e = root / ".local/ci-e2e"
    (e2e / "playwright-report").mkdir(parents=True)
    (e2e / "playwright-report/index.html").write_text("<html></html>\n")
    (e2e / "test-results").mkdir()
    (e2e / "test-results/result.json").write_text("{}\n")
    (e2e / "shots").mkdir()
    (e2e / "shots/01.png").write_bytes(b"\x89PNG\r\n\x1a\n\x00binary")
    (e2e / "playwright-junit.xml").write_text("<testsuite tests=\"6\"/>\n")
    for name in ("api.log", "web.log", "seed.log"):
        (e2e / name).write_text("fixture log line\n")
    (e2e / "creds.env").write_text("FIXTURE_TOKEN=A1b2C3d4E5f6G7h8-AaBb\n")
    surefire = root / "backend/apphub-api/target/surefire-reports"
    surefire.mkdir(parents=True)
    (surefire / "TEST-fixture.xml").write_text("<testsuite tests=\"1\"/>\n")
    return root


class Sha256sumsTests(unittest.TestCase):
    def test_render_and_parse_roundtrip(self):
        entries = [("a" * 64, "apphub-api.jar"), ("b" * 64, "web/index.html")]
        text = delivery.render_sha256sums(entries)
        self.assertIn(f"{'a' * 64}  apphub-api.jar\n", text)
        parsed, problems = delivery.parse_sha256sums(text)
        self.assertEqual(problems, [])
        self.assertEqual(parsed, entries)

    def test_parse_accepts_binary_marker_and_rejects_junk(self):
        parsed, problems = delivery.parse_sha256sums(f"{'c' * 64} *file.bin\nnot a line\n")
        self.assertEqual(parsed, [("c" * 64, "file.bin")])
        self.assertEqual(len(problems), 1)


class VerifyReleaseTests(unittest.TestCase):
    def test_valid_release_passes(self):
        root = fixture_root(self)
        release = build_release(root)
        report, problems = delivery.verify_release(release)
        self.assertEqual(problems, [])
        self.assertTrue(report["versionMatch"])
        self.assertTrue(report["sha256sums"]["verified"])
        self.assertEqual(report["sha256sums"]["entries"], 4)
        self.assertTrue(report["jarManifests"]["apphub-api.jar"]["propertiesLauncher"])

    def test_tampered_web_file_is_rejected(self):
        root = fixture_root(self)
        release = build_release(root)
        (release / "web/assets/a.js").write_text("console.log(2)\n")
        _, problems = delivery.verify_release(release)
        self.assertTrue(any("digest mismatch" in problem for problem in problems), problems)

    def test_unlisted_file_is_rejected(self):
        root = fixture_root(self)
        release = build_release(root)
        (release / "web/extra.js").write_text("// sneaked in\n")
        _, problems = delivery.verify_release(release)
        self.assertTrue(any("misses release files" in problem for problem in problems), problems)

    def test_listing_a_missing_file_is_rejected(self):
        root = fixture_root(self)
        release = build_release(root)
        entries, _ = delivery.parse_sha256sums((release / "SHA256SUMS").read_text())
        (release / "web/index.html").unlink()
        _, problems = delivery.verify_release(release)
        self.assertTrue(any("does not exist on disk" in problem for problem in problems), problems)
        self.assertEqual(len(entries), 4)

    def test_version_mismatch_is_rejected(self):
        root = fixture_root(self)
        release = build_release(root, version="1.2.3")
        (release / "VERSION").write_text("9.9.9\n")
        report, problems = delivery.verify_release(release)
        self.assertFalse(report["versionMatch"])
        self.assertTrue(any("!= VERSION" in problem for problem in problems), problems)

    def test_missing_launcher_is_rejected(self):
        root = fixture_root(self)
        release = build_release(root, launcher=False)
        _, problems = delivery.verify_release(release)
        self.assertTrue(any("PropertiesLauncher" in problem for problem in problems), problems)

    def test_missing_release_directory_is_rejected(self):
        root = fixture_root(self)
        _, problems = delivery.verify_release(root / "absent")
        self.assertEqual(len(problems), 1)
        self.assertIn("does not exist", problems[0])


class ProjectVersionTests(unittest.TestCase):
    def test_parent_pom_version_is_not_the_spring_parent_version(self):
        text = ("  <parent>\n    <artifactId>spring-boot-starter-parent</artifactId>\n"
                "    <version>4.0.8</version>\n  </parent>\n"
                "  <artifactId>apphub-parent</artifactId>\n  <version>0.1.0-SNAPSHOT</version>\n")
        self.assertEqual(delivery.project_version(text), "0.1.0-SNAPSHOT")

    def test_absent_version_is_none(self):
        self.assertIsNone(delivery.project_version("<project/>"))


class SnapshotTests(unittest.TestCase):
    def test_members_exclude_build_state_and_local_state(self):
        root = fixture_root(self)
        for relative in ("src/a.ts", "docs/b.md", "node_modules/x.js",
                         "backend/apphub-core/target/b.jar", "dist/index.html",
                         ".local/ci-e2e/api.log", ".tools/jdk/bin/java",
                         "__pycache__/z.pyc", ".DS_Store", "pkg/__pycache__/q.pyc"):
            path = root / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("x\n")
        members = [path.relative_to(root).as_posix()
                   for path in delivery.snapshot_members(root, root)]
        self.assertEqual(members, ["docs/b.md", "src/a.ts"])

    def test_snapshot_info_reads_members_and_digest(self):
        root = fixture_root(self)
        source = root / "apphub-1.2.3-src.tar.gz"
        with tarfile.open(source, "w:gz") as archive:
            payload = root / "payload.txt"
            payload.write_text("x\n")
            archive.add(payload, arcname="apphub-1.2.3/payload.txt")
            archive.add(ROOT / "README.md", arcname="apphub-1.2.3/README.md")
        info = delivery.snapshot_info(source, root)
        self.assertEqual(info["fileCount"], 2)
        self.assertEqual(info["sha256"], delivery.sha256_file(source))
        self.assertEqual(info["bytes"], source.stat().st_size)


class StageTests(unittest.TestCase):
    def test_stage_runs_the_shipped_stage_release(self):
        root = build_repo_fixture(fixture_root(self))
        result = delivery.stage(Namespace(root=str(root), artifacts_root=str(root),
                                          output=str(root / ".local/delivery")))
        self.assertEqual(result, 0)
        release = root / ".local/delivery/release"
        self.assertEqual((release / "VERSION").read_text().strip(), "1.2.3")
        entries, problems = delivery.parse_sha256sums((release / "SHA256SUMS").read_text())
        self.assertEqual(problems, [])
        self.assertEqual([name for _, name in entries],
                         ["apphub-api.jar", "apphub-runner.jar",
                          "web/assets/a.js", "web/index.html"])
        share = root / ".local/delivery/share"
        self.assertTrue((share / "contracts/openapi.yaml").is_file())
        self.assertTrue((share / "importer/legacy-export.ts").is_file())
        self.assertTrue((share / "manuals/deployment.md").is_file())
        self.assertTrue((share / "migrations/V1__fixture.sql").is_file())
        snapshots = list((root / ".local/delivery/source").glob("apphub-1.2.3-src.tar.gz"))
        self.assertEqual(len(snapshots), 1)
        with tarfile.open(snapshots[0], "r:gz") as archive:
            names = archive.getnames()
        self.assertIn("apphub-1.2.3/backend/pom.xml", names)
        self.assertFalse(any("target/" in name for name in names), names)

    def test_stage_requires_exactly_one_jar_per_module(self):
        root = build_repo_fixture(fixture_root(self))
        write_jar(root / "backend/apphub-api/target/apphub-api-1.0.0.jar")
        with self.assertRaises(SystemExit):
            delivery.stage(Namespace(root=str(root), artifacts_root=str(root),
                                     output=str(root / ".local/delivery")))

    def test_stage_requires_a_frontend_build(self):
        root = build_repo_fixture(fixture_root(self))
        (root / "dist/index.html").unlink()
        with self.assertRaises(SystemExit):
            delivery.stage(Namespace(root=str(root), artifacts_root=str(root),
                                     output=str(root / ".local/delivery")))


class CiArtifactsTests(unittest.TestCase):
    def setUp(self):
        self.root = build_ci_fixture(fixture_root(self))
        self.security_scan = delivery.load_security_scan(ROOT)

    def read_workflow(self):
        return (self.root / ".github/workflows/ci.yml").read_text(encoding="utf-8")

    def test_reviewed_uploads_pass_with_zero_covered_findings(self):
        problems = []
        report = delivery.check_ci_artifacts(self.root, self.security_scan, problems)
        self.assertEqual(problems, [])
        self.assertTrue(report["staticCheck"]["allowlistOk"])
        self.assertEqual(report["coveredFindings"], 0)
        self.assertFalse(report["credsEnvCovered"])
        self.assertTrue(report["coveredFiles"] >= 10)
        covered_paths = {entry["path"] for entry in report["uncoveredScan"]["findings"]}
        self.assertTrue(covered_paths)
        self.assertTrue(all(path == ".local/ci-e2e/creds.env" for path in covered_paths))

    def test_creds_env_inside_an_upload_path_is_rejected(self):
        workflow = self.read_workflow().replace(
            "            .local/ci-e2e/seed.log\n",
            "            .local/ci-e2e/seed.log\n            .local/ci-e2e/creds.env\n")
        (self.root / ".github/workflows/ci.yml").write_text(workflow)
        problems = []
        report = delivery.check_ci_artifacts(self.root, self.security_scan, problems)
        self.assertTrue(any("forbidden" in problem for problem in problems), problems)
        self.assertTrue(report["credsEnvCovered"])
        self.assertTrue(any("raw-secret file" in problem for problem in problems), problems)

    def test_unknown_upload_is_rejected(self):
        workflow = self.read_workflow().replace(
            "  gate:\n",
            "  debug:\n    runs-on: ubuntu-latest\n    steps:\n"
            "      - uses: actions/upload-artifact@v4\n        with:\n"
            "          name: debug-bundle\n          path: .local/ci-e2e/**\n\n  gate:\n")
        (self.root / ".github/workflows/ci.yml").write_text(workflow)
        problems = []
        report = delivery.check_ci_artifacts(self.root, self.security_scan, problems)
        self.assertIn("debug/debug-bundle", report["staticCheck"]["unknownUploads"])
        self.assertFalse(report["staticCheck"]["allowlistOk"])
        self.assertTrue(any("allowlist" in problem for problem in problems), problems)

    def test_renamed_upload_is_rejected(self):
        workflow = self.read_workflow().replace("name: e2e-artifacts", "name: e2e-bundle")
        (self.root / ".github/workflows/ci.yml").write_text(workflow)
        problems = []
        report = delivery.check_ci_artifacts(self.root, self.security_scan, problems)
        self.assertIn("e2e/e2e-artifacts", report["staticCheck"]["missingUploads"])

    def test_empty_surface_is_rejected(self):
        shutil.rmtree(self.root / ".local/ci-gates")
        (self.root / ".local/ci-gates").mkdir()
        problems = []
        delivery.check_ci_artifacts(self.root, self.security_scan, problems)
        self.assertTrue(any("no local files" in problem for problem in problems), problems)

    def test_a_planted_token_inside_a_covered_surface_is_rejected(self):
        token = "gh" + "p_" + "A" * 40
        (self.root / ".local/ci-gates/tools-unittest.txt").write_text(f"token: {token}\n")
        problems = []
        report = delivery.check_ci_artifacts(self.root, self.security_scan, problems)
        self.assertEqual(report["coveredFindings"], 1)
        self.assertTrue(any("secret-shaped findings" in problem for problem in problems))
        self.assertNotIn(token, json.dumps(report))

    def test_resolve_surface_expands_globs_and_plain_paths(self):
        surefire = [path for path in
                    delivery.resolve_surface(self.root, "backend/**/target/surefire-reports/**")]
        self.assertEqual(len(surefire), 1)
        single = delivery.resolve_surface(self.root, ".local/ci-e2e/api.log")
        self.assertEqual(len(single), 1)
        self.assertEqual(delivery.resolve_surface(self.root, ".local/ci-e2e/absent.log"), [])


class SecretScanTests(unittest.TestCase):
    def setUp(self):
        self.security_scan = delivery.load_security_scan(ROOT)

    def test_binary_files_are_skipped_and_tokens_found(self):
        root = fixture_root(self)
        binary = root / "blob.bin"
        binary.write_bytes(b"\x00\x01secret-ish bytes")
        self.assertIsNone(delivery.scan_file(self.security_scan, binary))
        token = "sk-" + "a1B2" * 12
        planted = root / "leak.txt"
        planted.write_text(f"key = {token}\n")
        findings = delivery.scan_file(self.security_scan, planted)
        self.assertEqual([finding["rule"] for finding in findings], ["openai-key"])
        self.assertNotIn(token, json.dumps(findings))

    def test_delivery_scan_covers_release_and_share(self):
        root = fixture_root(self)
        delivery_dir = root / "delivery"
        (delivery_dir / "release").mkdir(parents=True)
        (delivery_dir / "share").mkdir()
        (delivery_dir / "release/VERSION").write_text("1.2.3\n")
        (delivery_dir / "release/blob.bin").write_bytes(b"\x00binary")
        (delivery_dir / "share/notes.txt").write_text("nothing here\n")
        summary = delivery.scan_delivery_set(delivery_dir, self.security_scan)
        self.assertEqual(summary["scannedFiles"], 3)
        self.assertEqual(summary["binarySkipped"], 1)
        self.assertEqual(summary["findings"], [])

    def test_tool_digests_only_lists_existing_files(self):
        digests = delivery.tool_digests(ROOT)
        self.assertIn("tools/delivery-manifest.py", digests)
        self.assertIn("deploy/bin/apphub-lib.sh", digests)
        for digest in digests.values():
            self.assertRegex(digest, r"^[0-9a-f]{64}$")


if __name__ == "__main__":
    unittest.main()
