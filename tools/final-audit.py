#!/usr/bin/env python3
"""P7-08 final delivery audit: verify the P0-P7 acceptance evidence chain, re-hash the
delivered source/package digests, run the OpenAPI/migration/importer/test/CI/deploy/
monitoring/backup/cutover checkers, and re-execute the key security and recovery suites.

The audit is machine-only: it records what it can verify, and it never fills in the human
reviewer or the conclusion (不预填通过). Human approval and external acceptance stay empty;
the production cutover, the maintenance window and the single-writer confirmation cannot be
performed by this tool.

Subcommands:
  verify    run every check and write .local/p708-audit/steps/verify.json (fail-closed)
  evidence  write docs/evidence/P7/final-acceptance.json (refuses when verify failed)
  index     refresh docs/evidence/index.json: final matrix and evidence checksum manifest
  run       verify -> evidence -> index
  status    show which steps exist

Run with an interpreter that carries PyYAML (the checker subprocesses need it), e.g.:
  .tools/contract-venv/bin/python -B tools/final-audit.py run
"""

import argparse
import hashlib
import importlib.util
import io
import json
import os
import re
import subprocess
import sys
import tarfile
import time
import unittest
from datetime import datetime, timezone
from pathlib import Path

sys.dont_write_bytecode = True

ROOT = Path(__file__).resolve().parent.parent

AUDIT_ID = "P7-08"
EXECUTOR = "Qoder automated final delivery audit"
ACCEPTANCE_MD = "docs/acceptance.md"
EVIDENCE_DIR = "docs/evidence"
FINAL_ACCEPTANCE = "docs/evidence/P7/final-acceptance.json"
INDEX_JSON = "docs/evidence/index.json"
DELIVERY_MANIFEST = "docs/evidence/P6/delivery-manifest.json"
DELIVERY_ROOT = ".local/delivery"
REBUILD_VERIFICATION = "docs/evidence/P6/rebuild-verification.txt"
CI_WORKFLOW = ".github/workflows/ci.yml"
MIGRATION_DIR = "backend/apphub-core/src/main/resources/db/migration"
IMPORTER_SOURCE = "tools/legacy-export.ts"
STATE_NAME = ".local/p708-audit"

STAGE_DIRS = ("P0", "P1", "P2", "P3", "P4", "P5", "P6", "P7")
STATUS_WORDS = ("implementation-reviewed", "passed-automated", "pending")

# The two record files of this audit: final-acceptance.json is this record, index.json
# carries no self-checksum. Both are excluded from the evidence checksum manifest and from
# the stage inventory, so the manifest is stable across the three steps of one run.
EVIDENCE_RECORDS = (FINAL_ACCEPTANCE, INDEX_JSON)

# Registered rehearsal variants. The maintenance-window record (P7-03) and the post-cutover
# single-writer confirmation (P7-05) cannot exist without the approved human execution;
# the isolated rehearsal records are registered under the -drill names and the audit accepts
# them only through this table - any other promised name must exist exactly.
REHEARSAL_VARIANTS = {
    "E/P7/final-import-reconciliation.json": {
        "variant": "docs/evidence/P7/final-import-reconciliation-drill.json",
        "reason": ("the maintenance-window freeze/export/idempotent-import path requires the "
                   "approved window that has not been executed; the isolated rehearsal record "
                   "with the two exports, the idempotent import and the reconciliation stands "
                   "in for this audit, and the production record remains to be produced under "
                   "the promised name"),
    },
    "E/P7/single-writer-service-inventory.json": {
        "variant": "docs/evidence/P7/single-writer-service-inventory-drill.json",
        "reason": ("the post-cutover single-writer confirmation requires the real cutover; the "
                   "loopback rehearsal with the four-dimension inspection and the fail-closed "
                   "release matrix stands in for this audit"),
    },
}

# Promised names produced by this audit itself.
SELF_PRODUCTS = {
    "E/P7/final-acceptance.json": "produced by this audit's evidence step",
    "E/index.json": "updated by this audit's index step (the index has no self-checksum)",
}

# The key safety and recovery suites re-executed by the final audit. Every path is pinned;
# a missing suite is a refusal, never a silent skip.
RETEST_GROUPS = {
    "security": ("tools/test_security_scan.py",),
    "recovery": ("tools/test_apphub_backup.py", "tools/test_restore_drill.py"),
    "writeFaceBoundary": ("tools/test_cutover_abort_drill.py",
                          "tools/test_single_writer_inventory.py",
                          "tools/test_final_import_drill.py"),
}
RETEST_CHECK_NAMES = {
    "security": "securityRetest",
    "recovery": "recoveryRetest",
    "writeFaceBoundary": "writeFaceBoundaryRetest",
}

# The P7 evidence chain: every record must carry its own truthful verdict field.
P7_CHAIN = (
    ("cutover-checklist.json", "status", "passed"),
    ("trial-observation.json", "verdict", "pass"),
    ("final-import-reconciliation-drill.json", "verdict", "pass"),
    ("cutover-abort-and-recovery.json", "verdict", "pass"),
    ("single-writer-service-inventory-drill.json", "verdict", "pass"),
    ("limitations-acknowledgement.json", "status", "passed"),
    ("scope-consistency-review.json", "status", "passed"),
)

DOCUMENT_SNAPSHOT = (
    "docs/acceptance.md",
    "docs/architecture.md",
    "docs/cutover.md",
    "docs/known-limitations.md",
    "docs/deployment.md",
    "docs/operations.md",
    "docs/backup-restore.md",
    "docs/migration.md",
    "docs/runner-recovery.md",
    "docs/contracts/openapi.yaml",
    "docs/contracts/http-api.md",
    "docs/contracts/data-model.md",
)

# The document checksum sets refreshed in the index (same keys the ledger already carries).
INDEX_DOCUMENT_CHECKS = ("docs/architecture.md", "docs/acceptance.md",
                         "docs/contracts/http-api.md", "docs/contracts/data-model.md")
INDEX_ADDITIONAL_DOCUMENTS = ("docs/contracts/openapi.yaml", "docs/deployment.md")

HUMAN_REVIEW_TEMPLATE = {
    "reviewer": None,
    "decision": None,
    "recordedAt": None,
    "note": ("the machine audit records verifiable facts only; the real reviewer and the "
             "conclusion are recorded by the human review and are not filled in here "
             "(不预填通过)"),
}

REQUIRED_CHECKS = (
    "repositoryMarkers",
    "runtimeDependencies",
    "acceptanceMatrixParsed",
    "promisedEvidenceResolved",
    "stageInventoryCollected",
    "indexManifestAgreement",
    "documentSnapshotTaken",
    "deliveryPackageReverified",
    "ciGateUnsoftened",
    "openapiStructure",
    "migrationsDelivered",
    "importerDelivered",
    "testEvidencePresent",
    "deployConfigCheck",
    "monitoringConfigCheck",
    "cutoverPlanCheck",
    "limitationsStatementCheck",
    "scopeConsistencyCheck",
    "p7EvidenceChain",
    "securityRetest",
    "recoveryRetest",
    "writeFaceBoundaryRetest",
    "humanBoundariesKept",
)

