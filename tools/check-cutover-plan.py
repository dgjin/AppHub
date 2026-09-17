#!/usr/bin/env python3
"""Static verification for the cutover plan (P7-01).

Every check is static: no script is executed, no service is contacted, nothing
outside the repository is touched. The goal is to keep docs/cutover.md a
complete and honest plan: it must not claim an approval, switchover, stop or
freeze that has not happened, while every gate, owner, service takeover and
failure branch the cutover depends on is present and traceable to repository
paths and evidence files.

Checks:
  1. the ten required sections exist, each with at least three non-empty lines
  2. pre-gate table: expected header, at least eight gates, G1 to G10 present,
     statuses limited to the vocabulary 已完成 / pending / 部分完成 / 待
  3. owner/approval table: the five roles, with the assignee cell either 待定 or
     the one explicitly registered assignee (用户), while approval and
     approval-time cells stay 待定 (no approval may be prefilled, no
     unregistered name may appear)
  4. service takeover table: expected header, at least twelve rows, the first
     five columns non-empty
  5. failure branch table: expected header, B1 to B6 present, trigger, action,
     owner and evidence non-empty
  6. no phrase in the plan may permit double-writing (允许双写, 可以双写, ...);
     the boundary must also be stated in the required fragment 不得双写
  7. required fragments: the no-execution boundary, the approval matrix and
     every planned evidence reference
  8. forbidden fragments: claims that approval/switchover/stop/freeze already
     happened
  9. traceability: acceptance-ID references, promised repository paths exist on
     disk, and existing evidence files are referenced by their real names

Exit code 0 only when everything passes. --json PATH writes the machine-readable
checklist projection recorded as the P7-01 evidence artifact; a default run
does not write any file.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

PLAN_PATH = "docs/cutover.md"

REQUIRED_SECTIONS = (
    "前置门禁",
    "负责人/审批",
    "旧存量导出",
    "只读对比",
    "冻结写入",
    "最终差量对账",
    "切入口",
    "观察窗",
    "失败分支",
    "逐项服务接管",
)
MIN_SECTION_LINES = 3

GATES_HEADER = ("门禁", "要求", "证据", "当前状态")
EXPECTED_GATE_IDS = ("G1", "G2", "G3", "G4", "G5", "G6", "G7", "G8", "G9", "G10")
MIN_GATES = 8
STATUS_PREFIXES = ("已完成", "pending", "部分完成", "待")

OWNERS_HEADER = ("职责", "承担人", "批准", "批准时间", "记录位置")
OWNER_ROLES = ("业务负责人", "运维负责人", "切入口操作人", "观察窗负责人", "回退决策人")
PENDING_CELL = "待定"
# The user took all five owner roles on 2026-09-17, so exactly this name may be
# registered in the assignee cell; approval and approval time must stay 待定.
REGISTERED_ASSIGNEE = "用户"

SERVICES_HEADER = ("服务/功能", "旧系统", "新系统载体", "接管动作", "核验方法", "备注")
MIN_SERVICES = 12

BRANCHES_HEADER = ("分支", "触发条件", "立即动作", "回退边界", "负责人", "证据")
EXPECTED_BRANCH_IDS = ("B1", "B2", "B3", "B4", "B5", "B6")
MIN_BRANCHES = 6

PERMISSIVE_DOUBLE_WRITE_PHRASES = (
    "允许双写",
    "可以双写",
    "支持双写",
    "开启双写",
    "双写可行",
    "进行双写",
    "执行双写",
    "双写生效",
)

# Evidence the plan must reference. The first six files exist today and are also
# checked on disk; the rest are outputs of later P7 gates (or of this tool) and
# only have to be referenced by their exact future names, so a typo fails here.
EXISTING_EVIDENCE = (
    ("E/P5/ui-feature-parity.csv", "docs/evidence/P5/ui-feature-parity.csv"),
    ("E/P6/linux-install-upgrade.json", "docs/evidence/P6/linux-install-upgrade.json"),
    ("E/P6/backup-manifest-redacted.json", "docs/evidence/P6/backup-manifest-redacted.json"),
    ("E/P6/restore-drill.json", "docs/evidence/P6/restore-drill.json"),
    ("E/P6/monitor-alert-drill.json", "docs/evidence/P6/monitor-alert-drill.json"),
    ("E/P6/security-review.json", "docs/evidence/P6/security-review.json"),
)
PLANNED_EVIDENCE = (
    "E/P2/legacy-export/legacy-export-manifest.json",
    "E/P7/trial-observation.json",
    "E/P7/final-import-reconciliation.json",
    "E/P7/cutover-abort-and-recovery.json",
    "E/P7/single-writer-service-inventory.json",
    "E/P7/cutover-checklist.json",
)

PROMISED_PATHS = (
    "docs/migration.md",
    "docs/deployment.md",
    "docs/operations.md",
    "docs/backup-restore.md",
    "docs/runner-recovery.md",
    "docs/contracts/openapi.yaml",
    "deploy/bin/apphub-upgrade.sh",
    "deploy/bin/apphub-preflight.sh",
    "deploy/systemd/apphub-api.service",
    "deploy/sql/runner-registration.sql.template",
    "deploy/nginx/apphub.conf",
    "tools/legacy-export.ts",
)

ACCEPTANCE_REFERENCES = (
    "P2-04",
    "P2-05",
    "P2-06",
    "P6-03",
    "P7-02",
    "P7-03",
    "P7-04",
    "P7-05",
    "P7-07",
)

REQUIRED_FRAGMENTS = (
    "不是执行记录",
    "不得双写",
    "同一时间只允许一个系统接受写入",
    "未经明确批准，不得停止旧服务",
    "不得隔离旧写入口",
    "不得触碰共享 3306",
    "不预填",
    "进入维护窗口：",
    "冻结旧写入：",
    "切入口切换：",
    "旧服务停止/退役：",
    "127.0.0.1:3000",
) + PLANNED_EVIDENCE

FORBIDDEN_FRAGMENTS = ("已批准", "已切换", "已停止旧服务", "已冻结写入", "已完成切换")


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


def check_gates(text: str, problems: list) -> list:
    rows = find_table(text, GATES_HEADER, "gates", problems)
    results = []
    if rows is None:
        return results
    if len(rows) < MIN_GATES:
        problems.append(f"gates table: only {len(rows)} row(s), at least {MIN_GATES} required")
    seen = set()
    for index, cells in enumerate(rows, 1):
        if len(cells) != len(GATES_HEADER):
            problems.append(f"gates row {index}: expected {len(GATES_HEADER)} columns, found {len(cells)}")
            continue
        gate_cell, requirement, evidence, status = cells
        match = re.match(r"(G\d+)\b", gate_cell)
        if not match:
            problems.append(f"gates row {index}: '{gate_cell}' must start with a gate id like G1")
            continue
        gate_id = match.group(1)
        seen.add(gate_id)
        for column, value in (("requirement", requirement), ("evidence", evidence), ("status", status)):
            if not value:
                problems.append(f"gates: {gate_id} has an empty {column} cell")
        if status and not status.startswith(STATUS_PREFIXES):
            problems.append(f"gates: {gate_id} status '{status}' must start with one of {STATUS_PREFIXES}")
        results.append({"id": gate_id, "requirement": requirement, "evidence": evidence, "status": status})
    for gate_id in EXPECTED_GATE_IDS:
        if gate_id not in seen:
            problems.append(f"gates: missing gate {gate_id}")
    return results


def check_owners(text: str, problems: list) -> list:
    rows = find_table(text, OWNERS_HEADER, "owners", problems)
    results = []
    if rows is None:
        return results
    by_role = {}
    for index, cells in enumerate(rows, 1):
        if len(cells) != len(OWNERS_HEADER):
            problems.append(f"owners row {index}: expected {len(OWNERS_HEADER)} columns, found {len(cells)}")
            continue
        by_role[cells[0]] = cells
    for role in OWNER_ROLES:
        cells = by_role.get(role)
        if cells is None:
            problems.append(f"owners: missing role '{role}'")
            continue
        if cells[1] not in (PENDING_CELL, REGISTERED_ASSIGNEE):
            problems.append(
                f"owners: {role} assignee must stay {PENDING_CELL} or the registered "
                f"assignee '{REGISTERED_ASSIGNEE}', found '{cells[1]}'"
            )
        if cells[2] != PENDING_CELL:
            problems.append(f"owners: {role} approval must stay {PENDING_CELL}, found '{cells[2]}'")
        if cells[3] != PENDING_CELL:
            problems.append(f"owners: {role} approval time must stay {PENDING_CELL}, found '{cells[3]}'")
        results.append(
            {
                "responsibility": role,
                "assignee": cells[1],
                "approval": cells[2],
                "approvedAt": cells[3],
                "recordedWhere": cells[4],
            }
        )
    return results


def check_services(text: str, problems: list) -> list:
    rows = find_table(text, SERVICES_HEADER, "service takeover", problems)
    results = []
    if rows is None:
        return results
    if len(rows) < MIN_SERVICES:
        problems.append(f"service table: only {len(rows)} row(s), at least {MIN_SERVICES} required")
    columns = ((1, "旧系统"), (2, "新系统载体"), (3, "接管动作"), (4, "核验方法"))
    for index, cells in enumerate(rows, 1):
        if len(cells) != len(SERVICES_HEADER):
            problems.append(f"service row {index}: expected {len(SERVICES_HEADER)} columns, found {len(cells)}")
            continue
        service = cells[0] or f"row {index}"
        for column_index, column in columns:
            if not cells[column_index]:
                problems.append(f"service row '{service}': empty {column}")
        results.append(
            {
                "service": cells[0],
                "legacy": cells[1],
                "newCarrier": cells[2],
                "action": cells[3],
                "verification": cells[4],
                "notes": cells[5],
            }
        )
    return results


def check_branches(text: str, problems: list) -> list:
    rows = find_table(text, BRANCHES_HEADER, "failure branches", problems)
    results = []
    if rows is None:
        return results
    if len(rows) < MIN_BRANCHES:
        problems.append(f"failure branches table: only {len(rows)} row(s), at least {MIN_BRANCHES} required")
    seen = set()
    columns = ((1, "触发条件"), (2, "立即动作"), (4, "负责人"), (5, "证据"))
    for index, cells in enumerate(rows, 1):
        if len(cells) != len(BRANCHES_HEADER):
            problems.append(
                f"failure branch row {index}: expected {len(BRANCHES_HEADER)} columns, found {len(cells)}"
            )
            continue
        match = re.match(r"(B\d+)\b", cells[0])
        if not match:
            problems.append(f"failure branch row {index}: '{cells[0]}' must start with a branch id like B1")
            continue
        branch_id = match.group(1)
        seen.add(branch_id)
        for column_index, column in columns:
            if not cells[column_index]:
                problems.append(f"failure branch {branch_id}: empty {column}")
        results.append(
            {
                "branch": branch_id,
                "trigger": cells[1],
                "immediateAction": cells[2],
                "rollbackBoundary": cells[3],
                "owner": cells[4],
                "evidence": cells[5],
            }
        )
    for branch_id in EXPECTED_BRANCH_IDS:
        if branch_id not in seen:
            problems.append(f"failure branches: missing branch {branch_id}")
    return results


def check_double_write(text: str, problems: list) -> None:
    for lineno, line in enumerate(text.splitlines(), 1):
        for phrase in PERMISSIVE_DOUBLE_WRITE_PHRASES:
            if phrase in line:
                problems.append(f"line {lineno}: forbidden phrase '{phrase}' permits double-writing")


def check_fragments(text: str, problems: list) -> None:
    for fragment in REQUIRED_FRAGMENTS:
        if fragment not in text:
            problems.append(f"missing required fragment '{fragment}'")


def check_forbidden(text: str, problems: list) -> None:
    for lineno, line in enumerate(text.splitlines(), 1):
        for fragment in FORBIDDEN_FRAGMENTS:
            if fragment in line:
                problems.append(f"line {lineno}: forbidden fragment '{fragment}'")


def check_traceability(text: str, root: Path, problems: list) -> None:
    for acceptance_id in ACCEPTANCE_REFERENCES:
        if acceptance_id not in text:
            problems.append(f"missing acceptance reference {acceptance_id}")
    for token in PROMISED_PATHS:
        if token not in text:
            problems.append(f"path not referenced in the plan: {token}")
        elif not (root / token).exists():
            problems.append(f"referenced path missing on disk: {token}")
    for token, disk_path in EXISTING_EVIDENCE:
        if token not in text:
            problems.append(f"path not referenced in the plan: {token}")
        elif not (root / disk_path).exists():
            problems.append(f"referenced path missing on disk: {disk_path}")


def main() -> int:
    parser = argparse.ArgumentParser(description="Static verification of docs/cutover.md (P7-01)")
    parser.add_argument(
        "--root",
        type=Path,
        default=Path(__file__).resolve().parent.parent,
        help="repository root (default: the parent of tools/)",
    )
    parser.add_argument("--json", type=Path, help="write the machine-readable checklist to this path")
    args = parser.parse_args()

    root = args.root.resolve()
    plan = root / PLAN_PATH
    if not plan.is_file():
        print(f"ERROR: cutover plan not found at {plan}")
        return 1

    text = read_text(plan)
    problems: list = []

    sections = check_sections(text, problems)
    gates = check_gates(text, problems)
    owners = check_owners(text, problems)
    services = check_services(text, problems)
    branches = check_branches(text, problems)
    check_double_write(text, problems)
    check_fragments(text, problems)
    check_forbidden(text, problems)
    check_traceability(text, root, problems)

    constraints = {
        "dualWriteProhibited": "不得双写" in text
        and not any(phrase in text for phrase in PERMISSIVE_DOUBLE_WRITE_PHRASES),
        "stopLegacyRequiresApproval": "未经明确批准，不得停止旧服务" in text,
        "legacyWriteInletUntouched": "不得隔离旧写入口" in text,
        "sharedMysqlUntouched": "不得触碰共享 3306" in text,
        "ownerApprovalsPending": bool(owners)
        and all(owner["approval"] == PENDING_CELL and owner["approvedAt"] == PENDING_CELL
                for owner in owners),
        "ownerAssigneesRegistered": bool(owners)
        and all(owner["assignee"] in (PENDING_CELL, REGISTERED_ASSIGNEE) for owner in owners),
    }

    plan_digest = sha256(plan)
    checker_path = Path(__file__).resolve()
    try:
        checker_rel = str(checker_path.relative_to(root))
    except ValueError:
        checker_rel = checker_path.name

    if problems:
        print(f"cutover plan check FAILED with {len(problems)} problem(s):")
        for problem in problems:
            print(f"  - {problem}")
    else:
        gate_counts = {prefix: 0 for prefix in STATUS_PREFIXES}
        for gate in gates:
            for prefix in STATUS_PREFIXES:
                if gate["status"].startswith(prefix):
                    gate_counts[prefix] += 1
                    break
        summary = ", ".join(f"{prefix} {count}" for prefix, count in gate_counts.items() if count)
        print("cutover plan check passed")
        print(f"  sections: {len(sections)} (at least {MIN_SECTION_LINES} non-empty lines each)")
        print(f"  gates: {len(gates)} ({summary})")
        print(f"  owners: {len(owners)} (assignees registered, approvals {PENDING_CELL})")
        print(f"  service takeovers: {len(services)}")
        print(f"  failure branches: {len(branches)}")
    print(f"  sha256 {plan_digest[:16]}  {PLAN_PATH}")

    if args.json:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(
            json.dumps(
                {
                    "id": "P7-01",
                    "recordedAtUtc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
                    "status": "failed" if problems else "passed",
                    "root": str(root),
                    "plan": {"path": PLAN_PATH, "sha256": plan_digest},
                    "checker": {"path": checker_rel, "sha256": sha256(checker_path)},
                    "sections": sections,
                    "gates": gates,
                    "owners": owners,
                    "serviceTakeovers": services,
                    "failureBranches": branches,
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
