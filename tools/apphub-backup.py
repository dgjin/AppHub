#!/usr/bin/env python3
"""P6-05 backup/restore manager for the apphub state (database + controlled directories).

The consistency point is the order itself; do not reorder:
  1. mysqldump --single-transaction         database snapshot point T0
  2. reference query (storage keys, job ids) T1 >= T0
  3. tar the state directories               T2 >= T1
Every file the T0 snapshot references already exists before T0, and the controlled
directories are append-only through the product (no overwrite, no delete), so the T2
archive contains every T0-referenced file. Files written between T0 and T2 appear in
the archive without being referenced yet - surplus, never a gap. The reverse order
would lose a file the dump references but that was written after it.

The reference manifest is checked T1 -> T2 per kind:
  secrets    secret_versions.storage_key   must match an archived file
  configs    config_versions.storage_key   must match an archived file
  artifacts  releases.storage_key          must match an archived file
  logs       execution_jobs.id             best effort: a job without output has no file
  scripts    script_versions.storage_key   registered reference, no file face (definitions
                                           live in the database columns themselves)
A referenced file missing from the archive fails create (exit 1) and is recorded in the
manifest; unreferenced archived files are counted, not treated as corruption.

Key separation: the cryptographic keys (APPHUB_SECRET_MASTER_KEY, APPHUB_LOG_CURSOR_KEY)
never belong inside a backup set. Losing the master key makes every stored secret version
unreadable and rollbacks that pin them fail closed, so the keys live in offline escrow
next to - not inside - the backups. create() refuses to complete when it finds
environment-file shapes, key markers, or the values passed via --forbid-value-env
anywhere in the set, and the manifest records that the scan ran.

Backup set layout (one timestamped directory; flat so the operations snapshot - which
walks the backup directory two levels deep - can stat the newest file):
  <backup-dir>/apphub-backup-<stamp>/
    <db>.sql.gz          full dump, gzip
    secrets.tar.gz       per-kind archives, present only when the source directory exists
    configs.tar.gz
    artifacts.tar.gz
    logs.tar.gz
    manifest.json        every file with bytes + sha256, the reference check, key scan

Subcommands:
  create   consistent backup set (dump + archives + manifest) into <dir>/apphub-backup-<stamp>/
  verify   re-hash a backup set against its manifest (mandatory before every restore)
  restore  extract archives into an empty state root and import the dump into an empty database
  prune    retention: keep the newest set per day/week; dry-run unless --apply is given

Passwords travel in the MYSQL_PWD environment variable, never in argv, the manifest or
the evidence. State directories and imports/ (operator input) are not part of a backup;
workspace/ is regenerable and excluded too.

Exit codes: 0 pass, 1 failure (failures never report success).
"""

import argparse
import gzip
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
from datetime import datetime, timezone
from pathlib import Path

KINDS = ("secrets", "configs", "artifacts", "logs")

STAMP_FORMAT = "%Y%m%dT%H%M%SZ"
STAMP_RE = re.compile(r"^\d{8}T\d{6}Z$")
SET_PREFIX = "apphub-backup-"

# The storage-key shapes the stores actually write; a key that does not match cannot
# address an archived file safely and is reported instead of being joined blindly.
KEY_PATTERNS = {
    "secrets": re.compile(r"^\d+/\d+/\d+\.enc$"),
    "configs": re.compile(r"^\d+/\d+/\d+\.json$"),
    "artifacts": re.compile(r"^\d+/\d+/[A-Za-z0-9][A-Za-z0-9._-]*/\d+\.bin$"),
    "scripts": re.compile(r"^scripts/\d+/\d+/\d+\.json$"),
}
TABLE_KIND = {
    "secret_versions": "secrets",
    "config_versions": "configs",
    "releases": "artifacts",
    "script_versions": "scripts",
}

# Byte markers that must never appear inside the protected state. The scan is
# presence-only and the findings record the marker name, never a value.
MARKER_BYTES = (
    b"APPHUB_SECRET_MASTER_KEY=",
    b"APPHUB_LOG_CURSOR_KEY=",
    b"PRIVATE KEY-----",
)
FORBIDDEN_NAME = re.compile(r"(^|/)[^/]*\.env$")

