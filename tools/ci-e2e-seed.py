#!/usr/bin/env python3
"""P6-02 E2E fixtures: real API writes plus the two project rows the contract
cannot create (projects arrive from imports/scans; the scan executor is out of
scope). The SQL insert mirrors MemberAndAuditHttpIntegrationTest.prepareProject
and .local/apphub-p502-seed.py exactly - same columns, same fixture shape.

Everything else - root registration, tags, the second account, membership,
scripts, config version, deployment target, portal, favorite - is written
through the real /api/v1 API on the isolated stack. Idempotent: re-running on a
seeded database only reports what already exists. Credentials are never
printed; they come from the stack driver (and stay in .local/ci-e2e/creds.env).
"""

import json
import os
import subprocess
import urllib.error
import urllib.parse
import urllib.request
from http.cookiejar import CookieJar
from pathlib import Path

ORIGIN = os.environ["APPHUB_CI_API_ORIGIN"]
CONTAINER = os.environ["APPHUB_CI_MYSQL_CONTAINER"]
DB_NAME = os.environ["APPHUB_CI_DB_NAME"]
WORKSPACE = Path(os.environ["APPHUB_CI_WORKSPACE"])
ADMIN_PASSWORD = os.environ["APPHUB_BOOTSTRAP_ADMIN_PASSWORD"]
VIEWER_PASSWORD = os.environ["E2E_VIEWER_PASSWORD"]
ROOT_PASSWORD = os.environ["MYSQL_ROOT_PASSWORD"]

jar = CookieJar()
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), urllib.request.HTTPCookieProcessor(jar))


def sql(statement):
    result = subprocess.run(
        ["docker", "exec", "-e", f"MYSQL_PWD={ROOT_PASSWORD}", CONTAINER,
         "mysql", "-uroot", "-D", DB_NAME, "--batch", "--skip-column-names",
         "--default-character-set=utf8mb4", "-e", statement],
        capture_output=True, text=True)
    if result.returncode != 0:
        raise SystemExit("SQL failed: " + result.stderr[:400])
    return result.stdout.strip()


def csrf_header():
    token = call("GET", "/api/v1/auth/csrf")[1]
    return {token["headerName"]: token["token"]}


def call(method, path, body=None, headers=None, expect=None):
    data = json.dumps(body).encode() if body is not None else None
    request_headers = {"Content-Type": "application/json"} if data else {}
    request_headers.update(headers or {})
    if method != "GET":
        request_headers.update(csrf_header())
    request = urllib.request.Request(ORIGIN + path, data=data, method=method, headers=request_headers)
    try:
        with opener.open(request) as response:
            status, content = response.status, response.read()
            etag = response.headers.get("ETag")
    except urllib.error.HTTPError as error:
        status, content, etag = error.code, error.read(), None
    if expect is not None and status != expect:
        raise SystemExit(f"{method} {path}: expected {expect}, got {status}: {content[:400]}")
    payload = json.loads(content) if content else None
    return status, payload, etag


def login(username, password):
    token = call("GET", "/api/v1/auth/csrf")[1]
    form = urllib.parse.urlencode({"username": username, "password": password}).encode()
    request = urllib.request.Request(
        ORIGIN + "/api/v1/auth/login", data=form, method="POST",
        headers={"Content-Type": "application/x-www-form-urlencoded",
                 token["headerName"]: token["token"]})
    try:
        with opener.open(request) as response:
            if response.status != 200:
                raise SystemExit(f"login {username}: {response.status}")
    except urllib.error.HTTPError as error:
        raise SystemExit(f"login {username}: {error.code}")


# 0) workspace files the UI can list (fixtures, not scans)
(WORKSPACE / "demo-portal").mkdir(parents=True, exist_ok=True)
(WORKSPACE / "demo-service").mkdir(parents=True, exist_ok=True)
(WORKSPACE / "demo-portal" / "README.md").write_text("# Demo Portal\n\nCI E2E fixture workspace.\n")
(WORKSPACE / "demo-portal" / "package.json").write_text('{"name":"demo-portal","private":true}\n')
(WORKSPACE / "demo-service" / "app.py").write_text("print('demo-service fixture')\n")

login("admin", ADMIN_PASSWORD)
status, me, _ = call("GET", "/api/v1/auth/me", expect=200)
print(f"admin session: {me['username']} / {me['globalRole']}")

# 1) root through the real API (allowed bases point at the CI workspace)
status, roots, _ = call("GET", "/api/v1/roots?page=0&size=50", expect=200)
root = next((item for item in roots["items"] if item["canonicalPath"] == str(WORKSPACE)), None)
if root is None:
    status, root, _ = call("POST", "/api/v1/roots", {"name": "CI E2E 工作区", "path": str(WORKSPACE)}, expect=201)
print(f"root #{root['id']} -> {root['canonicalPath']}")

# 2) project rows (fixture shape identical to the API integration tests)
for name, relative, ecosystem, framework, description in (
    ("Demo Portal", "demo-portal", "NODE", "Vite", "CI E2E 夹具（NODE 门户示例）"),
    ("Demo Service", "demo-service", "PYTHON", "Flask", "CI E2E 夹具（无 README）"),
):
    sql("INSERT INTO projects (root_id, name, relative_path, path_hash, ecosystem, framework, description, scan_status) "
        f"SELECT {root['id']}, '{name}', '{relative}', SHA2('{relative}', 256), '{ecosystem}', '{framework}', "
        f"'{description}', 'SUCCEEDED' WHERE NOT EXISTS "
        f"(SELECT 1 FROM projects WHERE root_id = {root['id']} AND path_hash = SHA2('{relative}', 256))")

