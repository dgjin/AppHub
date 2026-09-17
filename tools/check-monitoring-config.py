#!/usr/bin/env python3
"""Static verification for deploy/monitoring/ and docs/operations.md (P6-04).

Every check is static: no exporter, no Prometheus and no Alertmanager is started, no
network is touched. The goal is to keep the monitoring material honest even while the
production Linux deployment is deferred, and to fail closed whenever a rule drifts away
from the metrics the API actually exports or from the runbook that documents it.

Checks:
  1. the three files under deploy/monitoring/ parse as YAML
  2. prometheus.yml: global intervals present; rule_files resolves to apphub-alerts.yml
     in the same directory; the alerting target is the Alertmanager loopback address;
     exactly one scrape job, on the loopback API address, with metrics_path
     /actuator/prometheus (never through nginx, never a wildcard bind)
  3. apphub-alerts.yml: unique alert names; every expression references only metric
     families derived from the API's operations sources; severity in {warning, critical};
     `for` at least 1m; summary/description non-empty; runbook names
     docs/operations.md#<alert name lowercased>, and docs/operations.md carries exactly
     the matching `### <AlertName>` headings (no orphan rule, no orphan runbook)
  4. the P6-04 signals - queue depth and age, lost leases, frozen work, runner registry,
     runner heartbeats, instance health, database, observation freshness, disk, backup
     presence and age - are each referenced by at least one rule
  5. alertmanager.yml: every route references a defined receiver; each webhook receiver
     sends resolved notifications; inhibit rules only name defined alerts; grouping and
     repeat timings present
  6. no secret material in deploy/monitoring/ (long hex/base64 tokens, non-empty
     password/token/secret values)
  7. docs/deployment.md references the monitoring material and docs/operations.md
  8. SHA-256 inventory of every checked file

Exit code 0 only when everything passes. --json PATH writes a machine-readable report.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from pathlib import Path

import yaml

MONITORING_FILES = ("prometheus.yml", "apphub-alerts.yml", "alertmanager.yml")
API_METRICS_SOURCES = (
    "backend/apphub-api/src/main/java/dev/apphub/api/operations/OperationsConfiguration.java",
    "backend/apphub-api/src/main/java/dev/apphub/api/operations/OperationsSnapshotService.java",
)
PROMQL_WORDS = {
    "up", "and", "or", "unless", "on", "ignoring", "group_left", "group_right", "by",
    "without", "offset", "bool", "absent", "rate", "increase", "avg_over_time",
}
SEVERITIES = {"warning", "critical"}
# The confirmed P6-07 budgets, pinned verbatim: retuning a deployment is allowed, but the shipped
# rule silently drifting from the registered number is not. Each entry is (alert, exact expr).
CONFIRMED_BUDGETS = (
    ("ApphubDiskPressure", "apphub_disk_used_ratio > 0.85"),
    ("ApphubBackupStale", "apphub_backup_age_seconds > 93600"),
)
SIGNAL_COVERAGE = {
    "queue depth": ("apphub_jobs_queued",),
    "queue latency": ("apphub_jobs_oldest_queued_age_seconds",),
    "lost leases": ("apphub_jobs_expired_leases",),
    "frozen work": ("apphub_jobs_frozen_unknown",),
    "runner registry": ("apphub_runners_registered",),
    "runner heartbeats": ("apphub_runner_max_heartbeat_age_seconds",),
    "instance health": ("apphub_service_instances_health_unknown",),
    "database": ("apphub_db_up",),
    "observation freshness": ("apphub_observation_fresh",),
    "disk": ("apphub_disk_used_ratio",),
    "backup presence": ("apphub_backup_present",),
    "backup age": ("apphub_backup_age_seconds",),
}
SECRET_PATTERNS = (
    re.compile(r"\b[0-9a-fA-F]{32,}\b"),
    re.compile(r"\b[A-Za-z0-9+/]{40,}={0,2}\b"),
    re.compile(r"(?i)^\s*(password|passwd|token|secret|api[_-]?key)\s*:\s*\S+"),
)


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def parse_yaml(path: Path, problems: list, label: str):
    try:
        document = yaml.safe_load(path.read_text(encoding="utf-8"))
    except yaml.YAMLError as failure:
        problems.append(f"{label}: not valid YAML: {failure}")
        return None
    if not isinstance(document, dict):
        problems.append(f"{label}: top level must be a mapping")
        return None
    return document


def api_metric_families(root: Path, problems: list) -> set:
    derived = set()
    for relative in API_METRICS_SOURCES:
        path = root / relative
        if not path.is_file():
            problems.append(f"metric source missing: {relative}")
            continue
        derived.update(re.findall(r"apphub_[a-z0-9_]+", path.read_text(encoding="utf-8")))
    derived = {name for name in derived if name != "apphub_" and not name.endswith("_")}
    if len(derived) < 10:
        problems.append(f"derived only {len(derived)} metric families from the API sources; refusing to trust an empty surface")
    return derived


def expr_metrics(expr: str) -> set:
    scrubbed = re.sub(r"\{[^}]*\}", "{}", expr)
    scrubbed = re.sub(r'"[^"]*"', '""', scrubbed)
    tokens = set(re.findall(r"\b[a-z][a-z0-9_]*\b", scrubbed))
    return tokens - PROMQL_WORDS


def check_prometheus(document, problems: list):
    global_config = document.get("global") or {}
    for key in ("scrape_interval", "evaluation_interval"):
        if key not in global_config:
            problems.append(f"prometheus.yml: global.{key} is required")
    if document.get("rule_files") != ["apphub-alerts.yml"]:
        problems.append("prometheus.yml: rule_files must be exactly [apphub-alerts.yml] (resolved next to the config)")
    alertmanagers = ((document.get("alerting") or {}).get("alertmanagers")) or []
    targets = [target for entry in alertmanagers for config in entry.get("static_configs", [])
               for target in config.get("targets", [])]
    if targets != ["127.0.0.1:9093"]:
        problems.append(f"prometheus.yml: alertmanager target must be exactly 127.0.0.1:9093, found {targets}")
    jobs = document.get("scrape_configs") or []
    if len(jobs) != 1:
        problems.append(f"prometheus.yml: expected exactly one scrape job, found {len(jobs)}")
        return
    job = jobs[0]
    if job.get("job_name") != "apphub-api":
        problems.append("prometheus.yml: the scrape job must stay named apphub-api (the rules select on it)")
    if job.get("metrics_path") != "/actuator/prometheus":
        problems.append("prometheus.yml: metrics_path must be /actuator/prometheus")
    scraped = [target for config in job.get("static_configs", []) for target in config.get("targets", [])]
    if scraped != ["127.0.0.1:8081"]:
        problems.append(f"prometheus.yml: the target must be exactly 127.0.0.1:8081 (loopback, never through nginx), found {scraped}")


def check_alert_rules(document, root: Path, known_metrics: set, problems: list) -> dict:
    rules = [rule for group in document.get("groups") or [] for rule in group.get("rules") or []]
    if not rules:
        problems.append("apphub-alerts.yml: no rules found")
        return {}
    names = {}
    referenced = set()
    for rule in rules:
        name = rule.get("alert")
        if not name or not re.fullmatch(r"Apphub[A-Za-z0-9]+", str(name)):
            problems.append(f"apphub-alerts.yml: alert name missing or malformed: {name!r}")
            continue
        if name in names:
            problems.append(f"apphub-alerts.yml: duplicate alert name {name}")
        names[name] = rule
        expr = rule.get("expr") or ""
        if not expr:
            problems.append(f"{name}: expr is required")
        else:
            for metric in sorted(expr_metrics(str(expr))):
                referenced.add(metric)
                if metric not in known_metrics:
                    problems.append(f"{name}: expression references unknown metric {metric!r}")
        for_duration = str(rule.get("for") or "")
        match = re.fullmatch(r"(\d+)([smh])", for_duration)
        if not match:
            problems.append(f"{name}: `for` must be a plain duration like 5m, found {for_duration!r}")
        else:
            seconds = int(match.group(1)) * {"s": 1, "m": 60, "h": 3600}[match.group(2)]
            if seconds < 60:
                problems.append(f"{name}: `for` below 1m risks flapping on a single bad scrape")
        severity = (rule.get("labels") or {}).get("severity")
        if severity not in SEVERITIES:
            problems.append(f"{name}: severity must be one of {sorted(SEVERITIES)}, found {severity!r}")
        annotations = rule.get("annotations") or {}
        for key in ("summary", "description"):
            if not str(annotations.get(key) or "").strip():
                problems.append(f"{name}: annotations.{key} must not be empty")
        runbook = str(annotations.get("runbook") or "")
        expected = f"docs/operations.md#{str(name).lower()}"
        if runbook != expected:
            problems.append(f"{name}: runbook must be {expected!r}, found {runbook!r}")
    for alert, expected_expr in CONFIRMED_BUDGETS:
        rule = names.get(alert)
        if rule is None:
            problems.append(f"apphub-alerts.yml: confirmed P6-07 rule {alert} is missing")
            continue
        actual_expr = str(rule.get("expr") or "").strip()
        if actual_expr != expected_expr:
            problems.append(
                f"{alert}: expr must stay the confirmed P6-07 budget {expected_expr!r}, found {actual_expr!r}"
            )
    for signal, metrics in SIGNAL_COVERAGE.items():
        if not referenced.intersection(metrics):
            problems.append(f"coverage: no rule references {signal} ({', '.join(metrics)})")
    check_operations_runbooks(root, set(names), problems)
    return names


def check_operations_runbooks(root: Path, rule_names: set, problems: list):
    path = root / "docs" / "operations.md"
    if not path.is_file():
        problems.append("docs/operations.md is missing")
        return
    headings = set(re.findall(r"^### (Apphub[A-Za-z0-9]+)\s*$", path.read_text(encoding="utf-8"), re.MULTILINE))
    for name in sorted(rule_names - headings):
        problems.append(f"{name}: no `### {name}` runbook heading in docs/operations.md")
    for name in sorted(headings - rule_names):
        problems.append(f"{name}: runbook heading in docs/operations.md has no matching rule in apphub-alerts.yml")


def check_alertmanager(document, rule_names: set, problems: list):
    receivers = {receiver.get("name") for receiver in document.get("receivers") or []}
    if not receivers:
        problems.append("alertmanager.yml: no receivers defined")
    route = document.get("route") or {}
    if route.get("receiver") not in receivers:
        problems.append(f"alertmanager.yml: route.receiver {route.get('receiver')!r} is not a defined receiver")
    for key in ("group_by", "group_wait", "group_interval", "repeat_interval"):
        if not route.get(key):
            problems.append(f"alertmanager.yml: route.{key} is required")
    for child in route.get("routes") or []:
        if child.get("receiver") not in receivers:
            problems.append(f"alertmanager.yml: child route receiver {child.get('receiver')!r} is not a defined receiver")
    for receiver in document.get("receivers") or []:
        webhooks = receiver.get("webhook_configs") or []
        if not webhooks and not receiver.get("email_configs"):
            problems.append(f"alertmanager.yml: receiver {receiver.get('name')!r} has no webhook or email config")
        for webhook in webhooks:
            if not str(webhook.get("url") or "").startswith("http"):
                problems.append(f"alertmanager.yml: receiver {receiver.get('name')!r} webhook url is missing")
            if webhook.get("send_resolved") is not True:
                problems.append(f"alertmanager.yml: receiver {receiver.get('name')!r} must send resolved notifications")

    def matcher_alert_names(matchers):
        found = set()
        for matcher in matchers or []:
            match = re.fullmatch(r"alertname\s*=~?\s*\"([^\"]+)\"", str(matcher).strip())
            if match:
                found.update(part.strip() for part in match.group(1).split("|") if part.strip())
        return found

    inhibits = document.get("inhibit_rules") or []
    if not inhibits:
        problems.append("alertmanager.yml: at least one inhibit rule is expected")
    for index, inhibit in enumerate(inhibits):
        for side in ("source_matchers", "target_matchers"):
            for name in sorted(matcher_alert_names(inhibit.get(side))):
                if name not in rule_names:
                    problems.append(f"alertmanager.yml: inhibit rule {index + 1} {side} names unknown alert {name!r}")


def check_secret_scan(monitoring: Path, problems: list):
    for name in MONITORING_FILES:
        path = monitoring / name
        if not path.is_file():
            problems.append(f"deploy/monitoring/{name} is missing")
            continue
        for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
            for pattern in SECRET_PATTERNS:
                if pattern.search(line):
                    problems.append(f"deploy/monitoring/{name}:{number}: possible secret material")
                    break


def check_doc_cross_references(root: Path, problems: list):
    path = root / "docs" / "deployment.md"
    if not path.is_file():
        problems.append("docs/deployment.md is missing")
        return
    text = path.read_text(encoding="utf-8")
    for needle in ("deploy/monitoring/prometheus.yml", "deploy/monitoring/alertmanager.yml", "docs/operations.md"):
        if needle not in text:
            problems.append(f"docs/deployment.md must reference {needle}")


def main() -> int:
    parser = argparse.ArgumentParser(description="Static verification of deploy/monitoring/ (P6-04)")
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parent.parent,
                        help="repository root (default: the parent of tools/)")
    parser.add_argument("--json", type=Path, help="write a machine-readable report to this path")
    args = parser.parse_args()

    root = args.root.resolve()
    monitoring = root / "deploy" / "monitoring"
    problems: list = []

    if not monitoring.is_dir():
        print(f"ERROR: deploy/monitoring/ not found under {root}")
        return 1

    documents = {}
    for name in MONITORING_FILES:
        if not (monitoring / name).is_file():
            problems.append(f"deploy/monitoring/{name} is missing")
            continue
        documents[name] = parse_yaml(monitoring / name, problems, f"deploy/monitoring/{name}")

    known_metrics = api_metric_families(root, problems) | {"up"}
    rule_names = {}
    if documents.get("prometheus.yml") is not None:
        check_prometheus(documents["prometheus.yml"], problems)
    if documents.get("apphub-alerts.yml") is not None:
        rule_names = check_alert_rules(documents["apphub-alerts.yml"], root, known_metrics, problems)
    if documents.get("alertmanager.yml") is not None:
        check_alertmanager(documents["alertmanager.yml"], set(rule_names), problems)
    check_secret_scan(monitoring, problems)
    check_doc_cross_references(root, problems)

    inventory = {str(path.relative_to(root)): sha256(path)
                 for path in sorted(monitoring.glob("*")) if path.is_file()}
    inventory[str((root / "docs" / "operations.md").relative_to(root))] = sha256(root / "docs" / "operations.md")

    if problems:
        print(f"monitoring config check FAILED with {len(problems)} problem(s):")
        for problem in problems:
            print(f"  - {problem}")
    else:
        print("monitoring config check passed")
        print(f"  files: {len(inventory)}")
        print(f"  alerts: {len(rule_names)}; signals covered: {len(SIGNAL_COVERAGE)}")
        print("  checks: prometheus scrape/alerting shape, rule metrics/severities/runbooks, coverage, alertmanager routing, secret scan, doc cross references")
    for rel, digest in inventory.items():
        print(f"  sha256 {digest[:16]}  {rel}")

    if args.json:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(json.dumps({
            "status": "failed" if problems else "passed",
            "root": str(root),
            "problems": problems,
            "alerts": sorted(rule_names),
            "metricFamilies": sorted(known_metrics),
            "files": inventory,
        }, indent=2, sort_keys=True) + "\n", encoding="utf-8")

    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