ARTIFACT_TMP = ".apphub-artifact-"

SCHEMA = 1


class BackupError(Exception):
    """A refusal or execution failure; the command exits non-zero and never writes passed."""

    def __init__(self, message, summary=None):
        super().__init__(message)
        self.summary = summary


def utc_stamp():
    return datetime.now(timezone.utc).strftime(STAMP_FORMAT)


def utc_now():
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def parse_mode(text):
    return int(text, 8)


def create_file(path, mode):
    """Pre-create with the target mode so the file is never briefly readable by the group."""
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, mode)
    os.close(descriptor)


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        for chunk in iter(lambda: stream.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def hash_and_scan(path, extra_markers=()):
    """One streaming pass: sha256, byte count and a marker-presence scan with carryover."""
    digest = hashlib.sha256()
    size = 0
    findings = []
    markers = [(marker, marker.decode(errors="replace")) for marker in MARKER_BYTES]
    markers += [(value, "forbidden value") for value in extra_markers]
    carry = b""
    window_size = max((len(marker) for marker, _ in markers), default=1) - 1
    with open(path, "rb") as stream:
        for chunk in iter(lambda: stream.read(1 << 20), b""):
            digest.update(chunk)
            size += len(chunk)
            window = carry + chunk
            for marker, label in markers:
                if marker in window and label not in findings:
                    findings.append(label)
            carry = window[-window_size:] if window_size > 0 else b""
    return digest.hexdigest(), size, findings


def check_markers_env(names):
    """Resolve --forbid-value-env names to bytes; an unset or blank value is unverifiable."""
    values = []
    for name in names:
        value = os.environ.get(name)
        if not value:
            raise BackupError(f"{name} is not set (or is blank); its absence cannot be verified. "
                              "Export the real value or drop --forbid-value-env.")
        values.append(value.encode())
    return values


def connection(args, via, password_env):
    kind, _, container = via.partition(":")
    if kind not in ("local", "docker") or (kind == "docker" and not re.fullmatch(r"[A-Za-z0-9_.-]+", container)):
        raise BackupError("--via must be 'local' or 'docker:<container-name>'")
    password = os.environ.get(password_env)
    if not password:
        raise BackupError(f"the database password environment variable {password_env} is not set")
    return {"kind": kind, "container": container, "user": args.db_user, "host": args.db_host,
            "port": args.db_port, "db": args.db_name, "password_env": password_env, "password": password}


def client_argv(conn, extra):
    argv = ["mysql", "-u", conn["user"]]
    if conn["kind"] == "local":
        argv += ["-h", conn["host"], "-P", str(conn["port"])]
    return argv + extra


def wrap_via(conn, argv, stdin=False):
    if conn["kind"] != "docker":
        return argv
    prefix = ["docker", "exec"]
    if stdin:
        prefix.append("-i")
    # '-e MYSQL_PWD' (no value) forwards the variable from this process's environment,
    # so the password never appears on any command line.
    return prefix + ["-e", "MYSQL_PWD", conn["container"]] + argv


def env_for(conn):
    env = dict(os.environ)
    env["MYSQL_PWD"] = conn["password"]
    return env


def run_capture(conn, argv, what):
    try:
        result = subprocess.run(wrap_via(conn, argv), env=env_for(conn),
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    except FileNotFoundError as missing:
        raise BackupError(f"cannot run {what}: {missing.filename} is not on PATH")
    if result.returncode != 0:
        raise BackupError(f"{what} exited {result.returncode}: "
                          f"{result.stderr.decode(errors='replace').strip()[:300]}")
    return result.stdout.decode()


def stream_dump(conn, dest, file_mode, extra_markers, what):
    """Stream mysqldump stdout through gzip into dest while scanning for markers."""
    create_file(dest, file_mode)
    argv = ["mysqldump", "-u", conn["user"]]
    if conn["kind"] == "local":
        argv += ["-h", conn["host"], "-P", str(conn["port"])]
    argv += ["--single-transaction", "--hex-blob", "--no-tablespaces", "--set-gtid-purged=OFF",
             "--databases", conn["db"]]
    argv = wrap_via(conn, argv)
    markers = [(b"APPHUB_SECRET_MASTER_KEY=", "APPHUB_SECRET_MASTER_KEY="),
               (b"APPHUB_LOG_CURSOR_KEY=", "APPHUB_LOG_CURSOR_KEY=")]
    markers += [(value, "forbidden value") for value in extra_markers]
    window_size = max(len(marker) for marker, _ in markers) - 1
    findings = []
    carry = b""
    try:
        with gzip.open(dest, "wb") as sink:
            process = subprocess.Popen(argv, env=env_for(conn), stdout=subprocess.PIPE,
                                       stderr=subprocess.PIPE)
            while True:
                chunk = process.stdout.read(1 << 20)
                if not chunk:
                    break
                window = carry + chunk
                for marker, label in markers:
                    if marker in window and label not in findings:
                        findings.append(label)
                carry = window[-window_size:]
                sink.write(chunk)
            stderr = process.stderr.read().decode(errors="replace").strip()
            process.wait()
    except FileNotFoundError as missing:
        raise BackupError(f"cannot run mysqldump: {missing.filename} is not on PATH")
    return process.returncode, stderr, findings


def reference_queries():
    refs = ("SELECT 'secret_versions', storage_key FROM secret_versions\n"
            "UNION ALL SELECT 'config_versions', storage_key FROM config_versions\n"
            "UNION ALL SELECT 'releases', storage_key FROM releases\n"
            "UNION ALL SELECT 'script_versions', storage_key FROM script_versions;\n")
    jobs = "SELECT id FROM execution_jobs ORDER BY id;\n"
    return refs, jobs


def parse_references(tsv):
    references = {}
    for line in tsv.splitlines():
        if not line.strip():
            continue
        table, _, key = line.partition("\t")
        kind = TABLE_KIND.get(table)
        if kind is None:
            raise BackupError(f"reference query returned an unknown table name: {table!r}")
        references.setdefault(kind, []).append(key)
    return references


def archive_tree(kind, source, dest, file_mode, extra_markers):
    """Archive one state directory in sorted order; refuse anything but regular files."""
    members = []
    findings = []
    create_file(dest, file_mode)
    with tarfile.open(dest, "w:gz") as tar:
        for file in sorted(path for path in source.rglob("*") if path.is_file() or path.is_symlink()):
            relative = file.relative_to(source).as_posix()
            if file.is_symlink() or not file.is_file():
                raise BackupError(f"{kind}: refusing to archive non-regular file {relative}")
            if FORBIDDEN_NAME.search(relative):
                findings.append(f"environment-file shape: {kind}/{relative}")
            digest, size, scan = hash_and_scan(file, extra_markers)
            findings.extend(f"{kind}/{relative}: {label}" for label in scan)
            members.append({"path": relative, "bytes": size, "sha256": digest})
            tar.add(file, arcname=relative, recursive=False)
    return members, findings


def evaluate_references(references, archived, jobs):
    """Compare the T1 reference set against the T2 archive membership, per kind."""
    report = {}
    for kind in ("secrets", "configs", "artifacts"):
        keys = references.get(kind, [])
        present = archived.get(kind, set())
        invalid = [key for key in keys if not KEY_PATTERNS[kind].fullmatch(key)]
        valid = [key for key in keys if KEY_PATTERNS[kind].fullmatch(key)]
        missing = [key for key in valid if key not in present]
        matched = [key for key in valid if key in present]
        orphans = sorted(present - set(valid))
        report[kind] = {"referenced": len(keys), "matched": len(matched),
                        "missing": missing, "invalid": invalid,
                        "orphanFiles": len(orphans), "orphanSample": orphans[:20]}
        if kind == "artifacts":
            residue = [name for name in orphans if ARTIFACT_TMP in name]
            report[kind]["tmpResidue"] = len(residue)
            report[kind]["orphanFiles"] = len(orphans) - len(residue)
            report[kind]["orphanSample"] = [name for name in orphans if ARTIFACT_TMP not in name][:20]
    scripts = references.get("scripts", [])
    report["scripts"] = {"registered": len(scripts),
                         "invalid": [key for key in scripts if not KEY_PATTERNS["scripts"].fullmatch(key)],
                         "note": "definitions live in database columns; the storage key has no file face"}
    job_ids = [str(job) for job in jobs]
    log_files = archived.get("logs", set())
    with_file = [job for job in job_ids if f"{job}.log" in log_files]
    report["logs"] = {"jobs": len(job_ids), "jobsWithFile": len(with_file),
                      "jobsWithoutFile": len(job_ids) - len(with_file),
                      "orphanFiles": len(log_files - {f"{job}.log" for job in job_ids})}
    return report


def failures_of(report):
    problems = []
    for kind in ("secrets", "configs", "artifacts"):
        entry = report[kind]
        if entry["missing"]:
            problems.append(f"{kind}: {len(entry['missing'])} referenced file(s) missing from the archive")
        if entry["invalid"]:
            problems.append(f"{kind}: {len(entry['invalid'])} storage key(s) do not match the store shape")
    if report["scripts"]["invalid"]:
        problems.append(f"scripts: {len(report['scripts']['invalid'])} registered key(s) do not match the store shape")
    return problems


def write_manifest(path, manifest, file_mode):
    temporary = path.with_suffix(".tmp")
    with open(temporary, "w", encoding="utf-8") as out:
        json.dump(manifest, out, ensure_ascii=False, indent=2, sort_keys=False)
        out.write("\n")
    os.chmod(temporary, file_mode)
    os.replace(temporary, path)


def load_manifest(backup):
    root = Path(backup)
    manifest_path = root / "manifest.json"
    if not manifest_path.is_file():
        raise BackupError(f"no manifest.json under {root}; not a backup set produced by this tool")
    try:
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    except ValueError as broken:
        raise BackupError(f"manifest.json is not valid JSON: {broken}")
    if manifest.get("schema") != SCHEMA:
        raise BackupError(f"unsupported manifest schema {manifest.get('schema')!r}")
    return manifest


def set_files(manifest):
    """Every top-level file of the set with its recorded digest, under one shape."""
    dump = manifest["database"]
    files = [(dump["dumpFile"], {"bytes": dump["bytes"], "sha256": dump["sha256"]})]
    for entry in manifest["directories"].values():
        if "absent" not in entry:
            files.append((entry["archive"], {"bytes": entry["archiveBytes"],
                                             "sha256": entry["archiveSha256"]}))
    return files


def verify_set(backup, manifest):
    errors = []
    root = Path(backup)
    for name, entry in set_files(manifest):
        path = root / name
        if not path.is_file():
            errors.append(f"{name}: missing")
            continue
        if path.stat().st_size != entry["bytes"]:
            errors.append(f"{name}: size {path.stat().st_size} != recorded {entry['bytes']}")
            continue
        digest = sha256_file(path)
        if digest != entry["sha256"]:
            errors.append(f"{name}: sha256 {digest[:16]}... != recorded {entry['sha256'][:16]}...")
    for kind, entry in manifest["directories"].items():
        if "absent" in entry:
            continue
        path = root / entry["archive"]
        if not path.is_file():
            continue
        try:
            with tarfile.open(path, "r:gz") as tar:
                names = sorted(member.name for member in tar.getmembers() if member.isfile())
        except tarfile.TarError as broken:
            errors.append(f"{entry['archive']}: unreadable ({broken})")
            continue
        expected = sorted(member["path"] for member in entry["files"])
        if names != expected:
            errors.append(f"{entry['archive']}: members {len(names)} != manifest files {len(expected)}")
    return errors


def extract_archive(archive, kind, files, target_root, file_mode):
    """Extract with per-member digest verification; mismatching bytes never land on disk."""
    by_path = {member["path"]: member for member in files}
    extracted = 0
    with tarfile.open(archive, "r:gz") as tar:
        for member in tar.getmembers():
            if not member.isfile():
                raise BackupError(f"{archive.name}: unexpected non-file member {member.name}")
            if member.name not in by_path:
                raise BackupError(f"{archive.name}: member {member.name} is not in the manifest; refusing")
            expected = by_path[member.name]
            destination = (target_root / kind / member.name).resolve()
            if not str(destination).startswith(str((target_root / kind).resolve()) + os.sep):
                raise BackupError(f"{archive.name}: member {member.name} leaves the target directory")
            destination.parent.mkdir(parents=True, exist_ok=True)
            partial = destination.with_name(destination.name + ".partial")
            digest = hashlib.sha256()
            size = 0
            source = tar.extractfile(member)
            with open(partial, "wb") as out:
                for chunk in iter(lambda: source.read(1 << 20), b""):
                    digest.update(chunk)
                    size += len(chunk)
                    out.write(chunk)
            if size != expected["bytes"] or digest.hexdigest() != expected["sha256"]:
                partial.unlink(missing_ok=True)
                raise BackupError(f"{archive.name}: member {member.name} does not match the manifest digest")
            os.chmod(partial, file_mode)
            os.replace(partial, destination)
            extracted += 1
    return extracted


def cmd_create(args):
    if args.stamp is not None and not STAMP_RE.fullmatch(args.stamp):
        raise BackupError("--stamp must look like 20260916T093000Z")
    stamp = args.stamp or utc_stamp()
    dir_mode = parse_mode(args.dir_mode)
    file_mode = parse_mode(args.file_mode)
    extra_markers = check_markers_env(args.forbid_value_env)
    conn = connection(args, args.dump_via, args.db_password_env)

    backup_dir = Path(args.backup_dir)
    set_dir = backup_dir / f"{SET_PREFIX}{stamp}"
    if set_dir.exists():
        raise BackupError(f"{set_dir} already exists; refusing to overwrite a backup set")
    backup_dir.mkdir(parents=True, exist_ok=True)
    set_dir.mkdir(mode=dir_mode)
    os.chmod(set_dir, dir_mode)
    try:
        return fill_set(args, conn, set_dir, stamp, dir_mode, file_mode, extra_markers)
    except BackupError:
        # A partial set without a manifest must not linger: the operations snapshot counts
        # any file in the backup directory as "a backup present".
        shutil.rmtree(set_dir, ignore_errors=True)
        raise


def fill_set(args, conn, set_dir, stamp, dir_mode, file_mode, extra_markers):
    dump_name = f"{conn['db']}.sql.gz"
    dump_started = utc_now()
    dump_code, dump_stderr, dump_findings = stream_dump(conn, set_dir / dump_name, file_mode,
                                                        extra_markers, "dump")
    dump_finished = utc_now()
    if dump_code != 0:
        raise BackupError(f"mysqldump exited {dump_code}: {dump_stderr[:300]}")

    refs_sql, jobs_sql = reference_queries()
    references = parse_references(run_capture(conn, client_argv(conn, ["--batch", "--skip-column-names",
                                                                       "-e", refs_sql, conn["db"]]),
                                             "the reference query"))
    jobs_text = run_capture(conn, client_argv(conn, ["--batch", "--skip-column-names",
                                                     "-e", jobs_sql, conn["db"]]),
                            "the job-id query")
    jobs = [line for line in jobs_text.splitlines() if line.strip()]
    reference_queried = utc_now()

    directories = {}
    archived = {}
    findings = list(dump_findings)
    sources = {"secrets": args.secrets_dir, "configs": args.configs_dir,
               "artifacts": args.artifacts_dir, "logs": args.logs_dir}
    for kind in KINDS:
        source_text = sources[kind]
        if not source_text:
            directories[kind] = {"absent": True, "reason": "no directory configured"}
            archived[kind] = set()
            continue
        source = Path(source_text)
        if not source.is_dir():
            directories[kind] = {"absent": True, "reason": "configured directory does not exist",
                                 "source": str(source)}
            archived[kind] = set()
            continue
        archive_name = f"{kind}.tar.gz"
        members, scan = archive_tree(kind, source, set_dir / archive_name, file_mode, extra_markers)
        findings.extend(scan)
        archived[kind] = {member["path"] for member in members}
        directories[kind] = {
            "source": str(source), "archive": archive_name,
            "archiveBytes": (set_dir / archive_name).stat().st_size,
            "archiveSha256": sha256_file(set_dir / archive_name),
            "fileCount": len(members), "files": members,
        }
    archive_finished = utc_now()

    references_report = evaluate_references(references, archived, jobs)
    problems = failures_of(references_report)
    if findings:
        problems.append(f"key-separation scan found {len(findings)} marker(s) inside the protected state")

    dump_entry = {
        "name": conn["db"], "dumpFile": dump_name, "dumpVia": args.dump_via,
        "dumpExitCode": dump_code,
        "bytes": (set_dir / dump_name).stat().st_size, "sha256": sha256_file(set_dir / dump_name),
    }
    manifest = {
        "tool": "apphub-backup.py", "schema": SCHEMA, "stamp": stamp, "createdAtUtc": utc_now(),
        "database": dump_entry,
        "consistencyPoint": {
            "order": ["mysqldump --single-transaction", "reference query", "archive directories"],
            "dumpStartedUtc": dump_started, "dumpFinishedUtc": dump_finished,
            "referenceQueriedUtc": reference_queried, "archiveFinishedUtc": archive_finished,
            "rationale": ("append-only directories: every file the dump snapshot references exists before "
                          "the dump, so the later archive contains it; files written between dump and "
                          "archive are surplus, not gaps"),
        },
        "directories": directories,
        "references": references_report,
        "keySeparation": {
            "scanned": True,
            "markers": [marker.decode() for marker in MARKER_BYTES],
            "forbiddenValueEnvs": list(args.forbid_value_env),
            "findings": findings,
            "absent": not findings,
        },
        "permissions": {"directoryMode": f"{dir_mode:o}", "fileMode": f"{file_mode:o}"},
        "notes": [
            "workspace/ is regenerable and imports/ is operator input; neither is part of a backup set",
            "job logs are best effort: a job without output has no file",
        ],
        "status": "passed" if not problems else "failed",
        "problems": problems,
    }
    write_manifest(set_dir / "manifest.json", manifest, file_mode)

    summary = {
        "command": "create", "stamp": stamp, "setDirectory": str(set_dir), "status": manifest["status"],
        "dumpBytes": dump_entry["bytes"], "dumpSha256": dump_entry["sha256"],
        "archives": {kind: entry.get("archiveBytes") for kind, entry in directories.items()
                     if "absent" not in entry},
        "fileCounts": {kind: entry.get("fileCount") for kind, entry in directories.items()
                       if "absent" not in entry},
        "absentDirectories": [kind for kind, entry in directories.items() if "absent" in entry],
        "references": {kind: {key: value for key, value in entry.items() if key not in ("missing",)}
                       for kind, entry in references_report.items()},
        "missing": {kind: references_report[kind]["missing"] for kind in ("secrets", "configs", "artifacts")
                    if references_report[kind]["missing"]},
        "keySeparation": {"scanned": True, "findings": findings, "absent": not findings},
        "problems": problems,
    }
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0 if manifest["status"] == "passed" else 1


def cmd_verify(args):
    manifest = load_manifest(args.backup)
    errors = verify_set(args.backup, manifest)
    summary = {"command": "verify", "backup": str(args.backup),
               "status": "passed" if not errors else "failed", "errors": errors}
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0 if not errors else 1


def cmd_restore(args):
    manifest = load_manifest(args.backup)
    errors = verify_set(args.backup, manifest)
    if errors:
        raise BackupError(f"refusing to restore unverified bytes: {errors[0]}",
                          summary={"command": "restore", "status": "failed", "errors": errors})
    root = Path(args.backup)
    file_mode = parse_mode(manifest.get("permissions", {}).get("fileMode", "600"))
    summary = {"command": "restore", "backup": str(root), "status": "passed",
               "files": {}, "database": {"imported": False}}

    if not args.files_only:
        conn = connection(args, args.restore_via, args.db_password_env)
        probe = ("SELECT COUNT(*) FROM information_schema.tables "
                 f"WHERE table_schema = '{conn['db']}';")
        existing = run_capture(conn, client_argv(conn, ["--batch", "--skip-column-names", "-e", probe]),
                               "the empty-database probe").strip()
        if existing not in ("0", ""):
            raise BackupError(f"database {conn['db']} already holds {existing} table(s); restore requires "
                              "an empty isolated instance", summary={**summary, "status": "failed"})

    if not args.database_only:
        if not args.into:
            raise BackupError("--into is required unless --database-only is given")
        target = Path(args.into)
        if target.exists() and any(target.iterdir()):
            raise BackupError(f"{target} exists and is not empty; refusing to restore over existing state")
        target.mkdir(parents=True, exist_ok=True)
        os.chmod(target, 0o750)
        for kind, entry in manifest["directories"].items():
            if "absent" in entry:
                summary["files"][kind] = {"restored": 0, "absent": True}
                continue
            restored = extract_archive(root / entry["archive"], kind, entry["files"], target, file_mode)
            summary["files"][kind] = {"restored": restored}

    if not args.files_only:
        import_argv = wrap_via(conn, ["mysql", "-u", conn["user"]], stdin=True)
        # gzip.GzipFile.fileno() is the *compressed* file's descriptor, and subprocess prefers a
        # raw descriptor over read(): piping the decompressed stream explicitly is the only way
        # the client ever sees SQL text instead of gzip bytes.
        try:
            process = subprocess.Popen(import_argv, env=env_for(conn), stdin=subprocess.PIPE,
                                       stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        except FileNotFoundError as missing:
            raise BackupError(f"cannot run mysql: {missing.filename} is not on PATH")
        try:
            with gzip.open(root / manifest["database"]["dumpFile"], "rb") as dump:
                shutil.copyfileobj(dump, process.stdin, 1 << 20)
        except BrokenPipeError:
            # The client refused the input and closed early; its stderr below carries the reason.
            pass
        # communicate() flushes and closes the pipe itself (both no-ops after an early exit).
        _, stderr = process.communicate()
        if process.returncode != 0:
            raise BackupError(f"the dump import exited {process.returncode}: "
                              f"{stderr.decode(errors='replace').strip()[:300]}",
                              summary={**summary, "status": "failed"})
        summary["database"] = {"imported": True, "exitCode": process.returncode}
    summary["note"] = ("restore never writes encryption keys; provision the escrowed "
                       "api.secrets.env separately before starting the API")
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0


def stamp_of(name):
    if not name.startswith(SET_PREFIX):
        return None
    text = name[len(SET_PREFIX):]
    if not STAMP_RE.fullmatch(text):
        return None
    try:
        return datetime.strptime(text, STAMP_FORMAT).replace(tzinfo=timezone.utc)
    except ValueError:
        return None


def prune_plan(stamps_desc, keep_daily, keep_weekly):
    """Keep the newest set of each of the N newest days and M newest ISO weeks."""
    by_day = {}
    by_week = {}
    for stamp in stamps_desc:
        by_day.setdefault(stamp.date(), []).append(stamp)
        by_week.setdefault(stamp.isocalendar()[:2], []).append(stamp)
    keep = set()
    for day in list(by_day)[:keep_daily]:
        keep.add(by_day[day][0])
    for week in list(by_week)[:keep_weekly]:
        keep.add(by_week[week][0])
    return [stamp for stamp in stamps_desc if stamp in keep], \
        [stamp for stamp in stamps_desc if stamp not in keep]


def cmd_prune(args):
    if args.keep_daily < 1 and args.keep_weekly < 1:
        raise BackupError("keep-daily and keep-weekly are both below 1; refusing to delete every backup")
    backup_dir = Path(args.backup_dir)
    if not backup_dir.is_dir():
        raise BackupError(f"{backup_dir} is not a directory")
    recognized = []
    untouched = []
    for child in sorted(backup_dir.iterdir()):
        stamp = stamp_of(child.name)
        if stamp is not None and child.is_dir():
            recognized.append((stamp, child))
        else:
            untouched.append(child.name)
    newest_first = [stamp for stamp, _ in sorted(recognized, key=lambda pair: pair[0], reverse=True)]
    keep, drop = prune_plan(newest_first, args.keep_daily, args.keep_weekly)
    drop_names = [f"{SET_PREFIX}{stamp.strftime(STAMP_FORMAT)}" for stamp in drop]
    if args.apply:
        for name in drop_names:
            shutil.rmtree(backup_dir / name)
    summary = {
        "command": "prune", "backupDir": str(backup_dir), "applied": bool(args.apply),
        "keep": [f"{SET_PREFIX}{stamp.strftime(STAMP_FORMAT)}" for stamp in keep],
        "delete": drop_names, "untouched": untouched,
        "status": "passed",
    }
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0


def build_parser():
    parser = argparse.ArgumentParser(prog="apphub-backup.py", description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest="command", required=True)

    create = sub.add_parser("create", help="write a consistent backup set")
    create.add_argument("--backup-dir", required=True)
    create.add_argument("--stamp", default=None, help="UTC stamp 20260916T093000Z (default: now)")
    create.add_argument("--dump-via", default="local", help="local or docker:<container>")
    create.add_argument("--db-name", default="apphub")
    create.add_argument("--db-host", default="127.0.0.1")
    create.add_argument("--db-port", type=int, default=3306)
    create.add_argument("--db-user", default="root")
    create.add_argument("--db-password-env", default="MYSQL_PWD")
    create.add_argument("--secrets-dir", default=None)
    create.add_argument("--configs-dir", default=None)
    create.add_argument("--artifacts-dir", default=None)
    create.add_argument("--logs-dir", default=None)
    create.add_argument("--forbid-value-env", action="append", default=[],
                        help="environment variable whose value must not appear in the set (repeatable)")
    create.add_argument("--dir-mode", default="750")
    create.add_argument("--file-mode", default="600")
    create.set_defaults(handler=cmd_create)

    verify = sub.add_parser("verify", help="re-hash a backup set against its manifest")
    verify.add_argument("--backup", required=True)
    verify.set_defaults(handler=cmd_verify)

    restore = sub.add_parser("restore", help="restore files into an empty root and import the dump")
    restore.add_argument("--backup", required=True)
    restore.add_argument("--into", default=None, help="empty state root to extract the file archives into")
    restore.add_argument("--files-only", action="store_true")
    restore.add_argument("--database-only", action="store_true")
    restore.add_argument("--restore-via", default="local", help="local or docker:<container>")
    restore.add_argument("--db-name", default="apphub")
    restore.add_argument("--db-host", default="127.0.0.1")
    restore.add_argument("--db-port", type=int, default=3306)
    restore.add_argument("--db-user", default="root")
    restore.add_argument("--db-password-env", default="MYSQL_PWD")
    restore.set_defaults(handler=cmd_restore)

    prune = sub.add_parser("prune", help="retention: newest set per day/week, dry-run by default")
    prune.add_argument("--backup-dir", required=True)
    prune.add_argument("--keep-daily", type=int, default=7)
    prune.add_argument("--keep-weekly", type=int, default=4)
    prune.add_argument("--apply", action="store_true", help="actually delete; without it nothing changes")
    prune.set_defaults(handler=cmd_prune)
    return parser


def main(argv=None):
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        return args.handler(args)
    except BackupError as refusal:
        if getattr(refusal, "summary", None):
            print(json.dumps(refusal.summary, ensure_ascii=False, indent=2))
        print(f"apphub-backup: {refusal}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
