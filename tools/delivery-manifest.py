#!/usr/bin/env python3
"""P6-09 delivery set: stage the production release layout and record its manifest.

`stage` calls the shipped `deploy/bin/apphub-lib.sh` `stage_release` function - the exact
code path apphub-install.sh/apphub-upgrade.sh use - so the release directory in the
delivery is produced by production code, not by a re-implementation. The rest of the
delivery (contracts, Flyway migrations, importer tool, manuals, source snapshot) is
assembled around it.

`record` independently verifies the staged release (layout, VERSION vs jar manifests,
SHA256SUMS recomputation and completeness, PropertiesLauncher), inventories versions and
dependency manifests, scans the delivery set with the P6-08 secret rules, and verifies
the CI-artifact claim both statically (the upload paths in ci.yml match a reviewed
allowlist and exclude secret-bearing files) and dynamically (the local equivalents of
every uploaded surface carry zero findings; raw secrets exist only in files no upload
path covers). The result is docs/evidence/P6/delivery-manifest.json.
"""

import argparse
import hashlib
import importlib.util
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import zipfile
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

RELEASE_REQUIRED = ("VERSION", "SHA256SUMS", "apphub-api.jar", "apphub-runner.jar")
RELEASE_UNTRACKED = ("VERSION", "SHA256SUMS")  # not listed inside SHA256SUMS itself
SHA256SUMS_RE = re.compile(r"^([0-9a-f]{64}) [ *](.+)$")
POM_VERSION_RE = re.compile(r"<artifactId>apphub-parent</artifactId>\s*<version>([^<]+)</version>")

# The delivery payload around the release directory: every entry is (source, share path).
SHARE_COPY = (
    ("docs/contracts/openapi.yaml", "contracts/openapi.yaml"),
    ("docs/contracts/http-api.md", "contracts/http-api.md"),
    ("docs/contracts/data-model.md", "contracts/data-model.md"),
    ("tools/legacy-export.ts", "importer/legacy-export.ts"),
    ("README.md", "manuals/README.md"),
    ("docs/deployment.md", "manuals/deployment.md"),
    ("docs/operations.md", "manuals/operations.md"),
    ("docs/backup-restore.md", "manuals/backup-restore.md"),
    ("docs/migration.md", "manuals/migration.md"),
    ("docs/runner-recovery.md", "manuals/runner-recovery.md"),
    ("docs/database.md", "manuals/database.md"),
    ("docs/architecture.md", "manuals/architecture.md"),
)
MIGRATION_SOURCE = "backend/apphub-core/src/main/resources/db/migration"

# The source snapshot is the complete repository tree minus build outputs and local
# state. docs/evidence stays in: the snapshot is the auditable source release.
SOURCE_EXCLUDE_DIRS = frozenset({".local", ".tools", "node_modules", "target", "dist",
                                 "__pycache__", ".git"})
SOURCE_EXCLUDE_FILES = frozenset({".DS_Store"})
SOURCE_EXCLUDE_SUFFIXES = (".pyc",)

# The reviewed CI upload allowlist. `record` fails closed when ci.yml uploads anything
# else, and the dynamic half of the check scans the local equivalent of each surface.
EXPECTED_UPLOADS = {
    ("backend", "surefire-reports"): ("backend/**/target/surefire-reports/**",),
    ("frontend", "frontend-test-artifacts"): (".local/ci-gates/**",),
    ("contracts", "contract-artifacts"): (".local/ci-gates/**",),
    ("e2e", "e2e-artifacts"): (".local/ci-e2e/playwright-report", ".local/ci-e2e/test-results",
                               ".local/ci-e2e/shots", ".local/ci-e2e/playwright-junit.xml",
                               ".local/ci-e2e/api.log", ".local/ci-e2e/web.log",
                               ".local/ci-e2e/seed.log"),
}
FORBIDDEN_UPLOAD_RE = re.compile(
    r"(?i)(creds\.env|secrets?\.env|(^|/)\.env($|\.)|\.pem$|\.p12$|\.jks$|\.keystore$|"
    r"id_rsa|id_ed25519|settings\.xml|\.npmrc|\.netrc|credentials|\.m2(/|$))")

