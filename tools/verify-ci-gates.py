#!/usr/bin/env python3
"""P6-02 CI gate verifier: refuses to pass on drifted counts or softened gates.

Modes (all exit 0 only when their rules held; every refusal names the reason):

backend   Exact surefire inventory: report count, total test count, zero
          failures/errors/skips, required suite classes present, and per-file
          attribute/outcome consistency (a truncated or tampered report cannot
          pass) - mirroring tools/collect-test-evidence.py.
frontend  Vitest JUnit totals: exact suite/test counts, zero skips.
e2e       Playwright JUnit totals: exact test count, zero failures/errors/skips.
workflow  .github/workflows/ci.yml structure: required jobs and their gate
          steps exist, nothing softens a gate (continue-on-error, if: false),
          every job declares a positive timeout.
needs     The `gate` job's needs JSON must show result "success" for every
          required job (a failed, cancelled or skipped job fails this check).

Usage examples:
  python3 tools/verify-ci-gates.py backend --surefire-dir DIR --expected-reports 62 \
      --expected-tests 12822 --require-suite dev.apphub.core.ProjectSchemaMySqlTest
  python3 tools/verify-ci-gates.py frontend --junit x.xml --expected-suites 14 --expected-tests 171
  python3 tools/verify-ci-gates.py workflow --file .github/workflows/ci.yml
  python3 tools/verify-ci-gates.py needs --env-json '{"backend": {"result": "success"}}'
"""

import argparse
import json
import xml.etree.ElementTree as ET
from pathlib import Path

REQUIRED_JOBS = ("backend", "frontend", "contracts", "e2e")

# Step-name fragments that must exist in each job: without them the gate would
# be hollow (docker preflight, real runs, count verification, aggregation).
REQUIRED_STEPS = {
    "backend": ("Docker preflight", "Backend full regression", "Verify report totals"),
    "frontend": ("Type check", "Vitest", "Verify frontend counts", "Production build"),
    "contracts": ("Tools unittest", "OpenAPI structure", "Redocly"),
    "e2e": ("Start isolated stack", "Playwright smoke", "Verify E2E outcomes"),
    "gate": ("Reject any required job", "Workflow structure"),
}


def refuse(message):
    raise SystemExit("REFUSING CI PASS: " + message)


def observed_outcomes(cases):
    return {
        "tests": len(cases),
        **{key: sum(case.find(tag) is not None for case in cases)
           for key, tag in (("failures", "failure"), ("errors", "error"), ("skipped", "skipped"))},
    }


def verify_backend(args):
    reports = sorted(
        report for directory in args.surefire_dir for report in directory.glob("TEST-*.xml")
    )
    if not reports:
        refuse("no TEST-*.xml surefire reports found")
    names = []
    totals = {"tests": 0, "failures": 0, "errors": 0, "skipped": 0}
    for report in reports:
        root = ET.parse(report).getroot()
        if root.tag != "testsuite":
            refuse(f"{report.name}: expected a single <testsuite> root element")
        observed = observed_outcomes(root.findall("testcase"))
        if any(int(root.get(key, "-1")) != count for key, count in observed.items()):
            refuse(f"{report.name}: JUnit counts do not match test outcomes")
        names.append(root.get("name"))
        for key in totals:
            totals[key] += observed[key]
    if len(reports) != args.expected_reports:
        refuse(f"expected {args.expected_reports} surefire reports, found {len(reports)}")
    if totals["tests"] != args.expected_tests:
        refuse(f"expected {args.expected_tests} backend tests, found {totals['tests']}")
    if any(totals[key] for key in ("failures", "errors", "skipped")):
        refuse(f"backend outcomes are not clean: {totals}")
    missing = [suite for suite in args.require_suite if suite not in names]
    if missing:
        refuse("required suites missing from the run: " + ", ".join(missing))
    return {"mode": "backend", "reports": len(reports), "suites": names,
            "requiredSuites": list(args.require_suite), **totals}


def verify_junit(args, mode):
    if not args.junit.is_file():
        refuse(f"{args.junit} does not exist; no test outcome artifact to verify")
    root = ET.parse(args.junit).getroot()
    if root.tag == "testsuite":
        suites = [root]
    elif root.tag == "testsuites":
        suites = root.findall("testsuite")
        if not suites:
            refuse(f"{args.junit}: JUnit root has no testsuite entries")
    else:
        refuse(f"{args.junit}: unrecognized JUnit root element '{root.tag}'")
    cases = []
    for suite in suites:
        suite_cases = suite.findall("testcase")
        if mode == "frontend":
            # Vitest writes complete attributes; enforce them like
            # tools/collect-test-evidence.py so a tampered artifact cannot pass.
            observed = observed_outcomes(suite_cases)
            if any(int(suite.get(key, "-1")) != count for key, count in observed.items()):
                refuse(f"{args.junit}: JUnit counts do not match test outcomes")
        cases.extend(suite_cases)
    totals = {"suites": len(suites), **observed_outcomes(cases)}
    if args.expected_suites is not None and totals["suites"] != args.expected_suites:
        refuse(f"expected {args.expected_suites} {mode} suites, found {totals['suites']}")
    if totals["tests"] != args.expected_tests:
        refuse(f"expected {args.expected_tests} {mode} tests, found {totals['tests']}")
    if any(totals[key] for key in ("failures", "errors", "skipped")):
        refuse(f"{mode} outcomes are not clean: {totals}")
    return {"mode": mode, "junit": str(args.junit), **totals}