status, projects, _ = call("GET", "/api/v1/projects?size=50&sort=name&direction=asc", expect=200)
by_name = {project["name"]: project for project in projects["items"]}
if not {"Demo Portal", "Demo Service"} <= set(by_name):
    raise SystemExit(f"seeded projects are not visible: {sorted(by_name)}")
portal = by_name["Demo Portal"]
print(f"projects visible: {projects['total']} -> {sorted(by_name)}")

# 3) tags with If-Match
status, _, project_etag = call("GET", f"/api/v1/projects/{portal['id']}", expect=200)
call("PUT", f"/api/v1/projects/{portal['id']}/tags", {"tags": ["e2e", "门户"]},
     {"If-Match": project_etag}, expect=200)
print("tags written: e2e, 门户")

# 4) viewer account and membership (admin API only)
status, users, _ = call("GET", "/api/v1/admin/users?size=100", expect=200)
viewer = next((user for user in users["items"] if user["username"] == "e2e-viewer"), None)
if viewer is None:
    call("POST", "/api/v1/admin/users",
         {"username": "e2e-viewer", "password": VIEWER_PASSWORD,
          "displayName": "E2E Viewer", "globalRole": "USER"}, expect=201)
    status, users, _ = call("GET", "/api/v1/admin/users?size=100", expect=200)
    viewer = next(user for user in users["items"] if user["username"] == "e2e-viewer")
    print(f"viewer created: #{viewer['id']}")
else:
    print(f"viewer exists: #{viewer['id']}")

status, _, project_etag = call("GET", f"/api/v1/projects/{portal['id']}", expect=200)
status, members, _ = call("GET", f"/api/v1/projects/{portal['id']}/members", expect=200)
if not any(member["userId"] == viewer["id"] for member in members["items"]):
    call("PUT", f"/api/v1/projects/{portal['id']}/members",
         {"userId": viewer["id"], "projectRole": "OPERATOR", "capabilities": ["SECRET_USE"]},
         {"If-Match": project_etag}, expect=200)
    print(f"viewer #{viewer['id']} added as OPERATOR")
else:
    print("viewer already a member")

# 5) favorite + portal metadata (upsert: a missing row uses If-Match "0" / body version 0)
call("PUT", f"/api/v1/projects/{portal['id']}/favorite", {"favorite": True}, expect=200)
status, portal_view, portal_etag = call("GET", f"/api/v1/projects/{portal['id']}/portal")
if status == 404:
    portal_etag, portal_view = '"0"', {"version": 0}
elif status != 200:
    raise SystemExit(f"GET portal -> {status}")
call("PUT", f"/api/v1/projects/{portal['id']}/portal", {
    "title": "Demo Portal 门户",
    "description": "CI E2E：门户信息由服务端持久化。",
    "category": "web",
    "iconType": "WEB",
    "externalUrl": None,
    "docUrl": None,
    "published": True,
    "badge": None,
    "version": portal_view["version"],
}, {"If-Match": portal_etag}, expect=200)
print("portal metadata saved (published)")

# 6) a config version at the canonical path, so the deploy form has a selectable version
status, configs, _ = call("GET", f"/api/v1/projects/{portal['id']}/config-versions"
                                 "?relativePath=.env&page=0&size=100")
if status == 200 and configs["items"]:
    print(f"config versions at .env already present: {len(configs['items'])}")
else:
    call("POST", f"/api/v1/projects/{portal['id']}/config-versions", {
        "relativePath": ".env",
        "baseVersion": 0,
        "fields": {"APP_PORT": {"op": "set", "value": 8080}},
        "secrets": {},
    }, expect=201)
    print("config version created at .env")

# 7) a DEPLOY build script and a DEPLOY start script (the terminal drawer lists them)
status, scripts, _ = call("GET", f"/api/v1/projects/{portal['id']}/scripts?page=0&size=100", expect=200)
scripts_by_name = {script["name"]: script for script in scripts["items"]}


def ensure_script(name, display, kind):
    existing = scripts_by_name.get(name)
    if existing is not None:
        print(f"script {name} already present: #{existing['id']}")
        return existing["currentVersionId"]
    status, created, _ = call("POST", f"/api/v1/projects/{portal['id']}/scripts", {
        "name": name,
        "displayName": display,
        "definition": {
            "executable": "node",
            "argsTemplate": [],
            "parameterSchema": {"type": "object", "properties": {}, "required": [],
                                "additionalProperties": False},
            "cwdRelativePath": ".",
            "kind": kind,
            "sensitiveCategory": "DEPLOY",
            "timeoutSeconds": 60,
        },
    }, expect=201)
    print(f"script {name} created: #{created['id']}")
    return created["currentVersionId"]


build_version = ensure_script("deploy-build", "构建 demo-portal（CI E2E 夹具）", "COMMAND")
start_version = ensure_script("deploy-start", "启动 demo-portal（CI E2E 夹具）", "SERVICE")

# 8) deployment target registry pinning those versions
status, _, project_etag = call("GET", f"/api/v1/projects/{portal['id']}", expect=200)
status, targets, _ = call("GET", f"/api/v1/projects/{portal['id']}/targets", expect=200)
if not any(target["environment"] == "DEVELOPMENT" for target in targets["items"]):
    call("PUT", f"/api/v1/projects/{portal['id']}/targets", {
        "items": [{
            "environment": "DEVELOPMENT",
            "driver": "LOCAL_PROCESS",
            "buildScriptVersionId": build_version,
            "startScriptVersionId": start_version,
            "artifactPath": "dist",
            "port": 8090,
            "healthPath": "/health",
            "healthTimeoutSeconds": 30,
        }],
    }, {"If-Match": project_etag}, expect=200)
    print("target registry saved")
else:
    print("target already registered")

print("seed complete")