# Local roots scanned for the covered/uncovered split of the CI-artifact claim.
UNCOVERED_SCAN_ROOTS = (".local/ci-e2e", ".local/ci-gates")


def utc_now():
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        for chunk in iter(lambda: stream.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def is_excluded(relative: Path) -> bool:
    if any(part in SOURCE_EXCLUDE_DIRS for part in relative.parts):
        return True
    if relative.name in SOURCE_EXCLUDE_FILES:
        return True
    return relative.name.endswith(SOURCE_EXCLUDE_SUFFIXES)


def snapshot_members(root: Path, base: Path):
    """Every file under base (base itself relative to root) that belongs to the source
    snapshot, in a stable order. Unreadable directories are skipped, not fatal."""
    collected = []
    for dirpath, dirnames, filenames in os.walk(base, topdown=True):
        current = Path(dirpath)
        dirnames[:] = sorted(name for name in dirnames
                             if name not in SOURCE_EXCLUDE_DIRS)
        relative_dir = current.relative_to(root)
        for name in sorted(filenames):
            candidate = current / name
            if is_excluded(relative_dir / name):
                continue
            collected.append(candidate)
    return collected


def parse_sha256sums(text: str):
    entries, problems = [], []
    for line_number, line in enumerate(text.splitlines(), start=1):
        if not line.strip():
            continue
        match = SHA256SUMS_RE.match(line)
        if not match:
            problems.append(f"SHA256SUMS line {line_number} is not a sha256sum entry")
            continue
        entries.append((match.group(1), match.group(2)))
    return entries, problems


def render_sha256sums(entries) -> str:
    return "".join(f"{digest}  {path}\n" for digest, path in entries)


def project_version(pom_text: str):
    match = POM_VERSION_RE.search(pom_text)
    return match.group(1) if match else None


def jar_info(path: Path) -> dict:
    with zipfile.ZipFile(path) as archive:
        names = archive.namelist()
        manifest = archive.read("META-INF/MANIFEST.MF").decode("utf-8", errors="replace")
    fields = {}
    for line in manifest.replace("\r\n", "\n").splitlines():
        key, separator, value = line.partition(": ")
        if separator and not line.startswith(" "):
            fields.setdefault(key.strip(), value.strip())
    return {
        "implementationVersion": fields.get("Implementation-Version"),
        "mainClass": fields.get("Main-Class"),
        "startClass": fields.get("Start-Class"),
        "springBootVersion": fields.get("Spring-Boot-Version"),
        "buildJdkSpec": fields.get("Build-Jdk-Spec"),
        "propertiesLauncher": ("org/springframework/boot/loader/launch/PropertiesLauncher.class"
                               in names),
    }


def verify_release(release_dir: Path) -> tuple:
    """Independent re-check of the release layout and digests (the drill additionally runs
    the shipped apphub-preflight.sh; this second layer catches drift in either)."""
    problems, report = [], {}
    if not release_dir.is_dir():
        return {"exists": False}, [f"release directory {release_dir} does not exist"]
    for name in RELEASE_REQUIRED:
        if not (release_dir / name).is_file():
            problems.append(f"release file {name} is missing")
    if not (release_dir / "web").is_dir():
        problems.append("release directory web/ is missing")

    version = None
    version_path = release_dir / "VERSION"
    if version_path.is_file():
        version = version_path.read_text(encoding="utf-8").strip()
        if not version or "\n" in version:
            problems.append("VERSION is not a single-line version label")
    report["version"] = version

    catalog = {}
    for path in sorted(release_dir.rglob("*")):
        if path.is_file() and not path.is_symlink():
            relative = path.relative_to(release_dir).as_posix()
            catalog[relative] = {"sha256": sha256_file(path), "bytes": path.stat().st_size}
    report["files"] = [{"path": name, **info} for name, info in catalog.items()]

    sums_path = release_dir / "SHA256SUMS"
    if sums_path.is_file():
        entries, sums_problems = parse_sha256sums(sums_path.read_text(encoding="utf-8"))
        problems += sums_problems
        listed = [name for _, name in entries]
        if len(listed) != len(set(listed)):
            problems.append("SHA256SUMS lists a file more than once")
        expected = sorted(set(catalog) - set(RELEASE_UNTRACKED))
        if sorted(listed) != expected:
            missing = sorted(set(expected) - set(listed))
            extra = sorted(set(listed) - set(expected))
            if missing:
                problems.append(f"SHA256SUMS misses release files: {missing}")
            if extra:
                problems.append(f"SHA256SUMS lists unknown files: {extra}")
        mismatched = []
        for digest, name in entries:
            found = catalog.get(name)
            if found is None:
                problems.append(f"SHA256SUMS entry {name} does not exist on disk")
            elif found["sha256"] != digest:
                mismatched.append(name)
        if mismatched:
            problems.append(f"SHA256SUMS digest mismatch for {mismatched}")
        report["sha256sums"] = {"sha256": sha256_file(sums_path), "entries": len(entries),
                                "verified": not sums_problems and not mismatched
                                            and sorted(listed) == expected}

    manifests = {}
    for name in ("apphub-api.jar", "apphub-runner.jar"):
        jar_path = release_dir / name
        if jar_path.is_file():
            try:
                manifests[name] = jar_info(jar_path)
            except zipfile.BadZipFile:
                problems.append(f"{name} is not a readable jar")
    report["jarManifests"] = manifests
    if version:
        for name, info in manifests.items():
            if info["implementationVersion"] != version:
                problems.append(f"{name} Implementation-Version "
                                f"{info['implementationVersion']!r} != VERSION {version!r}")
    api_manifest = manifests.get("apphub-api.jar", {})
    if api_manifest and not api_manifest.get("propertiesLauncher"):
        problems.append("apphub-api.jar lacks the Spring Boot PropertiesLauncher "
                        "(the SchemaMigrator upgrade entry point)")
    report["versionMatch"] = bool(version) and all(
        info["implementationVersion"] == version for info in manifests.values()) \
        and len(manifests) == 2
    return report, problems


def share_catalog(delivery: Path) -> list:
    share = delivery / "share"
    entries = []
    if not share.is_dir():
        return entries
    for path in sorted(share.rglob("*")):
        if path.is_file():
            entries.append({"group": path.relative_to(share).parts[0],
                            "path": path.relative_to(delivery).as_posix(),
                            "sha256": sha256_file(path), "bytes": path.stat().st_size})
    return entries


def snapshot_info(path: Path, root: Path) -> dict:
    with tarfile.open(path, "r:gz") as archive:
        members = [member for member in archive.getmembers() if member.isfile()]
    return {"file": path.relative_to(root).as_posix(), "sha256": sha256_file(path),
            "bytes": path.stat().st_size, "fileCount": len(members)}


def load_security_scan(root: Path):
    spec = importlib.util.spec_from_file_location("apphub_security_scan",
                                                  root / "tools/security-scan.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def scan_file(security_scan, path: Path):
    """None for binary files (NUL in the first 8 KiB), else the rule findings."""
    data = path.read_bytes()
    if b"\x00" in data[:8192]:
        return None
    return security_scan.scan_text(data.decode("utf-8", errors="replace"), path)


def resolve_surface(root: Path, pattern: str) -> list:
    pattern = pattern.rstrip("/")
    found = []
    if pattern.endswith("/**"):
        for base in root.glob(pattern[:-3]):
            if base.is_dir():
                found += [path for path in base.rglob("*") if path.is_file()]
            elif base.is_file():
                found.append(base)
    else:
        candidate = root / pattern
        if candidate.is_dir():
            found += [path for path in candidate.rglob("*") if path.is_file()]
        elif candidate.is_file():
            found.append(candidate)
    return sorted(set(found))


def parse_ci_uploads(workflow_text: str):
    import yaml
    document = yaml.safe_load(workflow_text)
    uploads = []
    for job, definition in (document.get("jobs") or {}).items():
        for step in (definition.get("steps") or []):
            uses = str(step.get("uses") or "")
            if not uses.startswith("actions/upload-artifact@"):
                continue
            with_block = step.get("with") or {}
            paths = with_block.get("path")
            if isinstance(paths, str):
                paths = paths.splitlines()
            uploads.append({"job": str(job), "artifact": str(with_block.get("name") or ""),
                            "paths": [line.strip() for line in (paths or []) if line.strip()]})
    return uploads


def check_ci_artifacts(root: Path, security_scan, problems: list) -> dict:
    workflow = root / ".github/workflows/ci.yml"
    report = {"workflow": workflow.relative_to(root).as_posix() if workflow.is_file() else None}
    if not workflow.is_file():
        problems.append("ci.yml is missing; the CI-artifact check cannot run")
        return report
    report["workflowSha256"] = sha256_file(workflow)
    uploads = parse_ci_uploads(workflow.read_text(encoding="utf-8"))

    expected_pairs = {(job, artifact): list(paths)
                      for (job, artifact), paths in EXPECTED_UPLOADS.items()}
    seen = {}
    for upload in uploads:
        key = (upload["job"], upload["artifact"])
        seen[key] = upload["paths"]
    unknown = sorted(f"{job}/{artifact}" for (job, artifact) in seen
                     if (job, artifact) not in expected_pairs)
    missing = sorted(f"{job}/{artifact}" for (job, artifact) in expected_pairs
                     if (job, artifact) not in seen)
    forbidden = []
    for (job, artifact), paths in seen.items():
        for pattern in paths:
            if FORBIDDEN_UPLOAD_RE.search(pattern):
                forbidden.append(f"{job}/{artifact}:{pattern}")
    if unknown:
        problems.append(f"ci.yml uploads artifacts outside the reviewed allowlist: {unknown}")
    if missing:
        problems.append(f"ci.yml no longer uploads every reviewed artifact: missing {missing}")
    if forbidden:
        problems.append(f"ci.yml upload paths match the forbidden secret-bearing list: {forbidden}")
    report["uploadSteps"] = [{"job": job, "artifact": artifact, "paths": paths}
                             for (job, artifact), paths in sorted(seen.items())]
    report["staticCheck"] = {"allowlistOk": not unknown and not missing,
                             "unknownUploads": unknown, "missingUploads": missing,
                             "forbiddenPaths": forbidden}

    covered = set()
    per_file = {}
    surfaces = []
    for (job, artifact), patterns in sorted(seen.items()):
        for pattern in patterns:
            files = resolve_surface(root, pattern)
            surface_findings = 0
            for path in files:
                if path not in per_file:
                    findings = scan_file(security_scan, path)
                    per_file[path] = len(findings or [])
                surface_findings += per_file[path]
            covered.update(files)
            surfaces.append({"upload": f"{job}/{artifact}", "pattern": pattern,
                             "files": len(files), "findings": surface_findings})
            if not files:
                problems.append(f"CI upload surface {pattern} has no local files; "
                                "its contents cannot be verified")
    # One file can sit under several uploads (both frontend and contracts upload
    # .local/ci-gates); findings are counted once per file for the gate verdict.
    covered_findings = sum(per_file.values())
    if covered_findings:
        problems.append(f"CI upload surfaces carry {covered_findings} secret-shaped findings")

    uncovered = {"roots": list(UNCOVERED_SCAN_ROOTS), "files": 0, "binarySkipped": 0,
                 "findings": []}
    for scan_root in UNCOVERED_SCAN_ROOTS:
        base = root / scan_root
        if not base.is_dir():
            continue
        for path in sorted(base.rglob("*")):
            if not path.is_file() or path in covered:
                continue
            uncovered["files"] += 1
            findings = scan_file(security_scan, path)
            if findings is None:
                uncovered["binarySkipped"] += 1
                continue
            for finding in findings:
                uncovered["findings"].append(
                    {"path": path.relative_to(root).as_posix(), "rule": finding["rule"]})

    report["surfaces"] = surfaces
    report["coveredFiles"] = len(covered)
    report["coveredFindings"] = covered_findings
    report["uncoveredScan"] = uncovered
    creds_env = root / ".local/ci-e2e/creds.env"
    report["credsEnvCovered"] = creds_env.is_file() and creds_env in covered
    if report["credsEnvCovered"]:
        problems.append("a raw-secret file (.local/ci-e2e/creds.env) is inside an upload path")
    return report


def scan_delivery_set(delivery: Path, security_scan) -> dict:
    summary = {"scannedFiles": 0, "binarySkipped": 0, "findings": []}
    for base_name in ("release", "share"):
        base = delivery / base_name
        if not base.is_dir():
            continue
        for path in sorted(base.rglob("*")):
            if not path.is_file():
                continue
            summary["scannedFiles"] += 1
            findings = scan_file(security_scan, path)
            if findings is None:
                summary["binarySkipped"] += 1
                continue
            for finding in findings:
                summary["findings"].append(
                    {"path": path.relative_to(delivery).as_posix(), "rule": finding["rule"]})
    return summary


def tool_digests(root: Path) -> dict:
    names = ("tools/delivery-manifest.py", "tools/rebuild-drill.py", "tools/security-scan.py",
             "deploy/bin/apphub-lib.sh", "deploy/bin/apphub-preflight.sh")
    digests = {}
    for name in names:
        path = root / name
        if path.is_file():
            digests[name] = sha256_file(path)
    return digests


def stage(arguments) -> int:
    root = Path(arguments.root).resolve()
    artifacts = Path(arguments.artifacts_root).resolve()
    delivery = Path(arguments.output)
    if not delivery.is_absolute():
        delivery = root / delivery
    delivery = delivery.resolve()
    release = delivery / "release"

    api_candidates = sorted((artifacts / "backend/apphub-api/target").glob("apphub-api-*.jar"))
    runner_candidates = sorted((artifacts / "backend/apphub-runner/target")
                               .glob("apphub-runner-*.jar"))
    web = artifacts / "dist"
    if len(api_candidates) != 1 or len(runner_candidates) != 1:
        raise SystemExit("expected exactly one apphub-api-*.jar and one apphub-runner-*.jar "
                         f"under {artifacts}/backend/*/target (found {len(api_candidates)} and "
                         f"{len(runner_candidates)}); run the package build first")
    if not (web / "index.html").is_file():
        raise SystemExit(f"{web} has no index.html; run the frontend build first")

    shutil.rmtree(delivery, ignore_errors=True)
    release.mkdir(parents=True)
    (delivery / "share").mkdir()
    (delivery / "source").mkdir()

    library = root / "deploy/bin/apphub-lib.sh"
    command = ['sh', '-c', '. "$1"\nstage_release "$2" "$3" "$4" "$5"', 'sh', str(library),
               str(release), str(api_candidates[0]), str(runner_candidates[0]), str(web)]
    result = subprocess.run(command, cwd=root, capture_output=True, text=True)
    if result.returncode != 0:
        raise SystemExit(f"stage_release failed ({result.returncode}): "
                         f"{(result.stderr or result.stdout).strip()[-400:]}")
    version = (release / "VERSION").read_text(encoding="utf-8").strip()
    print(f"release staged by deploy/bin/apphub-lib.sh stage_release: version {version}")

    for source_name, target_name in SHARE_COPY:
        source = root / source_name
        if not source.is_file():
            raise SystemExit(f"share payload source {source_name} is missing")
        destination = delivery / "share" / target_name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(source, destination)
    migrations = sorted((root / MIGRATION_SOURCE).glob("*.sql"))
    if not migrations:
        raise SystemExit(f"no Flyway migrations under {MIGRATION_SOURCE}")
    (delivery / "share/migrations").mkdir()
    for migration in migrations:
        shutil.copy2(migration, delivery / "share/migrations" / migration.name)

    snapshot = delivery / "source" / f"apphub-{version}-src.tar.gz"
    with tarfile.open(snapshot, "w:gz") as archive:
        for path in snapshot_members(root, root):
            archive.add(path, arcname=f"apphub-{version}/{path.relative_to(root).as_posix()}")
    print(f"source snapshot: {os.path.relpath(snapshot, root)} "
          f"({snapshot.stat().st_size} bytes, {len(snapshot_members(root, root))} files)")
    print(f"delivery staged under {os.path.relpath(delivery, root)}")
    return 0


def record(arguments) -> int:
    root = Path(arguments.root).resolve()
    delivery = Path(arguments.delivery)
    if not delivery.is_absolute():
        delivery = root / delivery
    delivery = delivery.resolve()
    output = Path(arguments.output)
    if not output.is_absolute():
        output = root / output
    output = output.resolve()
    problems = []
    security_scan = load_security_scan(root)

    release_report, release_problems = verify_release(delivery / "release")
    problems += release_problems
    share = share_catalog(delivery)
    if not share:
        problems.append("the delivery has no share payload")

    openapi = delivery / "share/contracts/openapi.yaml"
    endpoints = []
    if openapi.is_file():
        endpoints = sorted(set(re.findall(r'"(/admin/imports[^"]*)"',
                                          openapi.read_text(encoding="utf-8"))))

    snapshots = sorted((delivery / "source").glob("apphub-*-src.tar.gz"))
    source = {}
    if len(snapshots) == 1:
        source = snapshot_info(snapshots[0], root)
    else:
        problems.append(f"expected exactly one source snapshot, found {len(snapshots)}")

    pom_version = None
    pom = root / "backend/pom.xml"
    if pom.is_file():
        pom_version = project_version(pom.read_text(encoding="utf-8"))
    frontend_version = None
    package_json = root / "package.json"
    if package_json.is_file():
        frontend_version = json.loads(package_json.read_text(encoding="utf-8")).get("version")

    dependency_problems = []
    maven = security_scan.maven_coordinates(root, dependency_problems)
    npm = security_scan.npm_packages(root, dependency_problems)
    problems += dependency_problems
    maven_sources = []
    for path in sorted(root.glob("backend/*/target/security-deps.txt")):
        maven_sources.append({"path": path.relative_to(root).as_posix(),
                              "sha256": sha256_file(path)})
    lockfile = root / "package-lock.json"
    dependencies = {
        "maven": {"coordinates": len(maven), "sources": maven_sources},
        "npm": {"packages": len(npm),
                "lockfile": {"path": "package-lock.json",
                             "sha256": sha256_file(lockfile) if lockfile.is_file() else None}},
    }

    ci = check_ci_artifacts(root, security_scan, problems)
    secrets = scan_delivery_set(delivery, security_scan)
    if secrets["findings"]:
        problems.append(f"the delivery set carries {len(secrets['findings'])} secret-shaped findings")

    version = release_report.get("version")
    if version and pom_version and version != pom_version:
        problems.append(f"release VERSION {version} != backend/pom.xml version {pom_version}")

    catalog = release_report.get("files") or []
    digest_lines = [f"{info['path']}|{info['sha256']}" for info in catalog]
    digest_lines += [f"{entry['path']}|{entry['sha256']}" for entry in share]
    if source.get("sha256"):
        digest_lines.append(f"{source['file']}|{source['sha256']}")
    set_digest = hashlib.sha256("\n".join(sorted(digest_lines)).encode()).hexdigest()

    checks = [
        {"id": "release-layout-and-version", "result":
            "passed" if not release_problems and release_report.get("versionMatch") else "failed",
         "detail": {"requiredFiles": list(RELEASE_REQUIRED), "version": version,
                    "versionMatch": release_report.get("versionMatch")}},
        {"id": "sha256sums-recomputed-complete", "result":
            "passed" if release_report.get("sha256sums", {}).get("verified") else "failed",
         "detail": release_report.get("sha256sums")},
        {"id": "delivery-set-secret-scan", "result":
            "passed" if not secrets["findings"] else "failed", "detail": secrets},
        {"id": "ci-uploads-reviewed-allowlist", "result":
            "passed" if ci.get("staticCheck", {}).get("allowlistOk") else "failed",
         "detail": ci.get("staticCheck")},
        {"id": "ci-upload-surfaces-secret-scan", "result":
            "passed" if ci.get("coveredFindings") == 0 else "failed",
         "detail": {"coveredFiles": ci.get("coveredFiles"), "surfaces": ci.get("surfaces")}},
        {"id": "dependencies-inventoried", "result":
            "passed" if maven and npm else "failed",
         "detail": {"mavenCoordinates": len(maven), "npmPackages": len(npm)}},
    ]
    status = "passed" if not problems else "failed"
    document = {
        "id": "P6-09-delivery-manifest",
        "recordedAtUtc": utc_now(),
        "status": status,
        "deliveryVersion": version,
        "deliveryRoot": os.path.relpath(delivery, root),
        "deliverySetDigest": set_digest,
        "release": {
            "layout": list(RELEASE_REQUIRED) + ["web/"],
            "producedBy": "deploy/bin/apphub-lib.sh stage_release (shipped function)",
            **release_report,
        },
        "share": {"files": share,
                  "migrations": [entry["path"] for entry in share
                                 if entry["group"] == "migrations"],
                  "importer": {"exportTool": "share/importer/legacy-export.ts",
                               "endpoints": endpoints,
                               "packageFormat": "share/manuals/migration.md"}},
        "sourceSnapshot": {**source, "excludes": {"directories": sorted(SOURCE_EXCLUDE_DIRS),
                                                  "files": sorted(SOURCE_EXCLUDE_FILES)}},
        "versions": {"release": version, "backendPom": pom_version, "frontend": frontend_version},
        "dependencies": dependencies,
        "ciArtifacts": ci,
        "checks": checks,
        "problems": problems,
        "tools": tool_digests(root),
        "rebuildVerification": "docs/evidence/P6/rebuild-verification.txt",
        "notCovered": [
            "GitHub Actions itself: the check runs against the YAML upload definition and the "
            "local equivalents of the uploaded surfaces; the real run archives are not fetched",
            "byte-for-byte reproducible builds: digests pin this build's artifacts (jar entries "
            "carry build timestamps); rebuild equality is not claimed",
            "the production host steps (systemd, nginx, TLS, OS least privilege): P6-03 field "
            "execution stays deferred; this manifest verifies the release contract and the "
            "isolated Linux run",
            "container images: the delivery ships jars, static web and source only",
            "the real legacy export/import (P2-04/P2-05 field runs) remain operator-gated",
        ],
    }
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(document, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"manifest -> {os.path.relpath(output, root)} ({status})")
    for check in checks:
        print(f"  CHECK {check['id']}: {check['result']}")
    for problem in problems:
        print(f"  PROBLEM {problem}")
    return 0 if status == "passed" else 1


def main(argv=None):
    parser = argparse.ArgumentParser(prog="delivery-manifest.py", description=__doc__.splitlines()[0])
    subparsers = parser.add_subparsers(dest="command", required=True)

    stage_parser = subparsers.add_parser("stage", help="stage the delivery set")
    stage_parser.add_argument("--root", default=str(ROOT))
    stage_parser.add_argument("--artifacts-root", default=None,
                              help="where backend/*/target and dist come from (defaults to root)")
    stage_parser.add_argument("--output", default=".local/delivery")

    record_parser = subparsers.add_parser("record", help="verify and record the manifest")
    record_parser.add_argument("--root", default=str(ROOT))
    record_parser.add_argument("--delivery", default=".local/delivery")
    record_parser.add_argument("--output", default="docs/evidence/P6/delivery-manifest.json")

    arguments = parser.parse_args(argv)
    if arguments.command == "stage":
        if arguments.artifacts_root is None:
            arguments.artifacts_root = arguments.root
        return stage(arguments)
    return record(arguments)


if __name__ == "__main__":
    sys.exit(main())
