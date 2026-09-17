#!/usr/bin/env python3
"""Static verification for the known-limitations statement (P7-06).

Every check is static: no script is executed, no service is contacted, nothing
outside the repository is touched. The goal is to keep docs/known-limitations.md
a complete and honest statement of what the product does NOT do: the six
accepted limitation areas, the pending-IdP identity boundary and every
out-of-scope capability must be present and traceable to repository paths and
evidence files, while no phrase may claim a capability that does not exist.

Checks:
  1. the ten required sections exist, each with at least three non-empty lines
  2. limitation digest table: expected header, L1 to L6 present, every cell of
     every row non-empty
  3. out-of-scope table: expected header, all six excluded capabilities
     present, every status still 不做, carrier and boundary cells non-empty
  4. required fragments: the honest boundary statements (sandbox, short
     downtime, unrecoverable history, no simple rollback to Express, artifact
     rollback vs business DB, master-key loss, OIDC pending, out-of-scope
     nouns, planned evidence names)
  5. forbidden fragments: claims that a capability exists or that there are no
     limitations
  6. traceability: acceptance-ID references, promised repository paths exist on
     disk, and referenced evidence files exist by their real names

Exit code 0 only when everything passes. --json PATH writes the machine-readable
acknowledgement projection recorded as the P7-06 evidence artifact; a default
run does not write any file.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

DOC_PATH = "docs/known-limitations.md"

REQUIRED_SECTIONS = (
    "限制清单",
    "受信同机非恶意沙箱",
    "LOCAL_PROCESS/短停机",
    "旧历史不可恢复",
    "legacy 不可回滚",
    "制品不回滚业务 DB",
    "密钥缺失限制",
    "OIDC 待企业 IdP",
    "一期外能力",
    "界面级限制索引与复核关系",
)
MIN_SECTION_LINES = 3

LIMITATIONS_HEADER = ("编号", "限制领域", "事实边界", "用户可观察行为", "来源")
EXPECTED_LIMITATION_IDS = ("L1", "L2", "L3", "L4", "L5", "L6")
MIN_LIMITATIONS = 6

OUT_OF_SCOPE_HEADER = ("能力", "一期状态", "当前真实载体", "边界说明")
OUT_OF_SCOPE_STATUS = "不做"
EXPECTED_OUT_OF_SCOPE = (
    "自动 git 推送部署",
    "多租户",
    "多主机",
    "PTY",
    "蓝绿零停机",
    "容器制品发布",
)

# Evidence the document must reference. The first nine files exist today and
# are also checked on disk; the last two are the outputs of this checkpoint and
# of P7-07 and only have to be referenced by their exact future names, so a
# typo fails here.
EXISTING_EVIDENCE = (
    ("E/P2/data-loss-register.json", "docs/evidence/P2/data-loss-register.json"),
    ("E/P4/environment-driver-tests.json", "docs/evidence/P4/environment-driver-tests.json"),
    ("E/P4/switchover-failure-drill.json", "docs/evidence/P4/switchover-failure-drill.json"),
    ("E/P4/immutable-rollback-tests.json", "docs/evidence/P4/immutable-rollback-tests.json"),
    ("E/P6/backup-manifest-redacted.json", "docs/evidence/P6/backup-manifest-redacted.json"),
    ("E/P6/restore-drill.json", "docs/evidence/P6/restore-drill.json"),
    ("E/P6/nfr-budgets.json", "docs/evidence/P6/nfr-budgets.json"),
    ("E/P7/cutover-checklist.json", "docs/evidence/P7/cutover-checklist.json"),
    ("E/P7/trial-observation.json", "docs/evidence/P7/trial-observation.json"),
)
PLANNED_EVIDENCE = (
    "E/P7/limitations-acknowledgement.json",
    "E/P7/scope-consistency-review.json",
)

PROMISED_PATHS = (
    "docs/architecture.md",
    "docs/migration.md",
    "docs/deployment.md",
    "docs/backup-restore.md",
    "docs/runner-recovery.md",
    "docs/cutover.md",
    "docs/manual/user-guide.md",
    "tools/legacy-export.ts",
)

ACCEPTANCE_REFERENCES = (
    "P2-06",
    "P4-01",
    "P4-05",
    "P4-06",
    "P6-05",
    "P6-06",
    "P6-07",
    "P7-02",
    "P7-06",
    "P7-07",
)

REQUIRED_FRAGMENTS = (
    # acknowledgement positioning and evidence discipline
    "不是审批记录",
    "不等于人类审批或上线授权",
    # L1 trusted same-machine, non-malicious sandbox
    "同机低权限进程不是恶意租户沙箱",
    "不得宣称隔离不可信项目或抵御宿主 root",
    # L2 LOCAL_PROCESS and short downtime
    "一期仅实现 LOCAL_PROCESS",
    "不承诺蓝绿零停机",
    # L3 unrecoverable legacy history
    "不可恢复",
    "不通过伪造补齐",
    # L4 no simple rollback to the legacy system
    "不能简单切回 Express",
    # L5 artifact rollback does not roll back business data or schema
    "不恢复应用数据，也不恢复数据库 schema",
    "不提供 down migration",
    # L6 master-key loss boundary
    "丢失使已存秘密版本不可读",
    "受控保管",
    # OIDC pending enterprise IdP
    "OIDC 留作身份适配边界",
    "本期不宣称支持企业 SSO",
    # out-of-phase-1 capabilities and the compose script boundary
    "自动 git 推送部署",
    "多租户",
    "多主机",
    "PTY",
    "蓝绿零停机",
    "容器制品发布",
    "受控脚本",
) + PLANNED_EVIDENCE

FORBIDDEN_FRAGMENTS = (
    "已支持企业 SSO",
    "支持多租户",
    "支持多主机",
    "支持自动 git 推送部署",
    "支持蓝绿零停机",
    "支持容器制品发布",
    "提供 PTY",
    "零停机发布",
    "无已知限制",
    "没有任何限制",
)


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(65536), b""):
            digest.update(chunk)
    return digest.hexdigest()


def read_text(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="replace")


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


def check_sections(text: str, problems: list) -> list:
    counts = {name: 0 for name in REQUIRED_SECTIONS}
    present = set()
    current = None
    for raw in text.splitlines():
        stripped = raw.strip()
        if stripped.startswith("## "):
            name = stripped[3:].strip()
            if name in counts:
                present.add(name)
                current = name
            else:
                current = None
            continue
        if current and stripped:
            counts[current] += 1
    results = []
    for name in REQUIRED_SECTIONS:
        if name not in present:
            problems.append(f"missing required section '## {name}'")
            results.append({"name": name, "nonEmptyLines": 0})
            continue
        if counts[name] < MIN_SECTION_LINES:
            problems.append(
                f"section '{name}' has only {counts[name]} non-empty line(s), "
                f"at least {MIN_SECTION_LINES} required"
            )
        results.append({"name": name, "nonEmptyLines": counts[name]})
    return results


def check_limitations(text: str, problems: list) -> list:
    rows = find_table(text, LIMITATIONS_HEADER, "limitations", problems)
    results = []
    if rows is None:
        return results
    if len(rows) < MIN_LIMITATIONS:
        problems.append(f"limitations table: only {len(rows)} row(s), at least {MIN_LIMITATIONS} required")
    seen = set()
    for index, cells in enumerate(rows, 1):
        if len(cells) != len(LIMITATIONS_HEADER):
            problems.append(f"limitation row {index}: expected {len(LIMITATIONS_HEADER)} columns, found {len(cells)}")
            continue
        match = re.match(r"(L\d+)\b", cells[0])
        if not match:
            problems.append(f"limitation row {index}: '{cells[0]}' must start with an id like L1")
            continue
        limitation_id = match.group(1)
        seen.add(limitation_id)
        for column, value in (
            ("限制领域", cells[1]),
            ("事实边界", cells[2]),
            ("用户可观察行为", cells[3]),
            ("来源", cells[4]),
        ):
            if not value:
                problems.append(f"limitation {limitation_id}: empty {column}")
        results.append(
            {
                "id": limitation_id,
                "area": cells[1],
                "boundary": cells[2],
                "observable": cells[3],
                "source": cells[4],
            }
        )
    for limitation_id in EXPECTED_LIMITATION_IDS:
        if limitation_id not in seen:
            problems.append(f"limitations: missing limitation {limitation_id}")
    return results


def check_out_of_scope(text: str, problems: list) -> list:
    rows = find_table(text, OUT_OF_SCOPE_HEADER, "out-of-scope", problems)
    results = []
    if rows is None:
        return results
    seen = set()
    for index, cells in enumerate(rows, 1):
        if len(cells) != len(OUT_OF_SCOPE_HEADER):
            problems.append(f"out-of-scope row {index}: expected {len(OUT_OF_SCOPE_HEADER)} columns, found {len(cells)}")
            continue
        capability, status, carrier, boundary = cells
        if not capability:
            problems.append(f"out-of-scope row {index}: empty 能力 cell")
            continue
        seen.add(capability)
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
    for capability in EXPECTED_OUT_OF_SCOPE:
        if capability not in seen:
            problems.append(f"out-of-scope: missing capability '{capability}'")
    return results


def check_fragments(text: str, problems: list) -> None:
    for fragment in REQUIRED_FRAGMENTS:
        if fragment not in text:
            problems.append(f"missing required fragment '{fragment}'")


def check_forbidden(text: str, problems: list) -> None:
    for lineno, line in enumerate(text.splitlines(), 1):
        for fragment in FORBIDDEN_FRAGMENTS:
            if fragment in line:
                problems.append(f"line {lineno}: forbidden fragment '{fragment}' claims an unsupported capability")


def check_traceability(text: str, root: Path, problems: list) -> None:
    for acceptance_id in ACCEPTANCE_REFERENCES:
        if acceptance_id not in text:
            problems.append(f"missing acceptance reference {acceptance_id}")
    for token in PROMISED_PATHS:
        if token not in text:
            problems.append(f"path not referenced in the statement: {token}")
        elif not (root / token).exists():
            problems.append(f"referenced path missing on disk: {token}")
    for token, disk_path in EXISTING_EVIDENCE:
        if token not in text:
            problems.append(f"path not referenced in the statement: {token}")
        elif not (root / disk_path).exists():
            problems.append(f"referenced path missing on disk: {disk_path}")


def main() -> int:
    parser = argparse.ArgumentParser(description="Static verification of docs/known-limitations.md (P7-06)")
    parser.add_argument(
        "--root",
        type=Path,
        default=Path(__file__).resolve().parent.parent,
        help="repository root (default: the parent of tools/)",
    )
    parser.add_argument("--json", type=Path, help="write the machine-readable acknowledgement to this path")
    args = parser.parse_args()

    root = args.root.resolve()
    document = root / DOC_PATH
    if not document.is_file():
        print(f"ERROR: known-limitations statement not found at {document}")
        return 1

    text = read_text(document)
    problems: list = []

    sections = check_sections(text, problems)
    limitations = check_limitations(text, problems)
    out_of_scope = check_out_of_scope(text, problems)
    check_fragments(text, problems)
    check_forbidden(text, problems)
    check_traceability(text, root, problems)

    constraints = {
        "trustedHostSandboxDisclosed": "同机低权限进程不是恶意租户沙箱" in text
        and "不得宣称隔离不可信项目或抵御宿主 root" in text,
        "localProcessShortDowntimeDisclosed": "一期仅实现 LOCAL_PROCESS" in text
        and "不承诺蓝绿零停机" in text,
        "legacyHistoryUnrecoverableDisclosed": "不可恢复" in text and "不通过伪造补齐" in text,
        "legacyRollbackRefusedDisclosed": "不能简单切回 Express" in text,
        "artifactRollbackDbBoundaryDisclosed": "不恢复应用数据，也不恢复数据库 schema" in text
        and "不提供 down migration" in text,
        # Named after the master-key loss boundary (L6). Deliberately avoids the word
        # "secret" in the key: the P6-08 security scan blocks secret-named assignments
        # that hold a short literal, and this is a boolean over documentation fragments.
        "masterKeyLossBoundaryDisclosed": "丢失使已存秘密版本不可读" in text and "受控保管" in text,
        "oidcPendingIdpDisclosed": "OIDC 留作身份适配边界" in text
        and "本期不宣称支持企业 SSO" in text,
        "outOfScopeExclusionsComplete": bool(out_of_scope)
        and all(row["status"].startswith(OUT_OF_SCOPE_STATUS) for row in out_of_scope)
        and set(EXPECTED_OUT_OF_SCOPE).issubset({row["capability"] for row in out_of_scope}),
        "noCapabilityOverclaim": not any(fragment in text for fragment in FORBIDDEN_FRAGMENTS),
        "acknowledgementBoundaryStated": "不是审批记录" in text
        and "不等于人类审批或上线授权" in text,
    }

    document_digest = sha256(document)
    checker_path = Path(__file__).resolve()
    try:
        checker_rel = str(checker_path.relative_to(root))
    except ValueError:
        checker_rel = checker_path.name

    if problems:
        print(f"known-limitations check FAILED with {len(problems)} problem(s):")
        for problem in problems:
            print(f"  - {problem}")
    else:
        print("known-limitations check passed")
        print(f"  sections: {len(sections)} (at least {MIN_SECTION_LINES} non-empty lines each)")
        print(f"  limitations: {len(limitations)} ({'..'.join(EXPECTED_LIMITATION_IDS[:1] + EXPECTED_LIMITATION_IDS[-1:])})")
        print(f"  out-of-scope capabilities: {len(out_of_scope)} (all {OUT_OF_SCOPE_STATUS})")
    print(f"  sha256 {document_digest[:16]}  {DOC_PATH}")

    if args.json:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(
            json.dumps(
                {
                    "id": "P7-06",
                    "recordedAtUtc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
                    "status": "failed" if problems else "passed",
                    "root": str(root),
                    "document": {"path": DOC_PATH, "sha256": document_digest},
                    "checker": {"path": checker_rel, "sha256": sha256(checker_path)},
                    "sections": sections,
                    "limitations": limitations,
                    "outOfScope": out_of_scope,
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