CHECKER_STEPS = (
    ("deployConfigCheck", "tools/check-deploy-config.py", "deploy-config",
     ("status", "problems", "files")),
    ("monitoringConfigCheck", "tools/check-monitoring-config.py", "monitoring-config",
     ("status", "problems", "alerts", "files")),
    ("cutoverPlanCheck", "tools/check-cutover-plan.py", "cutover-plan",
     ("status", "problems", "sections", "gates", "owners", "serviceTakeovers",
      "failureBranches", "plan")),
    ("limitationsStatementCheck", "tools/check-known-limitations.py", "known-limitations",
     ("status", "problems", "sections", "limitations", "outOfScope")),
    ("scopeConsistencyCheck", "tools/check-scope-consistency.py", "scope-consistency",
     ("status", "problems", "constraints")),
)


def utc_now():
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def utc_iso():
    return datetime.now(timezone.utc).isoformat()


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        for chunk in iter(lambda: stream.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def display_path(path):
    """Relative display when the path is under the repository root, absolute otherwise."""
    try:
        return str(Path(path).relative_to(ROOT))
    except ValueError:
        return str(path)


def state_dir():
    override = os.environ.get("APPHUB_P708_STATE_DIR")
    return Path(override) if override else ROOT / STATE_NAME


def save_json(path, payload, sort_keys=True):
    Path(path).parent.mkdir(parents=True, exist_ok=True)
    Path(path).write_text(json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=sort_keys)
                          + "\n", encoding="utf-8")