def verify_workflow(args):
    import yaml  # pinned in tools/requirements-verification.txt

    document = yaml.safe_load(args.file.read_text())
    if not isinstance(document, dict):
        refuse("workflow file is not a YAML mapping")
    # YAML 1.1 parses the bare key `on` as boolean True.
    triggers = document.get("on", document.get(True))
    if not isinstance(triggers, dict) or not {"push", "pull_request", "workflow_dispatch"} <= set(triggers):
        refuse("workflow must run on push, pull_request and workflow_dispatch")
    jobs = document.get("jobs")
    if not isinstance(jobs, dict):
        refuse("workflow has no jobs mapping")
    for job_name in REQUIRED_JOBS + ("gate",):
        job = jobs.get(job_name)
        if not isinstance(job, dict):
            refuse(f"required job '{job_name}' is missing")
        if job.get("continue-on-error"):
            refuse(f"job '{job_name}' softens the gate via continue-on-error")
        timeout = job.get("timeout-minutes")
        if not isinstance(timeout, (int, float)) or timeout <= 0:
            refuse(f"job '{job_name}' must declare a positive timeout-minutes")
        steps = job.get("steps")
        if not isinstance(steps, list) or not steps:
            refuse(f"job '{job_name}' has no steps")
        step_names = [str(step.get("name", "")) for step in steps if isinstance(step, dict)]
        for fragment in REQUIRED_STEPS.get(job_name, ()):
            if not any(fragment in name for name in step_names):
                refuse(f"job '{job_name}' lost required step matching '{fragment}'")
        for step in steps:
            if not isinstance(step, dict):
                continue
            if step.get("continue-on-error"):
                refuse(f"job '{job_name}' step '{step.get('name')}' uses continue-on-error")
            condition = step.get("if")
            if condition is False or (isinstance(condition, str) and condition.strip().lower() == "false"):
                refuse(f"job '{job_name}' step '{step.get('name')}' is disabled with if: false")
    return {"mode": "workflow", "file": str(args.file),
            "jobs": list(REQUIRED_JOBS) + ["gate"],
            "requiredSteps": {job: list(fragments) for job, fragments in REQUIRED_STEPS.items()}}


def verify_needs(args):
    payload = json.loads(args.env_json)
    if not isinstance(payload, dict):
        refuse("needs JSON is not a mapping")
    results = {name: (value or {}).get("result") if isinstance(value, dict) else None
               for name, value in payload.items()}
    missing = [name for name in REQUIRED_JOBS if name not in results]
    if missing:
        refuse("needs JSON has no result for: " + ", ".join(missing))
    bad = [f"{name}={results[name]}" for name in REQUIRED_JOBS if results[name] != "success"]
    if bad:
        refuse("required jobs did not succeed: " + ", ".join(bad))
    return {"mode": "needs", "results": {name: results[name] for name in REQUIRED_JOBS}}


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    commands = parser.add_subparsers(dest="command", required=True)

    backend = commands.add_parser("backend", help="Verify exact surefire totals and required suites")
    backend.add_argument("--surefire-dir", action="append", type=Path, required=True)
    backend.add_argument("--expected-reports", type=int, required=True)
    backend.add_argument("--expected-tests", type=int, required=True)
    backend.add_argument("--require-suite", action="append", default=[])
    backend.set_defaults(handler=verify_backend)

    for name in ("frontend", "e2e"):
        check = commands.add_parser(name, help=f"Verify {name} JUnit totals (zero skips)")
        check.add_argument("--junit", type=Path, required=True)
        check.add_argument("--expected-tests", type=int, required=True)
        check.add_argument("--expected-suites", type=int)
        check.set_defaults(handler=verify_junit, mode=name)

    workflow = commands.add_parser("workflow", help="Verify required gates exist and cannot be softened")
    workflow.add_argument("--file", type=Path, required=True)
    workflow.set_defaults(handler=verify_workflow)

    needs = commands.add_parser("needs", help="Verify every required job result is exactly success")
    needs.add_argument("--env-json", required=True)
    needs.set_defaults(handler=verify_needs)

    args = parser.parse_args()
    summary = args.handler(args) if not hasattr(args, "mode") else args.handler(args, args.mode)
    summary["status"] = "passed"
    print(json.dumps(summary, ensure_ascii=False))


if __name__ == "__main__":
    main()
