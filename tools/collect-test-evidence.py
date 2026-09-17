#!/usr/bin/env python3
import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import xml.etree.ElementTree as ET


def main():
    parser = argparse.ArgumentParser(description="Collect JUnit outcomes without properties, logs, credentials or stack traces.")
    parser.add_argument("reports", nargs="+", type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--environment", required=True)
    parser.add_argument("--suite", action="append", default=[], help="Exact test class to include; repeat for multiple classes")
    args = parser.parse_args()
    suites = ET.Element("testsuites")
    manifest = {"recordedAt": datetime.now(timezone.utc).isoformat(), "environment": args.environment,
                "selectedSuites": args.suite, "reports": []}
    found_suites = set()
    totals = {key: 0 for key in ("tests", "failures", "errors", "skipped")}
    files = sorted({file for directory in args.reports for file in directory.glob("TEST-*.xml")})
    if not files:
        raise SystemExit("No JUnit reports found; cannot record passing evidence")
    for file in files:
        data = file.read_bytes()
        root = ET.fromstring(data)
        if root.tag == "testsuite":
            suites_in_file = [root]
        elif root.tag == "testsuites":
            # Vitest (frontend) writes one <testsuite> per test file under a
            # <testsuites> root; each suite is verified with the same exact
            # count rules as a surefire file.
            suites_in_file = root.findall("testsuite")
            if not suites_in_file:
                raise SystemExit("JUnit report has no testsuite entries; refusing inconsistent evidence")
        else:
            raise SystemExit("Unrecognized JUnit root element; refusing inconsistent evidence")
        selected = False
        for source in suites_in_file:
            if args.suite and source.get("name") not in args.suite:
                continue
            selected = True
            if source.get("name") in found_suites:
                raise SystemExit("Duplicate JUnit suite across reports; refusing ambiguous evidence: "
                                 + str(source.get("name")))
            found_suites.add(source.get("name"))
            cases = source.findall("testcase")
            observed = {"tests": len(cases), **{key: sum(case.find(tag) is not None for case in cases)
                        for key, tag in (("failures", "failure"), ("errors", "error"), ("skipped", "skipped"))}}
            if any(int(source.get(key, "-1")) != count for key, count in observed.items()):
                raise SystemExit("JUnit counts do not match test outcomes; refusing inconsistent evidence")
            suite = ET.SubElement(suites, "testsuite", {key: value for key, value in source.attrib.items()
                                                     if key in {"name", "tests", "failures", "errors", "skipped", "time", "timestamp"}})
            for key in totals:
                totals[key] += observed[key]
            for case in cases:
                outcome = ET.SubElement(suite, "testcase", {key: value for key, value in case.attrib.items()
                                                           if key in {"name", "classname", "time"}})
                for child in case:
                    if child.tag in {"failure", "error", "skipped"}:
                        ET.SubElement(outcome, child.tag)
        if selected:
            manifest["reports"].append({"file": file.name, "sha256": hashlib.sha256(data).hexdigest()})
    if set(args.suite) - found_suites:
        raise SystemExit("Requested JUnit suites are missing; refusing incomplete evidence")
    suites.attrib.update({key: str(value) for key, value in totals.items()})
    manifest["totals"] = totals
    manifest["status"] = "passed" if totals["tests"] > 0 and not any(totals[key] for key in ("failures", "errors", "skipped")) else "not-passed"
    args.output.parent.mkdir(parents=True, exist_ok=True)
    ET.indent(suites)
    ET.ElementTree(suites).write(args.output, encoding="utf-8", xml_declaration=True)
    args.output.with_suffix(".json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(json.dumps({"status": manifest["status"], **totals}))
    if manifest["status"] != "passed":
        raise SystemExit(1)


if __name__ == "__main__":
    main()