def read_json(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def save_step(name, payload):
    save_json(state_dir() / "steps" / f"{name}.json", payload)


def load_step(name):
    path = state_dir() / "steps" / f"{name}.json"
    if not path.is_file():
        raise SystemExit(f"step {name} is missing; run the previous subcommand first "
                         f"(expected {display_path(path)})")
    return read_json(path)


def contains_text(value, needle):
    """True when the needle appears as a substring anywhere in a nested JSON value."""
    if isinstance(value, str):
        return needle in value
    if isinstance(value, dict):
        return any(contains_text(item, needle) for item in value.values())
    if isinstance(value, list):
        return any(contains_text(item, needle) for item in value)
    return False


def parse_acceptance(text):
    """The 63-row acceptance matrix: id, evidence cell and status word per row.

    Strict on purpose: a duplicate id, an unknown status word, a row without promised
    evidence or a malformed table row refuses the audit instead of being skipped."""
    rows = []
    for line in text.splitlines():
        if not re.match(r"^\| P\d-\d{2} \|", line):
            continue
        cells = [cell.strip() for cell in line.split("|")]
        if len(cells) < 6:
            raise SystemExit(f"acceptance row is not a five-column table row: {line!r}")
        acceptance_id, condition, evidence_cell, status_cell = cells[1], cells[2], cells[3], cells[4]
        status_word = status_cell.split("（")[0].strip()
        if status_word not in STATUS_WORDS:
            raise SystemExit(f"{acceptance_id}: unknown status word {status_word!r}")
        paths = re.findall(r"`(E/[^`]+)`", evidence_cell)
        if not paths:
            raise SystemExit(f"{acceptance_id}: no promised evidence path in the evidence cell")
        rows.append({"id": acceptance_id, "condition": condition, "evidenceCell": evidence_cell,
                     "statusWord": status_word, "paths": paths})
    if not rows:
        raise SystemExit("no acceptance rows were parsed from docs/acceptance.md")
    ids = [row["id"] for row in rows]
    if len(ids) != len(set(ids)):
        duplicates = sorted({item for item in ids if ids.count(item) > 1})
        raise SystemExit(f"duplicate acceptance ids in docs/acceptance.md: {duplicates}")
    return rows


def acceptance_matrix(rows):
    by_status, by_stage = {}, {}
    for row in rows:
        stage = row["id"][:2]
        by_status[row["statusWord"]] = by_status.get(row["statusWord"], 0) + 1
        stage_counts = by_stage.setdefault(stage, {"total": 0})
        stage_counts["total"] += 1
        stage_counts[row["statusWord"]] = stage_counts.get(row["statusWord"], 0) + 1
    return {
        "total": len(rows),
        "byStatus": by_status,
        "byStage": by_stage,
        "pendingRows": [row["id"] for row in rows if row["statusWord"] == "pending"],
        "rows": [{"id": row["id"], "statusWord": row["statusWord"],
                  "promisedPaths": row["paths"]} for row in rows],
    }


def matrix_summary(matrix):
    by_status = matrix.get("byStatus", {})
    return {
        "implementationReviewed": by_status.get("implementation-reviewed", 0),
        "passedAutomated": by_status.get("passed-automated", 0),
        "pending": by_status.get("pending", 0),
        "externallyAccepted": 0,
        "byStage": matrix.get("byStage", {}),
    }


def resolve_promised_evidence(rows, root):
    """Resolve every promised evidence path: exact file, registered rehearsal variant, this
    audit's own output, or - only for rows still pending - a recorded absence. Anything else
    is a problem: a non-pending row without its evidence must refuse the audit."""
    items, problems = [], []
    for row in rows:
        for promised in row["paths"]:
            item = {"acceptanceId": row["id"], "statusWord": row["statusWord"], "promised": promised}
            if promised in SELF_PRODUCTS:
                item.update({"resolution": "self-produced", "note": SELF_PRODUCTS[promised]})
            elif promised in REHEARSAL_VARIANTS:
                variant = REHEARSAL_VARIANTS[promised]
                variant_path = root / variant["variant"]
                if variant_path.is_file():
                    item.update({"resolution": "rehearsal-variant", "file": variant["variant"],
                                 "sha256": sha256_file(variant_path),
                                 "bytes": variant_path.stat().st_size,
                                 "reason": variant["reason"]})
                else:
                    item.update({"resolution": "missing",
                                 "reason": "the registered rehearsal variant is absent"})
                    problems.append(f"{row['id']}: promised evidence {promised} has no file "
                                    f"(registered variant {variant['variant']} is absent)")
            else:
                target = f"{EVIDENCE_DIR}/{promised[2:]}"
                path = root / target
                if path.is_file():
                    item.update({"resolution": "exact", "file": target,
                                 "sha256": sha256_file(path), "bytes": path.stat().st_size})
                elif row["statusWord"] == "pending":
                    item.update({"resolution": "pending-absent",
                                 "reason": "the row is still pending; the audit records the "
                                           "absence instead of requiring the file"})
                else:
                    item.update({"resolution": "missing",
                                 "reason": "no exact file and no registered rehearsal variant"})
                    problems.append(f"{row['id']}: promised evidence {promised} is unresolved")
            items.append(item)
    return items, problems


def resolution_summary(items):
    counts = {}
    for item in items:
        counts[item["resolution"]] = counts.get(item["resolution"], 0) + 1
    return counts


def stage_inventory(root):
    """Per-stage file count, byte count, per-file SHA-256 and one aggregate digest per stage.
    The two P7-08 record files are excluded so the manifest is stable across one run."""
    stages, files, total_bytes = {}, [], 0
    excluded = set(EVIDENCE_RECORDS)
    for stage in STAGE_DIRS:
        directory = root / EVIDENCE_DIR / stage
        if not directory.is_dir():
            raise SystemExit(f"evidence stage directory {display_path(directory)} is missing")
        entries = []
        for path in sorted(item for item in directory.iterdir() if item.is_file()):
            relative = f"{EVIDENCE_DIR}/{stage}/{path.name}"
            if relative in excluded:
                continue
            entries.append({"path": relative, "bytes": path.stat().st_size,
                            "sha256": sha256_file(path)})
        digest = hashlib.sha256()
        for entry in entries:
            digest.update(f"{entry['path']} {entry['sha256']}\n".encode())
        stage_bytes = sum(entry["bytes"] for entry in entries)
        stages[stage] = {"files": len(entries), "bytes": stage_bytes,
                         "sha256": digest.hexdigest()}
        files.extend(entries)
        total_bytes += stage_bytes
    return {"stages": stages, "totals": {"files": len(files), "bytes": total_bytes},
            "files": files}


def index_agreement(root):
    """Recompute every checksum the P0/P1 index entries already claim; a mismatch means some
    evidence file changed after the index recorded it, which must refuse the audit."""
    index = read_json(root / INDEX_JSON)
    problems = []
    checked = 0
    for entry in index.get("entries", []):
        pairs = [(entry.get("evidence"), entry.get("sha256"))]
        pairs += [(item.get("path"), item.get("sha256"))
                  for item in entry.get("supportingEvidence", [])]
        for relative, expected in pairs:
            if not relative or not expected:
                problems.append(f"{entry.get('acceptanceId')}: index entry lacks an evidence path or digest")
                continue
            path = root / relative
            if not path.is_file():
                problems.append(f"{entry.get('acceptanceId')}: index references {relative} which is absent")
            elif sha256_file(path) != expected:
                problems.append(f"{entry.get('acceptanceId')}: {relative} no longer matches the index digest")
            else:
                checked += 1
    return {"entries": len(index.get("entries", [])), "filesChecked": checked}, problems


def document_snapshot(root):
    snapshot, missing = {}, []
    for document in DOCUMENT_SNAPSHOT:
        path = root / document
        if path.is_file():
            snapshot[document] = sha256_file(path)
        else:
            missing.append(document)
    return snapshot, missing


def delivery_package_facts(root):
    """Source/package digest re-verification: the delivery manifest's release files, the share
    payload, the source snapshot (digest, size and member count) and the rebuild record are
    recomputed against what is still on disk. Any drift refuses the audit."""
    problems = []
    manifest_path = root / DELIVERY_MANIFEST
    if not manifest_path.is_file():
        return {"manifest": {"path": DELIVERY_MANIFEST}}, [f"delivery manifest {DELIVERY_MANIFEST} is absent"]
    manifest = read_json(manifest_path)
    facts = {"manifest": {"path": DELIVERY_MANIFEST, "sha256": sha256_file(manifest_path),
                          "status": manifest.get("status"),
                          "problems": manifest.get("problems"),
                          "checks": len(manifest.get("checks", []))}}
    if manifest.get("status") != "passed":
        problems.append("delivery manifest status is not passed")
    if manifest.get("problems"):
        problems.append(f"delivery manifest carries {len(manifest['problems'])} problem(s)")
    failed_checks = [check.get("id") for check in manifest.get("checks", [])
                     if check.get("result") != "passed"]
    if failed_checks or not manifest.get("checks"):
        problems.append(f"delivery manifest checks are not all passed: {failed_checks or 'none recorded'}")

    delivery = root / DELIVERY_ROOT
    release_files = manifest.get("release", {}).get("files", [])
    verified = 0
    for entry in release_files:
        path = delivery / "release" / entry["path"]
        if not path.is_file():
            problems.append(f"release file {entry['path']} is absent from {DELIVERY_ROOT}/release")
        elif sha256_file(path) != entry["sha256"] or path.stat().st_size != entry.get("bytes"):
            problems.append(f"release file {entry['path']} no longer matches the manifest digest")
        else:
            verified += 1
    facts["release"] = {"root": f"{DELIVERY_ROOT}/release", "files": len(release_files),
                        "verified": verified,
                        "version": manifest.get("release", {}).get("version"),
                        "sha256sumsVerified": manifest.get("release", {}).get("sha256sums", {}).get("verified")}

    share_files = manifest.get("share", {}).get("files", [])
    verified, groups = 0, {}
    for entry in share_files:
        groups[entry.get("group", "?")] = groups.get(entry.get("group", "?"), 0) + 1
        path = delivery / entry["path"]
        if not path.is_file():
            problems.append(f"share file {entry['path']} is absent from {DELIVERY_ROOT}")
        elif sha256_file(path) != entry["sha256"] or path.stat().st_size != entry.get("bytes"):
            problems.append(f"share file {entry['path']} no longer matches the manifest digest")
        else:
            verified += 1
    facts["share"] = {"root": DELIVERY_ROOT, "files": len(share_files), "verified": verified,
                      "groups": groups}

    source = manifest.get("sourceSnapshot", {})
    source_fact = {"file": source.get("file")}
    source_path = root / source.get("file", "")
    if not source.get("file") or not source_path.is_file():
        problems.append(f"source snapshot {source.get('file')} is absent")
    else:
        digest = sha256_file(source_path)
        with tarfile.open(source_path, "r:gz") as archive:
            members = [member for member in archive.getmembers() if member.isfile()]
        source_fact.update({"sha256": digest, "matches": digest == source.get("sha256"),
                            "bytes": source_path.stat().st_size,
                            "bytesMatch": source_path.stat().st_size == source.get("bytes"),
                            "fileCount": len(members),
                            "fileCountMatch": len(members) == source.get("fileCount")})
        if not source_fact["matches"]:
            problems.append("source snapshot digest no longer matches the manifest")
        if not source_fact["bytesMatch"]:
            problems.append("source snapshot size no longer matches the manifest")
        if not source_fact["fileCountMatch"]:
            problems.append("source snapshot member count no longer matches the manifest")
    facts["source"] = source_fact

    rebuild_path = root / REBUILD_VERIFICATION
    rebuild_fact = {"path": REBUILD_VERIFICATION}
    if not rebuild_path.is_file():
        problems.append(f"{REBUILD_VERIFICATION} is absent")
    else:
        text = rebuild_path.read_text(encoding="utf-8")
        verdict_line = next((line.strip() for line in text.splitlines()
                             if line.strip().startswith("verdict:")), None)
        rebuild_fact.update({"verdictLine": verdict_line, "stepsComplete": "[11/11]" in text,
                             "sha256": sha256_file(rebuild_path)})
        if verdict_line != "verdict: passed":
            problems.append("rebuild verification does not record verdict: passed")
        if "[11/11]" not in text:
            problems.append("rebuild verification does not record all eleven steps")
    facts["rebuildVerification"] = rebuild_fact
    return facts, problems


def display_command(argv):
    parts = []
    for part in argv:
        text = str(part)
        if text == sys.executable:
            text = "python3"
        else:
            try:
                text = str(Path(text).relative_to(ROOT))
            except (ValueError, TypeError):
                pass
        parts.append(text)
    return " ".join(parts)


def run_command(argv, timeout=900):
    """Module-level so tests can substitute the runner; every subprocess goes through here."""
    return subprocess.run([str(part) for part in argv], capture_output=True, text=True,
                          timeout=timeout, cwd=str(ROOT))


def run_openapi_structure(root):
    name = "openapi-structure"
    argv = [sys.executable, "-B", str(root / "tools/check-openapi.py"),
            str(root / "docs/contracts/openapi.yaml")]
    try:
        result = run_command(argv)
    except (OSError, subprocess.SubprocessError) as error:
        return {"name": name, "command": display_command(argv),
                "error": f"{type(error).__name__}: {error}"}, [f"{name}: could not run ({error})"]
    stdout = result.stdout or ""
    fact = {"name": name, "command": display_command(argv), "exitCode": result.returncode,
            "stdoutTail": "\n".join(stdout.strip().splitlines()[-3:])}
    problems = []
    if result.returncode != 0:
        problems.append(f"{name}: exit code {result.returncode}")
    match = re.search(r"PASS structural checks: (\d+) operations, (\d+) paths, (\d+) schemas",
                      stdout)
    if not match:
        problems.append(f"{name}: the structural PASS line is missing from the output")
    else:
        fact.update({"operations": int(match.group(1)), "paths": int(match.group(2)),
                     "schemas": int(match.group(3))})
    return fact, problems


def run_checker_json(name, script, root, report_name):
    """Run one static checker with --json and require a clean machine-readable pass."""
    report = state_dir() / "checks" / f"{report_name}.json"
    report.parent.mkdir(parents=True, exist_ok=True)
    argv = [sys.executable, "-B", str(root / script), "--root", str(root), "--json", str(report)]
    try:
        result = run_command(argv)
    except (OSError, subprocess.SubprocessError) as error:
        return {"name": name, "command": display_command(argv),
                "error": f"{type(error).__name__}: {error}"}, [f"{name}: could not run ({error})"]
    fact = {"name": name, "command": display_command(argv), "exitCode": result.returncode,
            "stdoutTail": "\n".join((result.stdout or "").strip().splitlines()[-3:])}
    problems = []
    if result.returncode != 0:
        problems.append(f"{name}: exit code {result.returncode}")
    if report.is_file():
        payload = read_json(report)
        fact["reportStatus"] = payload.get("status")
        fact["reportProblems"] = payload.get("problems", [])
        fact["reportSha256"] = sha256_file(report)
        if payload.get("status") != "passed" or payload.get("problems"):
            problems.append(f"{name}: the machine-readable report is not a clean pass")
    else:
        problems.append(f"{name}: the json report was not written")
    return fact, problems


def run_ci_workflow(root):
    """Structural CI gate run plus the workflow digest equality against the delivery manifest."""
    name = "ci-workflow"
    argv = [sys.executable, "-B", str(root / "tools/verify-ci-gates.py"), "workflow",
            "--file", str(root / CI_WORKFLOW)]
    try:
        result = run_command(argv)
    except (OSError, subprocess.SubprocessError) as error:
        return {"name": name, "command": display_command(argv),
                "error": f"{type(error).__name__}: {error}"}, [f"{name}: could not run ({error})"]
    fact = {"name": name, "command": display_command(argv), "exitCode": result.returncode}
    problems = []
    if result.returncode != 0:
        problems.append(f"{name}: exit code {result.returncode}")
        fact["stdoutTail"] = "\n".join((result.stdout or "").strip().splitlines()[-3:])
    last_line = (result.stdout or "").strip().splitlines()
    summary = None
    if last_line:
        try:
            summary = json.loads(last_line[-1])
        except ValueError:
            summary = None
    if not isinstance(summary, dict) or summary.get("status") != "passed":
        problems.append(f"{name}: the workflow self-check did not report status passed")
    else:
        fact["jobs"] = summary.get("jobs")
    workflow_path = root / CI_WORKFLOW
    if not workflow_path.is_file():
        problems.append(f"{CI_WORKFLOW} is absent")
    else:
        digest = sha256_file(workflow_path)
        fact.update({"workflow": CI_WORKFLOW, "sha256": digest})
        manifest_path = root / DELIVERY_MANIFEST
        if manifest_path.is_file():
            expected = (read_json(manifest_path).get("ciArtifacts") or {}).get("workflowSha256")
            fact["matchesManifest"] = digest == expected
            if digest != expected:
                problems.append("the CI workflow digest no longer matches the delivery manifest")
    return fact, problems


def migration_facts(root):
    """Every migration the delivery manifest shipped must still exist byte-identical in the
    source tree (the delivered set stays tamper-evident); migrations added after the delivery
    are registered as postDelivery instead of being rejected, so post-delivery schema evolution
    stays possible and visible in the record."""
    name = "migrations"
    directory = root / MIGRATION_DIR
    facts = {"name": name, "sourceDir": MIGRATION_DIR, "files": []}
    problems = []
    if not directory.is_dir():
        return facts, [f"migration directory {MIGRATION_DIR} is absent"]
    files = sorted(path for path in directory.glob("V*.sql") if path.is_file())
    digests = {path.name: sha256_file(path) for path in files}
    for path in files:
        facts["files"].append({"name": path.name, "sha256": digests[path.name]})
    manifest_path = root / DELIVERY_MANIFEST
    if manifest_path.is_file():
        delivered = {Path(entry["path"]).name: entry["sha256"]
                     for entry in read_json(manifest_path).get("share", {}).get("files", [])
                     if entry.get("group") == "migrations"}
        if not delivered:
            problems.append("the delivery manifest lists no migrations to verify")
        matched = 0
        for delivered_name in sorted(delivered):
            if delivered_name not in digests:
                problems.append(f"delivered migration {delivered_name} is absent from the "
                                f"source tree")
            elif delivered[delivered_name] != digests[delivered_name]:
                problems.append(f"migration {delivered_name} does not match the delivered copy")
            else:
                matched += 1
        facts["deliveredCopies"] = len(delivered)
        facts["matchedDelivery"] = matched
        facts["postDelivery"] = sorted(set(digests) - set(delivered))
    return facts, problems


def importer_facts(root):
    """The legacy importer must exist, be byte-identical to the delivered copy, and its API
    endpoints must still be described by the OpenAPI contract."""
    name = "importer"
    source = root / IMPORTER_SOURCE
    facts = {"name": name, "source": IMPORTER_SOURCE}
    problems = []
    if not source.is_file():
        return facts, [f"importer {IMPORTER_SOURCE} is absent"]
    digest = sha256_file(source)
    facts["sha256"] = digest
    manifest_path = root / DELIVERY_MANIFEST
    if manifest_path.is_file():
        delivered = {Path(entry["path"]).name: entry["sha256"]
                     for entry in read_json(manifest_path).get("share", {}).get("files", [])
                     if entry.get("group") == "importer"}
        facts["deliveredMatch"] = delivered.get(source.name) == digest
        if delivered.get(source.name) != digest:
            problems.append("the delivered importer copy no longer matches the source")
    openapi_path = root / "docs/contracts/openapi.yaml"
    if not openapi_path.is_file():
        problems.append("docs/contracts/openapi.yaml is absent")
    else:
        text = openapi_path.read_text(encoding="utf-8")
        endpoints = [path for path in ("/admin/imports", "/admin/imports/preview") if path in text]
        facts["openapiEndpoints"] = endpoints
        if len(endpoints) != 2:
            problems.append("the import endpoints are missing from the OpenAPI contract")
    return facts, problems


def test_evidence_facts(root):
    """The test-combination records must exist and report zero failures, errors and skips."""
    name = "test-evidence"
    facts = {"name": name, "files": []}
    problems = []
    for relative in ("docs/evidence/P6/test-summary.json",
                     "docs/evidence/P6/requirements-test-map.csv",
                     "docs/evidence/P6/macos-full-tests.xml",
                     "docs/evidence/P6/security-retest.xml"):
        path = root / relative
        if path.is_file():
            facts["files"].append({"path": relative, "sha256": sha256_file(path),
                                   "bytes": path.stat().st_size})
        else:
            problems.append(f"{relative} is absent")
    summary_path = root / "docs/evidence/P6/test-summary.json"
    if summary_path.is_file():
        summary = read_json(summary_path)
        totals = summary.get("totals", {})
        facts["summary"] = {
            "status": summary.get("status"),
            "backendTotals": (totals.get("backend") or {}).get("totalTests"),
            "backendReports": (totals.get("backend") or {}).get("reports"),
            "frontendTests": (totals.get("frontend") or {}).get("tests"),
            "toolsTests": (totals.get("tools") or {}).get("tests"),
        }
        if summary.get("status") != "passed-automated":
            problems.append("the test summary is not passed-automated")
    xml_path = root / "docs/evidence/P6/macos-full-tests.xml"
    if xml_path.is_file():
        # This XML is this repository's own test output (written by tools/collect-test-evidence.py),
        # never an external document; stdlib ElementTree reads only the root attributes, matching
        # the other tools in this repository.
        import xml.etree.ElementTree as ElementTree
        root_attributes = ElementTree.parse(xml_path).getroot().attrib
        totals = {key: root_attributes.get(key) for key in ("tests", "failures", "errors", "skipped")}
        facts["fullSuiteXml"] = totals
        for key in ("failures", "errors", "skipped"):
            value = totals.get(key)
            if value is None or int(value) != 0:
                problems.append(f"the full-suite summary records {key}={value}")
    return facts, problems


def run_test_suite(relative):
    """Re-execute one tools suite in-process and record exact counts. A suite that cannot be
    loaded is a failure, not a skip."""
    started = time.monotonic()
    fact = {"suite": relative}
    try:
        spec = importlib.util.spec_from_file_location(
            f"apphub_p708_retest_{abs(hash((relative, time.time())))}", ROOT / relative)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        suite = unittest.defaultTestLoader.loadTestsFromModule(module)
        stream = io.StringIO()
        result = unittest.TextTestRunner(stream=stream, verbosity=0, buffer=True).run(suite)
        fact.update({"tests": result.testsRun, "failures": len(result.failures),
                     "errors": len(result.errors), "skipped": len(result.skipped)})
        fact["passed"] = not result.failures and not result.errors and not result.skipped
    except Exception as error:
        fact.update({"tests": 0, "failures": 0, "errors": 1, "skipped": 0, "passed": False,
                     "loadError": f"{type(error).__name__}: {error}"})
    fact["durationSeconds"] = round(time.monotonic() - started, 2)
    return fact


def retest_group_facts(group, suite_paths, root):
    facts, problems = [], []
    for relative in suite_paths:
        if not (root / relative).is_file():
            facts.append({"suite": relative, "passed": False, "loadError": "suite file is absent"})
            problems.append(f"{group}: retest suite {relative} is absent")
            continue
        fact = run_test_suite(relative)
        facts.append(fact)
        if not fact["passed"]:
            detail = fact.get("loadError") or (f"{fact['failures']} failures, {fact['errors']} errors, "
                                               f"{fact['skipped']} skipped")
            problems.append(f"{group}: retest suite {relative} is not green ({detail})")
    return facts, problems


def p7_chain_facts(root):
    """Every P7 record must carry its own truthful verdict; the cutover plan digest recorded by
    the checklist must reappear in the abort/recovery evidence."""
    facts = {"files": [], "cutoverPlan": {}}
    problems = []
    for name, field, expected in P7_CHAIN:
        relative = f"{EVIDENCE_DIR}/P7/{name}"
        path = root / relative
        if not path.is_file():
            problems.append(f"P7 evidence {name} is absent")
            continue
        payload = read_json(path)
        value = payload.get(field)
        fact = {"file": relative, "field": field, "value": value, "expected": expected,
                "passed": value == expected}
        for human in ("humanApproval", "externalAcceptance"):
            if human in payload and payload[human] is not None:
                fact[f"{human}Violation"] = True
                problems.append(f"{name}: {human} must stay empty")
        facts["files"].append(fact)
        if value != expected:
            problems.append(f"{name}: {field} is {value!r}, not {expected!r}")
    checklist_path = root / f"{EVIDENCE_DIR}/P7/cutover-checklist.json"
    abort_path = root / f"{EVIDENCE_DIR}/P7/cutover-abort-and-recovery.json"
    if checklist_path.is_file() and abort_path.is_file():
        plan_sha = (read_json(checklist_path).get("plan") or {}).get("sha256")
        present = bool(plan_sha) and contains_text(read_json(abort_path), plan_sha)
        facts["cutoverPlan"] = {"sha256": plan_sha, "presentInAbortEvidence": present}
        if not present:
            problems.append("the cutover plan digest of the checklist does not appear in the "
                            "abort/recovery evidence")
    return facts, problems


def verify():
    """Run every check, write the verify step, and return 0 only on a clean pass."""
    root = ROOT
    checks, problems = [], []

    def record(name, detail, check_problems):
        checks.append({"name": name, "passed": not check_problems, "detail": detail})
        problems.extend(check_problems)

    markers = ["docs/acceptance.md", "docs/evidence", "tools/final-audit.py",
               "backend/pom.xml", CI_WORKFLOW]
    missing = [marker for marker in markers if not (root / marker).exists()]
    record("repositoryMarkers", {"checked": markers, "missing": missing},
           [f"repository marker {marker} is missing" for marker in missing])

    runtime = {"python": sys.version.split()[0]}
    dependency_problems = []
    try:
        import yaml
        runtime["pyyaml"] = getattr(yaml, "__version__", "present")
    except Exception as error:
        runtime["pyyaml"] = None
        dependency_problems.append(f"PyYAML is not importable by this interpreter: {error}")
    record("runtimeDependencies", runtime, dependency_problems)

    rows = []
    try:
        rows = parse_acceptance((root / ACCEPTANCE_MD).read_text(encoding="utf-8"))
        matrix = acceptance_matrix(rows)
        record("acceptanceMatrixParsed",
               {"total": matrix["total"], "byStage": matrix["byStage"],
                "byStatus": matrix["byStatus"], "pendingRows": matrix["pendingRows"]}, [])
    except (OSError, SystemExit) as error:
        matrix = {"total": 0, "byStatus": {}, "byStage": {}, "pendingRows": [], "rows": []}
        record("acceptanceMatrixParsed", {"error": str(error)},
               [f"the acceptance matrix cannot be parsed: {error}"])

    resolution_items, resolution_problems = resolve_promised_evidence(rows, root)
    resolution = {"total": len(resolution_items), **resolution_summary(resolution_items),
                  "items": resolution_items}
    record("promisedEvidenceResolved",
           {key: value for key, value in resolution.items() if key != "items"},
           resolution_problems)

    try:
        inventory = stage_inventory(root)
        record("stageInventoryCollected",
               {"stages": inventory["stages"], "totals": inventory["totals"],
                "excludedRecords": list(EVIDENCE_RECORDS)}, [])
    except SystemExit as error:
        inventory = {"stages": {}, "totals": {"files": 0, "bytes": 0}, "files": []}
        record("stageInventoryCollected", {"error": str(error)}, [str(error)])
    evidence_checksums = {entry["path"]: entry["sha256"] for entry in inventory["files"]}

    try:
        agreement, agreement_problems = index_agreement(root)
    except (OSError, ValueError) as error:
        agreement, agreement_problems = {"error": str(error)}, [f"index.json cannot be read: {error}"]
    record("indexManifestAgreement", agreement, agreement_problems)

    snapshot, snapshot_missing = document_snapshot(root)
    record("documentSnapshotTaken",
           {"documents": len(snapshot), "missing": snapshot_missing},
           [f"document {document} is missing" for document in snapshot_missing])

    delivery, delivery_problems = delivery_package_facts(root)
    record("deliveryPackageReverified", delivery, delivery_problems)

    ci_fact, ci_problems = run_ci_workflow(root)
    record("ciGateUnsoftened", ci_fact, ci_problems)

    openapi_fact, openapi_problems = run_openapi_structure(root)
    record("openapiStructure", openapi_fact, openapi_problems)

    migration_data, migration_problems = migration_facts(root)
    record("migrationsDelivered", migration_data, migration_problems)

    importer_data, importer_problems = importer_facts(root)
    record("importerDelivered", importer_data, importer_problems)

    test_data, test_problems = test_evidence_facts(root)
    record("testEvidencePresent", test_data, test_problems)

    checker_facts = [ci_fact, openapi_fact]
    for check_name, script, report_name, summary_keys in CHECKER_STEPS:
        fact, check_problems = run_checker_json(check_name, script, root, report_name)
        report_path = state_dir() / "checks" / f"{report_name}.json"
        if report_path.is_file():
            report = read_json(report_path)
            fact["report"] = {key: report.get(key) for key in summary_keys}
        checker_facts.append(fact)
        record(check_name, fact, check_problems)

    chain_facts, chain_problems = p7_chain_facts(root)
    record("p7EvidenceChain", chain_facts, chain_problems)

    retests = {}
    for group, suite_paths in RETEST_GROUPS.items():
        group_facts, group_problems = retest_group_facts(group, suite_paths, root)
        retests[group] = group_facts
        record(RETEST_CHECK_NAMES[group], {"suites": group_facts}, group_problems)

    record("humanBoundariesKept",
           {key: value for key, value in HUMAN_REVIEW_TEMPLATE.items() if key != "note"}
           | {"humanApproval": None, "externalAcceptance": None}, [])

    recorded = [check["name"] for check in checks]
    if recorded != list(REQUIRED_CHECKS):
        problems.append(f"internal check sequence drifted from the required list: {recorded}")

    verdict = "pass" if not problems else "refused"
    payload = {
        "id": AUDIT_ID,
        "recordedAtUtc": utc_now(),
        "executor": EXECUTOR,
        "verdict": verdict,
        "checksPassed": sum(1 for check in checks if check["passed"]),
        "checksTotal": len(checks),
        "checks": checks,
        "problems": problems,
        "facts": {
            "acceptanceMatrix": matrix,
            "evidenceResolution": resolution,
            "stageInventory": {"stages": inventory["stages"], "totals": inventory["totals"],
                               "excludedRecords": list(EVIDENCE_RECORDS)},
            "evidenceChecksums": evidence_checksums,
            "evidenceChecksumsNote": ("the two P7-08 record files are excluded from the manifest: "
                                      "index.json has no self-checksum, and final-acceptance.json is "
                                      "pinned by index.finalAudit.evidenceSha256 instead"),
            "documentSnapshot": snapshot,
            "deliveryPackage": delivery,
            "checkerRuns": checker_facts,
            "retests": retests,
            "p7EvidenceChain": chain_facts,
            "runtime": runtime,
        },
    }
    step_path = state_dir() / "steps" / "verify.json"
    save_step("verify", payload)

    for check in checks:
        print(f"  {'PASS' if check['passed'] else 'FAIL'}  {check['name']}")
    print(f"verify {verdict}: {payload['checksPassed']}/{payload['checksTotal']} checks passed, "
          f"{len(problems)} problem(s)")
    for problem in problems[:12]:
        print(f"  - {problem}")
    print(f"  step: {display_path(step_path)}")
    return 0 if verdict == "pass" else 1


def evidence():
    """Write docs/evidence/P7/final-acceptance.json from the verify step.

    Fail-closed: a verify step that is not a clean pass refuses the write, and the written
    record is read back to confirm the pass verdict with the human review fields still empty."""
    step = load_step("verify")
    if step.get("verdict") != "pass":
        print("refusing to write the final acceptance evidence: the verify step is not a clean "
              f"pass (verdict {step.get('verdict')!r})")
        return 1

    facts = step["facts"]
    matrix = facts["acceptanceMatrix"]
    record_path = ROOT / FINAL_ACCEPTANCE
    payload = {
        "id": AUDIT_ID,
        "acceptanceId": AUDIT_ID,
        "title": ("Final delivery audit: the P0-P7 acceptance evidence chain, the source/package "
                  "digests and the key safety/recovery retests"),
        "recordedAtUtc": utc_now(),
        "executor": EXECUTOR,
        "verdict": step["verdict"],
        "checksPassed": step["checksPassed"],
        "checksTotal": step["checksTotal"],
        "checks": [{"name": check["name"], "passed": check["passed"]} for check in step["checks"]],
        "problems": step["problems"],
        "acceptanceMatrix": {
            "total": matrix["total"],
            "byStatus": matrix["byStatus"],
            "byStage": matrix["byStage"],
            "pendingRows": matrix["pendingRows"],
            "rows": matrix["rows"],
        },
        "evidenceResolution": facts["evidenceResolution"],
        "rehearsalVariants": REHEARSAL_VARIANTS,
        "stageInventory": facts["stageInventory"],
        "documentSnapshot": facts["documentSnapshot"],
        "evidenceChecksums": facts["evidenceChecksums"],
        "evidenceChecksumsNote": facts["evidenceChecksumsNote"],
        "deliveryPackage": facts["deliveryPackage"],
        "checkerRuns": facts["checkerRuns"],
        "retests": facts["retests"],
        "p7EvidenceChain": facts["p7EvidenceChain"],
        "runtime": facts["runtime"],
        "boundaries": {
            "productionTouched": False,
            "legacyServiceTouched": False,
            "sharedDatabaseTouched": False,
            "cutoverExecuted": False,
            "humanFieldsPrefilled": False,
            "note": ("the audit reads the repository, runs the pinned suites in-process and the "
                     "static checkers, and writes only this record, the index and its own state "
                     "under .local/p708-audit"),
        },
        "notCovered": [
            "the production cutover itself: the audit re-reads the cutover plan, the checklist and "
            "the abort/recovery evidence but does not execute, schedule or authorize the switch",
            "the P7-03 maintenance-window record: docs/evidence/P7/final-import-reconciliation.json "
            "still needs the approved real window; the registered rehearsal variant stands in for "
            "this audit and the production record remains to be produced under the promised name",
            "the P7-05 post-cutover confirmation: docs/evidence/P7/single-writer-service-inventory.json "
            "requires the real cutover; the registered rehearsal variant stands in for this audit",
            "the real reviewer and conclusion: humanReview.reviewer, humanReview.decision, "
            "humanApproval and externalAcceptance stay null and are recorded by the human review "
            "(不预填通过)",
            "P2-04 (real legacy export) and P3-09 (Linux runner recovery) remain pending: they need "
            "the production legacy service and a real Linux host",
            "any Linux-host execution: this audit ran on macOS/darwin only",
        ],
        "humanReview": dict(HUMAN_REVIEW_TEMPLATE),
        "humanApproval": None,
        "externalAcceptance": None,
        "reproduce": {
            "command": ".tools/contract-venv/bin/python -B tools/final-audit.py run",
            "verifyStep": f"{STATE_NAME}/steps/verify.json",
            "checkerReports": f"{STATE_NAME}/checks/",
            "note": ("re-running overwrites this record and the index; the checksum manifest "
                     "excludes both record files so one run stays internally stable"),
        },
        "references": [ACCEPTANCE_MD, INDEX_JSON, DELIVERY_MANIFEST, REBUILD_VERIFICATION],
        "indexRefresh": ("docs/evidence/index.json is refreshed by the index step of this audit "
                         "and pins this record by finalAudit.evidenceSha256"),
    }
    save_json(record_path, payload)

    written = read_json(record_path)
    write_problems = []
    if written.get("verdict") != "pass":
        write_problems.append("the written record does not carry the pass verdict")
    if written.get("humanApproval") is not None or written.get("externalAcceptance") is not None:
        write_problems.append("the written record must keep humanApproval and externalAcceptance empty")
    for field in ("reviewer", "decision", "recordedAt"):
        if (written.get("humanReview") or {}).get(field) is not None:
            write_problems.append(f"the written record must not pre-fill humanReview.{field}")
    if write_problems:
        raise SystemExit("final-acceptance.json failed its write-back validation: "
                         + "; ".join(write_problems))

    digest = sha256_file(record_path)
    save_step("evidence", {
        "id": AUDIT_ID,
        "step": "evidence",
        "recordedAtUtc": utc_now(),
        "executor": EXECUTOR,
        "verdict": payload["verdict"],
        "path": FINAL_ACCEPTANCE,
        "sha256": digest,
        "bytes": record_path.stat().st_size,
    })

    print(f"evidence written: {display_path(record_path)}")
    print(f"  verdict: {payload['verdict']}  checks: {payload['checksPassed']}/{payload['checksTotal']}")
    print(f"  acceptance: {matrix['total']} rows  byStatus={matrix['byStatus']}")
    print("  human review fields: empty (不预填通过)")
    print(f"  sha256: {digest}  bytes: {record_path.stat().st_size}")
    print(f"  step: {display_path(state_dir() / 'steps' / 'evidence.json')}")
    return 0


def refresh_index():
    """Refresh docs/evidence/index.json: the current matrix summary, the document checksums, the
    stage inventory and the evidence checksum manifest, with the previous documentUpdate kept in
    documentUpdateHistory. Both previous steps must have passed and the record must still match
    its digest; anything else refuses the write."""
    step = load_step("verify")
    if step.get("verdict") != "pass":
        print("refusing to refresh the index: the verify step is not a clean pass")
        return 1
    record_step = load_step("evidence")
    if record_step.get("verdict") != "pass" or not record_step.get("sha256"):
        print("refusing to refresh the index: the evidence step did not pass")
        return 1
    record_path = ROOT / FINAL_ACCEPTANCE
    if not record_path.is_file():
        print(f"refusing to refresh the index: {FINAL_ACCEPTANCE} is absent")
        return 1
    digest = sha256_file(record_path)
    if digest != record_step.get("sha256"):
        print(f"refusing to refresh the index: {FINAL_ACCEPTANCE} changed after the evidence "
              "step; re-run the evidence step")
        return 1

    facts = step["facts"]
    matrix = facts["acceptanceMatrix"]
    snapshot = facts["documentSnapshot"]
    missing = [document for document in (*INDEX_DOCUMENT_CHECKS, *INDEX_ADDITIONAL_DOCUMENTS)
               if document not in snapshot]
    if missing:
        print(f"refusing to refresh the index: document checksums are missing for {missing}")
        return 1

    index_path = ROOT / INDEX_JSON
    index = read_json(index_path)
    now = utc_iso()
    previous_update = index.get("documentUpdate")
    history = index.setdefault("documentUpdateHistory", [])
    if isinstance(previous_update, dict):
        history.append(previous_update)
    previous_matrix = index.get("matrixSummary")
    pending = matrix["pendingRows"]
    pending_text = (f"{len(pending)} pending row(s): {', '.join(pending)}" if pending
                    else "no pending rows")

    index["recordedAt"] = now
    index["executor"] = EXECUTOR
    index["scope"] = (f"P0-P7 acceptance matrix recorded after the {AUDIT_ID} final delivery "
                      f"audit; {pending_text}; no production cutover approval; human approval "
                      "and external acceptance not obtained")
    index["documentChecksums"] = {document: snapshot[document] for document in INDEX_DOCUMENT_CHECKS}
    index["additionalDocumentChecksums"] = {document: snapshot[document]
                                            for document in INDEX_ADDITIONAL_DOCUMENTS}
    index["documentUpdate"] = {
        "recordedAt": now,
        "reason": (f"Final delivery audit {AUDIT_ID}: the matrix, the document checksums and the "
                   f"evidence checksum manifest were refreshed from a clean machine audit "
                   f"({step['checksPassed']}/{step['checksTotal']} checks passed, {pending_text}); "
                   "the human reviewer and the conclusion stay empty"),
        "remainingGates": pending,
    }
    index["matrixSummary"] = matrix_summary(matrix)
    index["finalAudit"] = {
        "auditId": AUDIT_ID,
        "recordedAt": now,
        "executor": EXECUTOR,
        "evidence": FINAL_ACCEPTANCE,
        "evidenceSha256": digest,
        "evidenceBytes": record_path.stat().st_size,
        "verdict": step["verdict"],
        "checksPassed": step["checksPassed"],
        "checksTotal": step["checksTotal"],
        "acceptanceCounts": {"total": matrix["total"], "byStatus": matrix["byStatus"],
                             "pendingRows": pending},
        "stageInventory": facts["stageInventory"],
        "documents": snapshot,
        "evidenceChecksums": facts["evidenceChecksums"],
        "evidenceChecksumsNote": facts["evidenceChecksumsNote"],
        "deliveryPackage": facts["deliveryPackage"],
        "retests": {group: [{key: fact[key] for key in
                             ("suite", "tests", "failures", "errors", "skipped", "passed")}
                            for fact in facts["retests"][group]]
                    for group in facts["retests"]},
        "humanReview": dict(HUMAN_REVIEW_TEMPLATE),
        "humanApproval": None,
        "externalAcceptance": None,
        "previousMatrixSummary": previous_matrix,
        "documentUpdateHistoryCount": len(history),
        "historicalSections": {
            "note": ("kept as recorded at their stage; the current matrix and the evidence "
                     "manifest are matrixSummary and finalAudit"),
            "sections": ["p0ReviewDocumentChecksums", "p0ReviewEnvironment", "p1Progress",
                         "p0ReviewWriteScope", "p0ReviewConcurrentWorkspaceChange",
                         "p0ReviewNotExecuted", "p0ReviewOpenGaps", "documentUpdateHistory"],
        },
        "note": ("the index has no self-checksum to avoid a circular digest; this audit record "
                 "is pinned by its SHA-256, and the human reviewer and the conclusion are not "
                 "filled in here"),
    }
    save_json(index_path, index, sort_keys=False)

    save_step("index", {
        "id": AUDIT_ID,
        "step": "index",
        "recordedAtUtc": utc_now(),
        "executor": EXECUTOR,
        "path": INDEX_JSON,
        "sha256": sha256_file(index_path),
        "bytes": index_path.stat().st_size,
        "evidenceSha256": digest,
        "matrixSummary": index["matrixSummary"],
        "documentUpdateHistoryCount": len(history),
    })

    print(f"index refreshed: {display_path(index_path)}")
    print(f"  matrix: {step['checksPassed']}/{step['checksTotal']} checks passed, {pending_text}")
    print(f"  evidence pinned: {digest}")
    print(f"  documentUpdateHistory entries: {len(history)}")
    print(f"  sha256: {sha256_file(index_path)}  bytes: {index_path.stat().st_size}")
    print(f"  step: {display_path(state_dir() / 'steps' / 'index.json')}")
    return 0


def status():
    """Show which steps and record files exist without running anything."""
    print(f"state directory: {display_path(state_dir())}")
    for name in ("verify", "evidence", "index"):
        path = state_dir() / "steps" / f"{name}.json"
        if path.is_file():
            payload = read_json(path)
            if name == "verify":
                detail = (f"verdict={payload.get('verdict')} "
                          f"checks={payload.get('checksPassed')}/{payload.get('checksTotal')}")
            else:
                detail = f"sha256={payload.get('sha256')}"
            print(f"  step {name}: present ({detail})")
        else:
            print(f"  step {name}: absent")
    for relative in (FINAL_ACCEPTANCE, INDEX_JSON):
        path = ROOT / relative
        if path.is_file():
            print(f"  {relative}: {sha256_file(path)} ({path.stat().st_size} bytes)")
        else:
            print(f"  {relative}: absent")
    record_path = ROOT / FINAL_ACCEPTANCE
    index_path = ROOT / INDEX_JSON
    if record_path.is_file() and index_path.is_file():
        recorded_sha = (read_json(index_path).get("finalAudit") or {}).get("evidenceSha256")
        print(f"  index finalAudit.evidenceSha256: {recorded_sha} "
              f"(match: {recorded_sha == sha256_file(record_path)})")
    return 0


def run():
    """verify -> evidence -> index; the first failing step stops the run."""
    code = verify()
    if code != 0:
        print("run stopped: the verify step did not pass; no evidence or index was written")
        return code
    code = evidence()
    if code != 0:
        print("run stopped: the evidence step failed; the index was not refreshed")
        return code
    code = refresh_index()
    if code != 0:
        print("run stopped: the index step failed")
        return code
    print("final delivery audit complete: verify, evidence and index are recorded")
    return 0


def main():
    parser = argparse.ArgumentParser(
        description="P7-08 final delivery audit: verify the evidence chain, record the "
                    "final-acceptance evidence and refresh the evidence index (fail-closed).")
    parser.add_argument("command", choices=("verify", "evidence", "index", "run", "status"),
                        help="verify: run all checks; evidence: write final-acceptance.json; "
                             "index: refresh docs/evidence/index.json; run: verify -> evidence "
                             "-> index; status: show the recorded steps")
    args = parser.parse_args()
    if args.command == "verify":
        return verify()
    if args.command == "evidence":
        return evidence()
    if args.command == "index":
        return refresh_index()
    if args.command == "run":
        return run()
    return status()


if __name__ == "__main__":
    sys.exit(main())
