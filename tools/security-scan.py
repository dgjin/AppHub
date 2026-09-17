#!/usr/bin/env python3
"""P6-08 security scan: dependency advisories (OSV), committed secret material and the
runner/compose privilege surface.

Three dimensions behind one command:

  1. deps - every npm package pinned in package-lock.json and every external Maven
     coordinate in the reactor's dependency lists is checked against OSV.dev. Critical,
     high and severity-unknown findings are blocking unless a waiver in
     deploy/security-exceptions.json (or --exceptions) records id, package, scope, reason
     and the confirmation. The Maven lists are produced by:

       env -u DOCKER_CONTEXT JAVA_HOME="$PWD/.tools/java21" \
         PATH="$PWD/.tools/java21/bin:$PATH" ./backend/mvnw -B -ntp -f backend/pom.xml \
         test-compile dependency:list -DoutputFile=target/security-deps.txt

     Missing lists fail closed with that command in the message; reactor-local dev.apphub
     artifacts are not queried (they are built here, not resolved from a repository).
  2. secrets - repository files (excluding .git/.local/.tools/node_modules/dist/target/
     build/coverage/__pycache__ and binaries) are scanned for full PEM private-key bodies,
     well-known token prefixes (AWS/GitHub/Slack/Google/OpenAI), credentials embedded in
     URLs and secret-named assignments holding a literal value. Placeholder vocabulary,
     expression forms, URL values and truncated fixture keys are filtered; the config
     surface (.env*, *.template, *.yml, *.yaml, *.properties) additionally rejects long
     hex/base64 blobs, where a raw high-entropy value has no legitimate reason to live.
  3. privileges - the runner/API/core runtime surface, the systemd units, the env templates
     and every compose file in the tree must not reference a Docker socket, DOCKER_HOST or
     grant docker/ambient privileges (ADR-07: compose only via controlled scripts; the
     runner never gets the Docker socket by default). deploy/'s own banned-fragment sweep
     stays with check-deploy-config.py; this scan pins the runtime and unit-level surface.

Exit code 0 only when nothing blocks and no structural problem remains. --json PATH writes
a machine-readable report with the recording time, the scanner's own SHA-256 and the
SHA-256 of every input the verdict depends on.
--osv-responses PATH replays recorded OSV answers offline for tools/test_security_scan.py;
the default queries api.osv.dev in batches.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import sys
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

OSV_BATCH_URL = "https://api.osv.dev/v1/querybatch"
OSV_VULN_URL = "https://api.osv.dev/v1/vulns/"
OSV_BATCH_SIZE = 500
# "Blocking" is the gate's 阻断级: something must be fixed or explicitly waived with a
# recorded confirmation. UNKNOWN blocks too - a severity that cannot be established from
# the advisory is not releasable without a human disposition.
BLOCKING_SEVERITIES = {"CRITICAL", "HIGH", "UNKNOWN"}

SKIP_DIRS = {
    ".git", ".local", ".tools", "node_modules", "dist", "target", "build", "coverage",
    "__pycache__",
}
MAX_FILE_BYTES = 2 * 1024 * 1024
MAVEN_LIST_GLOB = "backend/apphub-*/target/security-deps.txt"
MAVEN_COMMAND = (
    'env -u DOCKER_CONTEXT JAVA_HOME="$PWD/.tools/java21" PATH="$PWD/.tools/java21/bin:$PATH" '
    "./backend/mvnw -B -ntp -f backend/pom.xml test-compile dependency:list "
    "-DoutputFile=target/security-deps.txt"
)

# ----------------------------------------------------------------------------- secrets

PLACEHOLDER_SUBSTRINGS = (
    "placeholder", "change-me", "change_me", "changeme", "replace", "redacted", "example",
    "sample", "dummy", "fixture", "fake", "your-", "your_", "my_", "my-", "xxxx", "****",
    "todo", "test", "demo", "password", "passwd", "secret", "marker", "localhost", "invalid",
)
FULL_VALUE_PLACEHOLDERS = {"none", "null", "nil", "empty", "undefined", "true", "false"}

# High-confidence prefixes: a hit is a finding regardless of file type.
TOKEN_RULES = (
    ("aws-access-key-id", re.compile(r"(?<![A-Za-z0-9])(?:AKIA|ASIA)[0-9A-Z]{16}(?![A-Za-z0-9])")),
    ("github-token", re.compile(r"(?<![A-Za-z0-9_])gh[pousr]_[A-Za-z0-9]{36,255}(?![A-Za-z0-9_])")),
    ("github-fine-grained-token", re.compile(r"(?<![A-Za-z0-9_])github_pat_[A-Za-z0-9_]{22,255}(?![A-Za-z0-9_])")),
    ("slack-token", re.compile(r"(?<![A-Za-z0-9-])xox[abprs]-[0-9A-Za-z-]{10,255}(?![A-Za-z0-9-])")),
    ("google-api-key", re.compile(r"(?<![A-Za-z0-9_-])AIza[0-9A-Za-z_\-]{35}(?![A-Za-z0-9_-])")),
    ("openai-key", re.compile(r"(?<![A-Za-z0-9_-])sk-[A-Za-z0-9_\-]{32,255}(?![A-Za-z0-9_-])")),
)
CREDENTIAL_URL_RE = re.compile(
    r"(?<![A-Za-z0-9+.\-])([a-zA-Z][a-zA-Z0-9+.\-]*)://([^/\s:@]{1,64}):([^/\s@]{1,64})@"
)
# A real PEM body is always hundreds of base64 characters; the test suite's deliberate
# fixtures are truncated to a handful ("MIIB"), which must not be reported as a key.
# The body regex is applied right after a header match, so it only allows trailing spaces
# on the header line and then the consecutive base64 lines that follow.
PEM_HEADER_RE = re.compile(r"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----")
PEM_BODY_RE = re.compile(r"[ \t]*\r?\n((?:[A-Za-z0-9+/=]+[ \t]*\r?\n)+)")
PEM_MIN_BODY_CHARS = 64
PEM_BODY_ALPHABET_RE = re.compile(r"[^A-Za-z0-9+/=]")

# Secret-shaped keys, normalized ([-_.] removed, lowercased) before matching: this way
# APPHUB_BOOTSTRAP_ADMIN_PASSWORD and apiKey are both recognized, not just a bare word.
SECRET_KEY_WORDS = (
    "password", "passwd", "secret", "token", "apikey", "accesskey", "privatekey",
    "clientsecret", "authtoken", "credential", "passphrase",
)
ASSIGN_CANDIDATE_RE = re.compile(r"([A-Za-z_][A-Za-z0-9_.\-]*)\"?\s*(?<![<>=!+\-*/%])[:=](?!=)\s*(.+)")
# Only the config surface gets the generic entropy rules: node_modules integrity hashes in
# lockfiles and method names in source produced nothing but noise (277 false base64 blobs
# in the calibration run), while a raw HEX/BASE64 value in config has no honest reason.
# The base64 class deliberately omits '/': $ref paths and enum lists are not token material
# (check-deploy-config.py made the same call), and a slash-free run must still mix digits
# and letters before it is reported.
SENSITIVE_SUFFIXES = (".env", ".template", ".yml", ".yaml", ".properties")
HEX_BLOB_RE = re.compile(r"(?<![0-9a-fA-F])[0-9a-fA-F]{32,}(?![0-9a-fA-F])")
B64_BLOB_RE = re.compile(r"(?<![A-Za-z0-9+])[A-Za-z0-9+]{40,}={0,2}(?![A-Za-z0-9+=])")

EXPRESSION_CHARS = "$(){}[]<>%\\"


def is_sensitive_surface(path: Path) -> bool:
    name = path.name
    return name.startswith(".env") or any(name.endswith(suffix) for suffix in SENSITIVE_SUFFIXES)


def placeholder(value: str) -> bool:
    lowered = value.lower()
    if lowered in FULL_VALUE_PLACEHOLDERS:
        return True
    return any(word in lowered for word in PLACEHOLDER_SUBSTRINGS)


def literal_value(remainder: str):
    """Split an assignment remainder into (value, quoted, rest-after-value). Unquoted
    values are single tokens; `rest` tells an actual value from prose or a code statement
    that merely contains a colon or equals sign."""
    value = remainder.strip()
    if not value:
        return None, True, ""
    if value[0] in "\"'`":
        end = value.find(value[0], 1)
        if end == -1:
            return None, True, ""
        return value[1:end], True, value[end + 1:]
    parts = value.split(None, 1)
    rest = parts[1].strip() if len(parts) > 1 else ""
    return parts[0], False, rest


def secret_like(value: str) -> bool:
    """A literal worth reporting: long enough, not a placeholder and carrying a digit or a
    non-hyphen symbol. Pure alphabetic words, hyphenated phrases, pure hexadecimal values
    (digests, git hashes, deliberate test markers) and dotted references are documentation
    or identifiers, not credentials; raw hex secrets in configuration stay covered by the
    hex-blob rule on the config surface."""
    if len(value) < 10 or placeholder(value):
        return False
    if any(char in value for char in EXPRESSION_CHARS):
        return False
    if value.startswith("/") or re.match(r"[a-zA-Z][a-zA-Z0-9+.\-]*://", value):
        return False
    if re.fullmatch(r"[A-Z][A-Z0-9_]{5,}", value):
        return False
    if re.fullmatch(r"[0-9a-fA-F]+", value):
        return False
    return bool(re.search(r"[0-9]", value)) or bool(re.search(r"[^A-Za-z0-9\s\-_.]", value))


def scan_assignments(line: str) -> str | None:
    for match in ASSIGN_CANDIDATE_RE.finditer(line):
        key = re.sub(r"[._\-]", "", match.group(1).lower())
        if not any(word in key for word in SECRET_KEY_WORDS):
            continue
        value, quoted, rest = literal_value(match.group(2))
        if value is None:
            continue
        if not quoted:
            # An unquoted token that ends a statement or is followed by prose is a code
            # reference or documentation, not a configuration value: "secretRefs;",
            # "execution_jobs.id = ...", "credentials: same-origin; the module ...".
            if value.endswith((";", ",", ")", "]", "}")):
                continue
            if rest and not rest.startswith(("#", "//", ";", "--")):
                continue
        elif len(value.split()) >= 5:
            # A quoted sentence in a report or description, not a credential.
            continue
        if secret_like(value):
            return f"secret-named assignment holds a literal value (len {len(value)}) for key ending '{match.group(1)[-24:]}'"
    return None


def scan_credential_urls(line: str) -> str | None:
    for match in CREDENTIAL_URL_RE.finditer(line):
        password = match.group(3)
        if len(password) < 6 or placeholder(password):
            continue
        if any(char in password for char in EXPRESSION_CHARS):
            continue
        return f"credential embedded in URL for scheme '{match.group(1)}'"
    return None


def scan_pem(text: str) -> list:
    found = []
    for match in PEM_HEADER_RE.finditer(text):
        body = PEM_BODY_RE.match(text, match.end())
        if not body:
            continue
        body_chars = len(PEM_BODY_ALPHABET_RE.sub("", body.group(1)))
        if body_chars < PEM_MIN_BODY_CHARS:
            continue
        found.append((text.count("\n", 0, match.start()) + 1, body_chars))
    return found


def scan_text(text: str, path: Path) -> list:
    findings = []
    for line_number, line in enumerate(text.splitlines(), start=1):
        for name, pattern in TOKEN_RULES:
            if pattern.search(line):
                findings.append({"rule": name, "path": str(path), "line": line_number,
                                 "detail": f"{name} pattern matched", "blocking": True})
        credential = scan_credential_urls(line)
        if credential:
            findings.append({"rule": "credential-in-url", "path": str(path), "line": line_number,
                             "detail": credential, "blocking": True})
        assignment = scan_assignments(line)
        if assignment:
            findings.append({"rule": "secret-assignment", "path": str(path), "line": line_number,
                             "detail": assignment, "blocking": True})
        if is_sensitive_surface(path):
            for name, pattern in (("hex-blob", HEX_BLOB_RE), ("base64-blob", B64_BLOB_RE)):
                blob = pattern.search(line)
                if not blob or placeholder(blob.group(0)):
                    continue
                if name == "base64-blob" and not (re.search(r"[0-9]", blob.group(0))
                                                  and re.search(r"[A-Za-z]", blob.group(0))):
                    continue
                findings.append({"rule": name, "path": str(path), "line": line_number,
                                 "detail": f"high-entropy {name} in config surface (len {len(blob.group(0))})",
                                 "blocking": True})
                break
    for line_number, body_chars in scan_pem(text):
        findings.append({"rule": "private-key", "path": str(path), "line": line_number,
                         "detail": f"private key body of {body_chars} base64 characters",
                         "blocking": True})
    return findings


# -------------------------------------------------------------------------- privileges

PRIVILEGE_FRAGMENTS = ("docker.sock", "/var/run/docker", "DOCKER_HOST", "docker compose", "docker-compose")
PRIVILEGE_TARGETS = (
    "backend/apphub-api/src/main",
    "backend/apphub-core/src/main",
    "backend/apphub-runner/src/main",
    "deploy/systemd",
    "deploy/env",
)
COMPOSE_NAME_RE = re.compile(r"(docker-)?compose[\w.-]*\.ya?ml")
COMPOSE_FORBIDDEN = (
    ("docker.sock", re.compile(r"docker\.sock")),
    ("privileged", re.compile(r"privileged\s*:\s*true")),
    ("host-network", re.compile(r"network_mode\s*:\s*host")),
)


def check_privileges(root: Path, problems: list) -> tuple:
    findings = []
    scanned = 0
    for target in PRIVILEGE_TARGETS:
        base = root / target
        if not base.exists():
            problems.append(f"privilege surface target missing: {target}")
            continue
        for path in walk(base):
            text = read_text(path)
            if text is None:
                continue
            scanned += 1
            relative = str(path.relative_to(root))
            for line_number, line in enumerate(text.splitlines(), start=1):
                for fragment in PRIVILEGE_FRAGMENTS:
                    if fragment in line:
                        findings.append({"rule": "privilege-fragment", "path": relative,
                                         "line": line_number,
                                         "detail": f"'{fragment}' on the runner/API runtime or deployment surface",
                                         "blocking": True})
                if path.suffix == ".service":
                    key = line.split("=", 1)[0].strip()
                    value = line.split("=", 1)[1].strip() if "=" in line else ""
                    if key == "SupplementaryGroups":
                        findings.append({"rule": "systemd-group", "path": relative, "line": line_number,
                                         "detail": f"supplementary groups granted: '{value}'",
                                         "blocking": True})
                    if key == "AmbientCapabilities" and value and value != "~":
                        findings.append({"rule": "systemd-capability", "path": relative, "line": line_number,
                                         "detail": f"ambient capabilities granted: '{value}'",
                                         "blocking": True})
    compose_files = [path for path in walk(root) if COMPOSE_NAME_RE.fullmatch(path.name)]
    for path in compose_files:
        text = read_text(path)
        if text is None:
            continue
        relative = str(path.relative_to(root))
        for line_number, line in enumerate(text.splitlines(), start=1):
            for name, pattern in COMPOSE_FORBIDDEN:
                if pattern.search(line):
                    findings.append({"rule": f"compose-{name}", "path": relative, "line": line_number,
                                     "detail": f"compose grants '{name}' instead of staying a controlled script",
                                     "blocking": True})
    return findings, {"fragmentFiles": scanned, "composeFiles": [str(p.relative_to(root)) for p in compose_files]}


# ------------------------------------------------------------------------------- deps

MAVEN_PART_RE = re.compile(r"^(?P<group>[A-Za-z0-9_.\-]+):(?P<artifact>[A-Za-z0-9_.\-]+):"
                           r"(?P<type>[a-z]+):(?:(?P<classifier>[A-Za-z0-9_.\-]+):)?"
                           r"(?P<version>[A-Za-z0-9_.\-]+):(?P<scope>[a-z]+)$")


def npm_packages(root: Path, problems: list) -> list:
    path = root / "package-lock.json"
    if not path.is_file():
        problems.append("package-lock.json is missing; npm dependencies cannot be checked")
        return []
    try:
        document = json.loads(path.read_text(encoding="utf-8"))
    except json.JSONDecodeError as failure:
        problems.append(f"package-lock.json is not valid JSON: {failure}")
        return []
    packages = set()
    for location, entry in (document.get("packages") or {}).items():
        if not location or not isinstance(entry, dict):
            continue
        version = entry.get("version")
        if not version or entry.get("link"):
            continue
        name = location.rsplit("node_modules/", 1)[-1]
        packages.add((name, version))
    if len(packages) < 10:
        problems.append(f"package-lock.json yielded only {len(packages)} packages; the parse is probably broken")
    return sorted(packages)


def maven_coordinates(root: Path, problems: list) -> list:
    lists = sorted(root.glob(MAVEN_LIST_GLOB))
    if not lists:
        problems.append(f"no Maven dependency lists found ({MAVEN_LIST_GLOB}); run: {MAVEN_COMMAND}")
        return []
    coordinates = set()
    for path in lists:
        text = read_text(path)
        if text is None:
            continue
        for line in text.splitlines():
            head = line.split(" -- ")[0].strip()
            match = MAVEN_PART_RE.match(head)
            if not match:
                continue
            if match.group("group") == "dev.apphub" or match.group("type") == "pom":
                continue
            coordinates.add((match.group("group"), match.group("artifact"), match.group("version")))
    if not coordinates:
        problems.append(f"Maven dependency lists {lists} yielded no external coordinates")
    return sorted(coordinates)


def post_json(url: str, payload: dict) -> dict:
    request = urllib.request.Request(
        url, data=json.dumps(payload).encode("utf-8"),
        headers={"Content-Type": "application/json", "User-Agent": "apphub-security-scan"},
        method="POST")
    with urllib.request.urlopen(request, timeout=60) as response:
        return json.loads(response.read().decode("utf-8"))


def fetch_vuln(vuln_id: str) -> dict:
    request = urllib.request.Request(
        OSV_VULN_URL + vuln_id,
        headers={"User-Agent": "apphub-security-scan"}, method="GET")
    with urllib.request.urlopen(request, timeout=60) as response:
        return json.loads(response.read().decode("utf-8"))


def severity_of(vuln: dict) -> str:
    specific = vuln.get("database_specific") or {}
    severity = specific.get("severity")
    if isinstance(severity, str) and severity.strip():
        return severity.strip().upper()
    cvss = specific.get("cvss")
    score = cvss.get("score") if isinstance(cvss, dict) else None
    if isinstance(score, (int, float)):
        if score >= 9:
            return "CRITICAL"
        if score >= 7:
            return "HIGH"
        if score >= 4:
            return "MODERATE"
        return "LOW"
    return "UNKNOWN"


def fixed_versions(vuln: dict, ecosystem: str, name: str) -> list:
    versions = set()
    for affected in vuln.get("affected") or []:
        package = affected.get("package") or {}
        if package.get("ecosystem") != ecosystem:
            continue
        if str(package.get("name", "")).lower() != name.lower():
            continue
        for range_ in affected.get("ranges") or []:
            for event in range_.get("events") or []:
                if event.get("fixed"):
                    versions.add(event["fixed"])
    return sorted(versions)


def load_exceptions(root: Path, explicit, problems: list) -> list:
    path = Path(explicit) if explicit else root / "deploy" / "security-exceptions.json"
    if not path.is_file():
        return []
    try:
        document = json.loads(path.read_text(encoding="utf-8"))
    except json.JSONDecodeError as failure:
        problems.append(f"{path}: not valid JSON: {failure}")
        return []
    if not isinstance(document, list):
        problems.append(f"{path}: top level must be a list of waiver records")
        return []
    records = []
    for index, entry in enumerate(document):
        missing = [field for field in ("id", "package", "scope", "reason", "confirmedBy", "confirmedAt")
                   if not isinstance(entry, dict) or not str(entry.get(field) or "").strip()]
        if missing:
            problems.append(f"{path}: waiver {index + 1} is missing {', '.join(missing)}")
            continue
        records.append(entry)
    return records


def evaluate_advisories(queried: list, vulns_by_coordinate: dict, exceptions: list, problems: list) -> tuple:
    findings = []
    waived = []
    used = set()
    for ecosystem, name, version in queried:
        for vuln in vulns_by_coordinate.get((ecosystem, name, version), []):
            severity = severity_of(vuln)
            finding = {
                "rule": "osv-advisory", "package": name, "version": version,
                "ecosystem": ecosystem, "id": vuln.get("id", ""),
                "aliases": sorted(vuln.get("aliases") or []),
                "severity": severity, "summary": vuln.get("summary", ""),
                "detail": f"{severity} advisory {vuln.get('id', '')} for {name}@{version}",
                "fixed": fixed_versions(vuln, ecosystem, name),
                "blocking": severity in BLOCKING_SEVERITIES,
            }
            waiver = next((record for record in exceptions
                           if record["id"] == finding["id"] and record["package"] == name), None)
            if waiver:
                used.add((waiver["id"], waiver["package"]))
                finding["blocking"] = False
                finding["waived"] = True
                waived.append({key: waiver[key] for key in
                               ("id", "package", "scope", "reason", "confirmedBy", "confirmedAt")})
            findings.append(finding)
    for record in exceptions:
        if (record["id"], record["package"]) not in used:
            problems.append(f"stale exception: {record['id']} for {record['package']} matches no current advisory")
    return findings, waived


def check_deps(root: Path, replay_path, exceptions: list, problems: list) -> tuple:
    packages = npm_packages(root, problems)
    maven = maven_coordinates(root, problems)
    queried = [("npm", name, version) for name, version in packages]
    queried += [("Maven", f"{group}:{artifact}", version) for group, artifact, version in maven]

    vulns_by_coordinate: dict = {}
    fetched = 0
    if replay_path:
        try:
            replay = json.loads(Path(replay_path).read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as failure:
            problems.append(f"--osv-responses {replay_path}: unreadable: {failure}")
            replay = {}
        if not isinstance(replay, dict):
            problems.append(f"--osv-responses {replay_path}: top level must be an object with a 'responses' map")
            replay = {}
        for ecosystem, name, version in queried:
            key = f"{ecosystem}|{name}|{version}"
            vulns_by_coordinate[(ecosystem, name, version)] = list((replay.get("responses") or {}).get(key) or [])
        mode = "replay"
    else:
        mode = "live"
        try:
            ids_by_coordinate: dict = {}
            for start in range(0, len(queried), OSV_BATCH_SIZE):
                chunk = queried[start:start + OSV_BATCH_SIZE]
                response = post_json(OSV_BATCH_URL, {"queries": [
                    {"package": {"ecosystem": ecosystem, "name": name}, "version": version}
                    for ecosystem, name, version in chunk]})
                for (ecosystem, name, version), result in zip(chunk, response.get("results") or []):
                    ids_by_coordinate[(ecosystem, name, version)] = [
                        entry["id"] for entry in (result or {}).get("vulns") or []]
            details: dict = {}
            for coordinate, ids in ids_by_coordinate.items():
                for vuln_id in ids:
                    if vuln_id not in details:
                        details[vuln_id] = fetch_vuln(vuln_id)
                        fetched += 1
                vulns_by_coordinate[coordinate] = [details[vuln_id] for vuln_id in ids]
        except (urllib.error.URLError, TimeoutError, json.JSONDecodeError, KeyError) as failure:
            problems.append(f"OSV query failed: {failure}; no dependency verdict is possible without the API")
            return [], [], {"npmPackages": len(packages), "mavenCoordinates": len(maven),
                            "osvMode": mode, "advisories": 0}

    findings, waived = evaluate_advisories(queried, vulns_by_coordinate, exceptions, problems)
    summary = {"npmPackages": len(packages), "mavenCoordinates": len(maven),
               "osvMode": mode, "advisories": len(findings), "detailsFetched": fetched}
    return findings, waived, summary


# ----------------------------------------------------------------------------- helpers

def read_text(path: Path):
    try:
        data = path.read_bytes()
    except OSError:
        return None
    if len(data) > MAX_FILE_BYTES or b"\x00" in data[:1024]:
        return None
    try:
        return data.decode("utf-8")
    except UnicodeDecodeError:
        return None


def walk(base: Path):
    for dirpath, dirnames, filenames in os.walk(base):
        dirnames[:] = sorted(name for name in dirnames if name not in SKIP_DIRS)
        for name in sorted(filenames):
            yield Path(dirpath) / name


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def inventory(root: Path, problems: list) -> dict:
    paths = [root / "package-lock.json", root / "backend" / "pom.xml"]
    paths += [root / "backend" / f"apphub-{module}" / "pom.xml" for module in ("core", "api", "runner")]
    paths += sorted(root.glob(MAVEN_LIST_GLOB))
    for sub in ("systemd", "env"):
        paths += [path for path in sorted((root / "deploy" / sub).glob("*")) if path.is_file()]
    recorded = {}
    for path in paths:
        if path.is_file():
            recorded[str(path.relative_to(root))] = sha256(path)
    if len(recorded) < 8:
        problems.append(f"input inventory holds only {len(recorded)} files; the repository surface moved")
    return recorded


def check_secrets(root: Path, problems: list) -> tuple:
    findings = []
    scanned = skipped = 0
    for path in walk(root):
        text = read_text(path)
        if text is None:
            skipped += 1
            continue
        scanned += 1
        relative = path.relative_to(root)
        for finding in scan_text(text, relative):
            finding["path"] = str(relative)
            findings.append(finding)
    if scanned < 100:
        problems.append(f"secret scan only saw {scanned} text files; the walk is probably broken")
    return findings, {"filesScanned": scanned, "skipped": skipped}


def main() -> int:
    parser = argparse.ArgumentParser(description="P6-08 security scan (dependencies, secrets, privileges)")
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parent.parent,
                        help="repository root (default: the parent of tools/)")
    parser.add_argument("--checks", default="deps,secrets,privileges",
                        help="comma-separated subset of deps,secrets,privileges")
    parser.add_argument("--json", type=Path, help="write a machine-readable report to this path")
    parser.add_argument("--osv-responses", type=Path,
                        help="replay recorded OSV answers from this JSON file instead of querying api.osv.dev")
    parser.add_argument("--exceptions", type=Path,
                        help="waiver records (default: deploy/security-exceptions.json when present)")
    args = parser.parse_args()

    checks = [name.strip() for name in args.checks.split(",") if name.strip()]
    unknown = [name for name in checks if name not in {"deps", "secrets", "privileges"}]
    if unknown or not checks:
        print(f"ERROR: unknown check(s) {unknown or '(none given)'}; use deps,secrets,privileges")
        return 1

    root = args.root.resolve()
    if not root.is_dir():
        print(f"ERROR: root not found: {root}")
        return 1

    problems: list = []
    findings: dict = {"deps": [], "secrets": [], "privileges": []}
    summaries: dict = {}
    waived: list = []

    exceptions = load_exceptions(root, args.exceptions, problems) if "deps" in checks else []
    if "deps" in checks:
        findings["deps"], waived, summaries["deps"] = check_deps(root, args.osv_responses, exceptions, problems)
    if "secrets" in checks:
        findings["secrets"], summaries["secrets"] = check_secrets(root, problems)
    if "privileges" in checks:
        findings["privileges"], summaries["privileges"] = check_privileges(root, problems)
    files = inventory(root, problems)

    blocking = [finding for group in findings.values() for finding in group if finding["blocking"]]
    advisories = [finding for finding in findings["deps"]
                  if not finding["blocking"] and not finding.get("waived")]
    passed = not blocking and not problems

    if passed:
        print("security scan passed")
    else:
        print(f"security scan FAILED: {len(blocking)} blocking finding(s), {len(problems)} problem(s)")
    for problem in problems:
        print(f"  problem: {problem}")
    for group, items in findings.items():
        for finding in items:
            if finding["blocking"]:
                location = f"{finding.get('path', finding.get('package', '?'))}:{finding.get('line', '')}".rstrip(":")
                print(f"BLOCKING [{group}] {finding['rule']} {location}: {finding['detail']}")
    for finding in advisories:
        print(f"advisory [deps] {finding['id']} {finding['package']}@{finding['version']} "
              f"({finding['severity']}): {finding['summary']}")
    for record in waived:
        print(f"waived  [deps] {record['id']} {record['package']} "
              f"(scope: {record['scope']}; confirmedBy: {record['confirmedBy']})")

    for name in ("deps", "secrets", "privileges"):
        if name in summaries:
            summary = summaries[name]
            rendered = ", ".join(f"{key}={value}" for key, value in summary.items()
                                 if key != "composeFiles")
            print(f"  {name}: {rendered}")
    for relative, digest in files.items():
        print(f"  sha256 {digest[:16]}  {relative}")

    if args.json:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        scanner = Path(__file__).resolve()
        try:
            scanner_relative = str(scanner.relative_to(root))
        except ValueError:
            scanner_relative = str(scanner)
        args.json.write_text(json.dumps({
            "status": "passed" if passed else "failed",
            "recordedAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "scanner": {"path": scanner_relative,
                        "sha256": hashlib.sha256(scanner.read_bytes()).hexdigest()},
            "root": str(root),
            "checks": checks,
            "problems": problems,
            "blocking": [f"{finding['rule']}: {finding.get('path', finding.get('package', '?'))}"
                         for finding in blocking],
            "findings": findings,
            "advisories": advisories,
            "waived": waived,
            "summaries": summaries,
            "files": files,
        }, indent=2, sort_keys=True) + "\n", encoding="utf-8")

    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
