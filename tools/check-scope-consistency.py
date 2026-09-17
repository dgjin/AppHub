#!/usr/bin/env python3
"""Static scope-consistency verification for the phase-1 exclusions (P7-07).

Every check is static: no script is executed, no service is contacted, nothing
outside the repository is read. The checkpoint asks for one and the same
statement on three faces:

  * documentation - the authoritative exclusion table, the cutover scope
    paragraph, the user-guide section 14 and the HTTP contract all exclude the
    six out-of-scope capabilities and keep Docker compose a controlled script,
    never a container-product capability;
  * frontend - the shipped UI discloses the real boundaries (no interactive
    terminal, no command/port/driver fields in the deploy form, AI advice never
    auto-executes) and no product source file may advertise an excluded
    capability;
  * API - the frozen contract declares CONTAINER reserved with 400
    UNSUPPORTED_DRIVER on every driver-touching write surface, the backend
    implements that refusal, and no path names a webhook, terminal, tenant,
    cluster or host capability.

Checks:
  1. statement table: all six excluded capabilities present with status 不做
  2. cutover.md: the out-of-scope sentence lists the same six capabilities and
     references P7-07; the terminal takeover row maps PTY to "无端点"
  3. user-guide.md section-14 disclosures (no interactive terminal, CONTAINER
     refused with 400, compose as controlled script only)
  4. http-api.md driver statement (LOCAL_PROCESS only, CONTAINER refused,
     compose is not a container-product capability)
  5. openapi.yaml: Driver enum, refusal descriptions on putTargets and
     deployProject, and no excluded-capability path among all paths
  6. backend refusal implementations (400 UNSUPPORTED_DRIVER) on the four
     driver-touching write surfaces
  7. frontend: the three disclosure blocks present, and no excluded-capability
     wording anywhere in product sources (test files excluded)
  8. compose boundary fragments on all three documentation faces
  9. overclaim scan across the four documentation faces
 10. evidence chain: the referenced P4-01, P5-07 and P7-06 evidence files still
     carry their passed status
 11. traceability: this checkpoint's evidence name and acceptance id are
     referenced where promised

Exit code 0 only when everything passes. --json PATH writes the machine-readable
review recorded as the P7-07 evidence artifact; a default run writes nothing.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

DOC_STATEMENT = "docs/known-limitations.md"
DOC_CUTOVER = "docs/cutover.md"
DOC_USER_GUIDE = "docs/manual/user-guide.md"
DOC_HTTP_API = "docs/contracts/http-api.md"
DOC_ACCEPTANCE = "docs/acceptance.md"
API_SPEC = "docs/contracts/openapi.yaml"

OUT_OF_SCOPE_HEADER = ("能力", "一期状态", "当前真实载体", "边界说明")
OUT_OF_SCOPE_STATUS = "不做"
EXCLUDED_CAPABILITIES = (
    "自动 git 推送部署",
    "多租户",
    "多主机",
    "PTY",
    "蓝绿零停机",
    "容器制品发布",
)

# Per capability: wording that would advertise it in product frontend sources,
# and URL words that would name an endpoint for it. The lists are scanned over
# whitespace-squashed text so JSX line wrapping cannot hide a phrase.
EXCLUDED_CAPABILITY_WORDS = {
    "自动 git 推送部署": {
        "frontend": ("自动部署", "webhook"),
        "path": ("webhook", "git", "hook"),
    },
    "多租户": {
        "frontend": ("多租户", "租户"),
        "path": ("tenant",),
    },
    "多主机": {
        "frontend": ("多主机",),
        "path": ("cluster", "host", "node"),
    },
    "PTY": {
        "frontend": ("支持 PTY", "PTY 可用", "交互式终端可用"),
        "path": ("terminal", "pty", "shell"),
    },
    "蓝绿零停机": {
        "frontend": ("蓝绿", "零停机"),
        "path": ("bluegreen", "blue-green"),
    },
    "容器制品发布": {
        "frontend": ("容器编排", "支持容器"),
        "path": ("container",),
    },
}

CUTOVER_SCOPE_MARKER = "范围外（不做，防能力冒领）"
CUTOVER_TERMINAL_PREFIX = "| 终端 |"
CUTOVER_TERMINAL_FRAGMENTS = ("PTY", "无端点", "说明不可用")

USER_GUIDE_FRAGMENTS = (
    "无交互式终端",
    "不提供 PTY/自由 shell",
    "驱动会被明确拒绝（400）",
    "compose 仅作为受控脚本",
)

HTTP_API_FRAGMENTS = (
    "一期仅 LOCAL_PROCESS",
    "CONTAINER 请求明确拒绝",
    "不是容器制品发布",
)

FRONTEND_DISCLOSURES = (
    ("src/components/TerminalDrawer.tsx", ("非交互式 PTY",)),
    (
        "src/components/ProjectDetailModal.tsx",
        (
            "交互式终端在本阶段不可用",
            "后端契约没有交互式终端端点",
            "界面不能传递命令、端口或驱动",
        ),
    ),
    (
        "src/components/AiAssistantModal.tsx",
        ("不会自动执行任何命令、git 推送或部署",),
    ),
)

FRONTEND_SOURCE_ROOT = "src"

BACKEND_REFUSALS = (
    "backend/apphub-api/src/main/java/dev/apphub/api/project/TargetSettingsPolicy.java",
    "backend/apphub-api/src/main/java/dev/apphub/api/project/DeploymentService.java",
    "backend/apphub-api/src/main/java/dev/apphub/api/project/RollbackService.java",
    "backend/apphub-api/src/main/java/dev/apphub/api/execution/HealthCheckService.java",
)
REFUSAL_FRAGMENT = '400, "UNSUPPORTED_DRIVER"'

DRIVER_SCHEMA_NAME = "Driver"
DRIVER_ENUM = ["LOCAL_PROCESS", "CONTAINER"]
DRIVER_REFUSAL_TOKENS = ("400 UNSUPPORTED_DRIVER",)

PUT_TARGETS_PATH = "/projects/{projectId}/targets"
DEPLOYMENTS_PATH = "/projects/{projectId}/deployments"

COMPOSE_FRAGMENTS = {
    DOC_STATEMENT: (
        "compose 仅作为受控脚本保留",
        "不是容器制品发布或镜像回滚能力",
        "Docker socket 不能默认授予 Runner",
    ),
    DOC_USER_GUIDE: ("compose 仅作为受控脚本",),
    DOC_HTTP_API: ("compose 仅 ADMIN 登记",),
}

OVERCLAIM_DOCS = (DOC_STATEMENT, DOC_CUTOVER, DOC_USER_GUIDE, DOC_HTTP_API)
FORBIDDEN_FRAGMENTS = (
    "已支持企业 SSO",
    "支持多租户",
    "支持多主机",
    "支持自动 git 推送部署",
    "支持蓝绿零停机",
    "支持容器制品发布",
    "支持 PTY",
    "零停机发布",
    "无已知限制",
    "没有任何限制",
)

EVIDENCE_P4 = "docs/evidence/P4/environment-driver-tests.json"
EVIDENCE_P5 = "docs/evidence/P5/scope-ui-review.json"
EVIDENCE_P7_06 = "docs/evidence/P7/limitations-acknowledgement.json"
P4_REQUIRED_SUITE = "dev.apphub.api.project.TargetRegistryHttpIntegrationTest"

PLANNED_EVIDENCE_NAME = "E/P7/scope-consistency-review.json"
CHECKPOINT_ID = "P7-07"


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(65536), b""):
            digest.update(chunk)
    return digest.hexdigest()


def read_text(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="replace")


def squash(text: str) -> str:
    """Drop all whitespace so JSX/markdown line wrapping cannot hide a phrase."""
    return re.sub(r"\s+", "", text)


def split_row(line: str) -> list:
    return [cell.strip() for cell in line.strip().strip("|").split("|")]


def header_line(header: tuple) -> str:
    return "| " + " | ".join(header) + " |"


def is_separator(line: str) -> bool:
    cells = split_row(line)
    return bool(cells) and all(re.fullmatch(r":?-{3,}:?", cell) for cell in cells)


def find_table(text: str, header: tuple, label: str, problems: list):
    """Return the rows of the markdown table whose header matches exactly."""
    lines = text.splitlines()
    wanted = header_line(header)
    for index, line in enumerate(lines):
        if line.strip() != wanted:
            continue
        if index + 1 >= len(lines) or not is_separator(lines[index + 1]):
            problems.append(f"{label} table: header found but the separator row is missing or malformed")
            return None
        rows = []
        for row_line in lines[index + 2 :]:
            if not row_line.strip().startswith("|"):
                break
            rows.append(split_row(row_line))
        return rows
    problems.append(f"{label} table not found (expected header: {wanted})")
    return None


def load_json(path: Path, label: str, problems: list):
    try:
        return json.loads(read_text(path))
    except (OSError, json.JSONDecodeError) as error:
        problems.append(f"{label}: cannot read/parse {path}: {error}")
        return None


def require_fragments(text: str, fragments, label: str, problems: list, squashed: bool = False) -> None:
    haystack = squash(text) if squashed else text
    for fragment in fragments:
        needle = squash(fragment) if squashed else fragment
        if needle not in haystack:
            problems.append(f"{label}: missing required fragment '{fragment}'")


def check_statement_table(text: str, problems: list) -> list:
    rows = find_table(text, OUT_OF_SCOPE_HEADER, "out-of-scope", problems)
    results = []
    if rows is None:
        return results
    for index, cells in enumerate(rows, 1):
        if len(cells) != len(OUT_OF_SCOPE_HEADER):
            problems.append(f"out-of-scope row {index}: expected {len(OUT_OF_SCOPE_HEADER)} columns, found {len(cells)}")
            continue
        capability, status, carrier, boundary = cells
        if capability not in EXCLUDED_CAPABILITIES:
            continue
        if not status.startswith(OUT_OF_SCOPE_STATUS):
            problems.append(f"out-of-scope: {capability} status '{status}' must start with {OUT_OF_SCOPE_STATUS}")
        if not carrier:
            problems.append(f"out-of-scope: {capability} has an empty 当前真实载体 cell")
        if not boundary:
            problems.append(f"out-of-scope: {capability} has an empty 边界说明 cell")
        results.append(
            {
                "capability": capability,
                "status": status,
                "currentCarrier": carrier,
                "boundary": boundary,
            }
        )
    seen = {row["capability"] for row in results}
    for capability in EXCLUDED_CAPABILITIES:
        if capability not in seen:
            problems.append(f"out-of-scope: missing capability '{capability}'")
    return results


def check_cutover(text: str, problems: list) -> dict:
    scope_line = None
    for line in text.splitlines():
        if CUTOVER_SCOPE_MARKER in line:
            scope_line = line
            break
    listed = []
    if scope_line is None:
        problems.append(f"cutover.md: out-of-scope sentence ('{CUTOVER_SCOPE_MARKER}') not found")
    else:
        for capability in EXCLUDED_CAPABILITIES:
            if capability not in scope_line:
                problems.append(f"cutover.md: out-of-scope sentence is missing capability '{capability}'")
            else:
                listed.append(capability)
        if CHECKPOINT_ID not in scope_line:
            problems.append(f"cutover.md: out-of-scope sentence does not reference {CHECKPOINT_ID}")
    terminal_row = None
    for line in text.splitlines():
        if line.strip().startswith(CUTOVER_TERMINAL_PREFIX):
            terminal_row = line.strip()
            break
    if terminal_row is None:
        problems.append("cutover.md: terminal takeover row not found")
    else:
        for fragment in CUTOVER_TERMINAL_FRAGMENTS:
            if fragment not in terminal_row:
                problems.append(f"cutover.md: terminal takeover row is missing '{fragment}'")
    return {"outOfScopeSentence": listed, "terminalRow": terminal_row}


def check_user_guide(text: str, problems: list) -> dict:
    require_fragments(text, USER_GUIDE_FRAGMENTS, "user-guide.md", problems, squashed=True)
    return {
        fragment: squash(fragment) in squash(text) for fragment in USER_GUIDE_FRAGMENTS
    }


def check_http_api(text: str, problems: list) -> dict:
    require_fragments(text, HTTP_API_FRAGMENTS, "http-api.md", problems)
    return {fragment: fragment in text for fragment in HTTP_API_FRAGMENTS}


def check_openapi(spec, paths_text: str, problems: list) -> dict:
    result = {"paths": 0, "forbiddenPaths": [], "driverEnum": None}
    if spec is None:
        return result
    paths = spec.get("paths", {})
    result["paths"] = len(paths)
    # Driver schema contract.
    driver = spec.get("components", {}).get("schemas", {}).get(DRIVER_SCHEMA_NAME, {})
    enum = driver.get("enum")
    result["driverEnum"] = enum
    if enum != DRIVER_ENUM:
        problems.append(f"openapi: {DRIVER_SCHEMA_NAME} enum is {enum!r}, expected {DRIVER_ENUM!r} (CONTAINER reserved, not silently removed)")
    description = driver.get("description", "")
    for token in DRIVER_REFUSAL_TOKENS:
        if token not in description:
            problems.append(f"openapi: {DRIVER_SCHEMA_NAME} description is missing '{token}'")
    result["driverDescription"] = description
    # Refusal descriptions on the driver-touching write surfaces.
    put_targets = paths.get(PUT_TARGETS_PATH, {}).get("put", {}).get("description", "")
    if "CONTAINER" not in put_targets or "400 UNSUPPORTED_DRIVER" not in put_targets:
        problems.append(f"openapi: put {PUT_TARGETS_PATH} description must state the CONTAINER 400 UNSUPPORTED_DRIVER refusal")
    deploy = paths.get(DEPLOYMENTS_PATH, {}).get("post", {}).get("description", "")
    if "CONTAINER returns 400 UNSUPPORTED_DRIVER" not in deploy:
        problems.append(f"openapi: post {DEPLOYMENTS_PATH} description must state 'CONTAINER returns 400 UNSUPPORTED_DRIVER'")
    # No path may name an excluded capability.
    forbidden = []
    all_path_words = tuple(
        word for capability in EXCLUDED_CAPABILITIES for word in EXCLUDED_CAPABILITY_WORDS[capability]["path"]
    )
    lowered = {path: path.lower() for path in paths}
    for path, low in sorted(lowered.items()):
        for word in all_path_words:
            if word in low:
                forbidden.append({"path": path, "word": word})
                problems.append(f"openapi: path '{path}' names excluded-capability word '{word}'")
    result["forbiddenPaths"] = forbidden
    if not paths_text.strip():
        problems.append("openapi: spec file is empty")
    return result


def check_backend(root: Path, problems: list) -> list:
    results = []
    for relative in BACKEND_REFUSALS:
        path = root / relative
        if not path.is_file():
            problems.append(f"backend refusal implementation missing: {relative}")
            continue
        text = read_text(path)
        present = REFUSAL_FRAGMENT in text
        if not present:
            problems.append(f"backend: {relative} is missing '{REFUSAL_FRAGMENT}'")
        results.append({"path": relative, "refusal": present})
    return results


def scan_frontend_sources(root: Path, problems: list) -> dict:
    """Scan product sources (test files excluded) for excluded-capability words."""
    source_root = root / FRONTEND_SOURCE_ROOT
    if not source_root.is_dir():
        problems.append(f"frontend: source root {FRONTEND_SOURCE_ROOT} not found")
        return {"filesScanned": 0, "hits": []}
    files = sorted(
        path
        for pattern in ("*.ts", "*.tsx")
        for path in source_root.rglob(pattern)
        if ".test." not in path.name
    )
    hits = []
    for path in files:
        text = squash(read_text(path))
        for capability in EXCLUDED_CAPABILITIES:
            for word in EXCLUDED_CAPABILITY_WORDS[capability]["frontend"]:
                if squash(word) in text:
                    relative = str(path.relative_to(root))
                    hits.append({"path": relative, "capability": capability, "word": word})
                    problems.append(
                        f"frontend: {relative} advertises excluded capability '{capability}' via '{word}'"
                    )
    return {"filesScanned": len(files), "hits": hits}


def check_frontend_disclosures(root: Path, problems: list) -> list:
    results = []
    for relative, fragments in FRONTEND_DISCLOSURES:
        path = root / relative
        if not path.is_file():
            problems.append(f"frontend disclosure file missing: {relative}")
            continue
        text = squash(read_text(path))
        for fragment in fragments:
            present = squash(fragment) in text
            if not present:
                problems.append(f"frontend: {relative} is missing disclosure '{fragment}'")
            results.append({"path": relative, "fragment": fragment, "present": present})
    return results


def check_compose(root: Path, problems: list) -> dict:
    results = {}
    for relative, fragments in COMPOSE_FRAGMENTS.items():
        path = root / relative
        if not path.is_file():
            problems.append(f"compose boundary: {relative} not found")
            continue
        text = read_text(path)
        face = {}
        for fragment in fragments:
            present = fragment in text
            if not present:
                problems.append(f"compose boundary: {relative} is missing '{fragment}'")
            face[fragment] = present
        results[relative] = face
    return results


def check_overclaim(root: Path, problems: list) -> list:
    hits = []
    for relative in OVERCLAIM_DOCS:
        path = root / relative
        if not path.is_file():
            problems.append(f"overclaim: {relative} not found")
            continue
        text = read_text(path)
        for lineno, line in enumerate(text.splitlines(), 1):
            for fragment in FORBIDDEN_FRAGMENTS:
                if fragment in line:
                    hits.append({"path": relative, "line": lineno, "fragment": fragment})
                    problems.append(
                        f"overclaim: {relative} line {lineno} contains '{fragment}' which claims an excluded capability"
                    )
    return hits


def check_evidence_chain(root: Path, problems: list) -> dict:
    results = {}
    p4 = load_json(root / EVIDENCE_P4, "evidence P4", problems)
    if isinstance(p4, dict):
        suites = p4.get("selectedSuites", [])
        totals = p4.get("totals", {})
        ok = (
            p4.get("status") == "passed"
            and P4_REQUIRED_SUITE in suites
            and totals.get("failures") == 0
            and totals.get("errors") == 0
        )
        if not ok:
            problems.append(
                f"evidence {EVIDENCE_P4}: status/suites/totals no longer show the passed container-refusal run"
            )
        results["p4ContainerRefusal"] = {
            "passed": ok,
            "status": p4.get("status"),
            "suitePresent": P4_REQUIRED_SUITE in suites,
            "totals": totals,
        }
    p5 = load_json(root / EVIDENCE_P5, "evidence P5", problems)
    if isinstance(p5, dict):
        status = str(p5.get("status", ""))
        if not status.startswith("passed"):
            problems.append(f"evidence {EVIDENCE_P5}: status '{status}' is not passed")
        results["p5ScopeUiReview"] = {"passed": status.startswith("passed"), "status": status}
    p706 = load_json(root / EVIDENCE_P7_06, "evidence P7-06", problems)
    if isinstance(p706, dict):
        out_of_scope = p706.get("outOfScope", [])
        constraints = p706.get("constraints", {})
        ok = (
            p706.get("status") == "passed"
            and len(out_of_scope) == len(EXCLUDED_CAPABILITIES)
            and all(str(row.get("status", "")).startswith(OUT_OF_SCOPE_STATUS) for row in out_of_scope)
            and bool(constraints)
            and all(constraints.values())
        )
        if not ok:
            problems.append(
                f"evidence {EVIDENCE_P7_06}: status/outOfScope/constraints no longer show the passed acknowledgement"
            )
        results["p706Limitations"] = {
            "passed": ok,
            "status": p706.get("status"),
            "outOfScopeCount": len(out_of_scope),
            "constraintsAllTrue": bool(constraints) and all(constraints.values()),
        }
    return results


def check_traceability(root: Path, problems: list) -> dict:
    def safe(relative: str) -> str:
        path = root / relative
        return read_text(path) if path.is_file() else ""

    statement = safe(DOC_STATEMENT)
    cutover = safe(DOC_CUTOVER)
    acceptance = safe(DOC_ACCEPTANCE)
    results = {
        "plannedEvidenceInStatement": PLANNED_EVIDENCE_NAME in statement,
        "checkpointInCutover": CHECKPOINT_ID in cutover,
        "plannedEvidenceInAcceptance": PLANNED_EVIDENCE_NAME in acceptance,
        "checkpointInAcceptance": CHECKPOINT_ID in acceptance,
    }
    for key, value in results.items():
        if not value:
            problems.append(f"traceability: {key} is false")
    return results


def main() -> int:
    parser = argparse.ArgumentParser(description="Static scope-consistency verification (P7-07)")
    parser.add_argument(
        "--root",
        type=Path,
        default=Path(__file__).resolve().parent.parent,
        help="repository root (default: the parent of tools/)",
    )
    parser.add_argument("--json", type=Path, help="write the machine-readable review to this path")
    args = parser.parse_args()

    root = args.root.resolve()
    problems: list = []

    inputs = {}
    for relative in (
        DOC_STATEMENT,
        DOC_CUTOVER,
        DOC_USER_GUIDE,
        DOC_HTTP_API,
        DOC_ACCEPTANCE,
        API_SPEC,
        *BACKEND_REFUSALS,
        *(path for path, _ in FRONTEND_DISCLOSURES),
        EVIDENCE_P4,
        EVIDENCE_P5,
        EVIDENCE_P7_06,
    ):
        path = root / relative
        if not path.is_file():
            problems.append(f"input missing: {relative}")
            continue
        inputs[relative] = sha256(path)

    statement_text = read_text(root / DOC_STATEMENT) if (root / DOC_STATEMENT).is_file() else ""
    cutover_text = read_text(root / DOC_CUTOVER) if (root / DOC_CUTOVER).is_file() else ""
    guide_text = read_text(root / DOC_USER_GUIDE) if (root / DOC_USER_GUIDE).is_file() else ""
    http_api_text = read_text(root / DOC_HTTP_API) if (root / DOC_HTTP_API).is_file() else ""

    spec = None
    if (root / API_SPEC).is_file():
        spec = load_json(root / API_SPEC, "openapi spec", problems)

    statement_rows = check_statement_table(statement_text, problems)
    cutover = check_cutover(cutover_text, problems)
    user_guide = check_user_guide(guide_text, problems)
    http_api = check_http_api(http_api_text, problems)
    api = check_openapi(spec, read_text(root / API_SPEC) if spec is not None else "", problems)
    backend = check_backend(root, problems)
    disclosures = check_frontend_disclosures(root, problems)
    frontend_scan = scan_frontend_sources(root, problems)
    compose = check_compose(root, problems)
    overclaim = check_overclaim(root, problems)
    evidence = check_evidence_chain(root, problems)
    traceability = check_traceability(root, problems)

    # Per-capability three-face matrix.
    capabilities = []
    for capability in EXCLUDED_CAPABILITIES:
        row = next((item for item in statement_rows if item["capability"] == capability), None)
        words = EXCLUDED_CAPABILITY_WORDS[capability]
        frontend_hits = [hit for hit in frontend_scan["hits"] if hit["capability"] == capability]
        api_hits = [hit for hit in api["forbiddenPaths"] if hit["word"] in words["path"]]
        capabilities.append(
            {
                "capability": capability,
                "documentExcluded": row is not None and str(row["status"]).startswith(OUT_OF_SCOPE_STATUS),
                "cutoverListed": capability in cutover["outOfScopeSentence"],
                "frontendNoEntry": not frontend_hits,
                "apiNoEndpoint": not api_hits,
            }
        )

    constraints = {
        "excludedCapabilitiesDeclared": len(statement_rows) == len(EXCLUDED_CAPABILITIES)
        and all(str(row["status"]).startswith(OUT_OF_SCOPE_STATUS) for row in statement_rows),
        "cutoverSentenceComplete": len(cutover["outOfScopeSentence"]) == len(EXCLUDED_CAPABILITIES),
        "userGuideDisclosed": all(squash(fragment) in squash(guide_text) for fragment in USER_GUIDE_FRAGMENTS),
        "httpApiStatementPresent": all(fragment in http_api_text for fragment in HTTP_API_FRAGMENTS),
        "apiRefusalContract": api.get("driverEnum") == DRIVER_ENUM and not api.get("forbiddenPaths"),
        "backendRefusalImplemented": bool(backend) and all(item["refusal"] for item in backend),
        "frontendDisclosuresPresent": bool(disclosures) and all(item["present"] for item in disclosures),
        "frontendSourcesClean": not frontend_scan["hits"],
        "composeBoundaryKept": all(value for face in compose.values() for value in face.values()),
        "noOverclaimPhrases": not overclaim,
        "evidenceChainPassed": bool(evidence)
        and all(item.get("passed") for item in evidence.values()),
        "traceabilityComplete": all(traceability.values()),
    }

    checker_path = Path(__file__).resolve()
    try:
        checker_rel = str(checker_path.relative_to(root))
    except ValueError:
        checker_rel = checker_path.name

    if problems:
        print(f"scope-consistency check FAILED with {len(problems)} problem(s):")
        for problem in problems:
            print(f"  - {problem}")
    else:
        print("scope-consistency check passed")
        print(f"  excluded capabilities: {len(EXCLUDED_CAPABILITIES)} (all {OUT_OF_SCOPE_STATUS} on every face)")
        print(f"  openapi paths: {api['paths']} (no excluded-capability path)")
        print(f"  backend refusals: {len(backend)} driver-touching write surfaces")
        print(f"  frontend product sources scanned: {frontend_scan['filesScanned']} (0 capability hits)")

    if args.json:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(
            json.dumps(
                {
                    "id": CHECKPOINT_ID,
                    "recordedAtUtc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
                    "status": "failed" if problems else "passed",
                    "root": str(root),
                    "capabilities": capabilities,
                    "documentFace": {
                        "statementTable": statement_rows,
                        "cutover": cutover,
                        "userGuide": user_guide,
                        "httpApi": http_api,
                    },
                    "apiFace": {
                        **api,
                        "backendRefusals": backend,
                    },
                    "frontendFace": {
                        "disclosures": disclosures,
                        "sources": frontend_scan,
                    },
                    "composeBoundary": compose,
                    "overclaim": overclaim,
                    "evidenceChain": evidence,
                    "traceability": traceability,
                    "inputs": inputs,
                    "checker": {"path": checker_rel, "sha256": sha256(checker_path)},
                    "constraints": constraints,
                    "problems": problems,
                    "humanApproval": None,
                    "externalAcceptance": None,
                },
                indent=2,
                sort_keys=True,
            )
            + "\n",
            encoding="utf-8",
        )

    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
