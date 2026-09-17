#!/usr/bin/env python3
import argparse
from datetime import datetime, timezone
import hashlib
import http.cookiejar
from importlib.metadata import version
import json
import os
from pathlib import Path
import secrets
import sys
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

from jsonschema import Draft202012Validator, FormatChecker

ROOT = Path(__file__).resolve().parents[1]
CONTRACT = ROOT / "docs/contracts/openapi.yaml"


class ContractFailure(Exception):
    pass


def require(condition, code):
    if not condition:
        raise ContractFailure(code)


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, response, code, message, headers, new_url):
        raise ContractFailure("unexpected-redirect")


def resolve(document, value):
    while "$ref" in value:
        reference = value["$ref"]
        require(reference.startswith("#/"), "external-reference-forbidden")
        value = document
        for key in reference[2:].split("/"):
            value = value[key.replace("~1", "/").replace("~0", "~")]
    return value


def validate_response(document, path, method, status, headers, payload):
    responses = document["paths"][path][method.lower()]["responses"]
    require(str(status) in responses, "undeclared-response-status")
    response = resolve(document, responses[str(status)])
    if status == 204:
        require(not payload, "nonempty-no-content-response")
        return None
    media = headers.get("Content-Type", "").split(";", 1)[0].lower()
    require(media in response.get("content", {}), "undeclared-response-media-type")
    value = json.loads(payload)
    schema = {**response["content"][media]["schema"], "components": document["components"]}
    validator = Draft202012Validator(schema, format_checker=FormatChecker())
    require(next(validator.iter_errors(value), None) is None, "response-schema-mismatch")
    for name, raw in response.get("headers", {}).items():
        if name in headers:
            header = resolve(document, raw)
            schema = {**header["schema"], "components": document["components"]}
            validator = Draft202012Validator(schema, format_checker=FormatChecker())
            require(next(validator.iter_errors(headers[name]), None) is None, "response-header-schema-mismatch")
    return value


def main():
    parser = argparse.ArgumentParser(description="Validate actual isolated-development API responses against static OpenAPI; never retain payloads or credentials.")
    parser.add_argument("--port", type=int, choices=[8081, 8082], default=8081)
    parser.add_argument("--output", type=Path, default=ROOT / "docs/evidence/P1/contract-tests.xml")
    args = parser.parse_args()
    require(args.output.parent.is_dir() and not args.output.is_symlink(), "invalid-evidence-path")
    document = json.loads(CONTRACT.read_text())
    for schema in document["components"]["schemas"].values():
        Draft202012Validator.check_schema(schema)
    credentials = {"username": os.environ.get("APPHUB_BOOTSTRAP_ADMIN_USERNAME", "admin"),
                   "password": os.environ.get("APPHUB_BOOTSTRAP_ADMIN_PASSWORD")}
    require(bool(credentials["password"]), "bootstrap-password-required")
    base = f"http://127.0.0.1:{args.port}"
    cookies = http.cookiejar.CookieJar()
    client = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect(),
                                        urllib.request.HTTPCookieProcessor(cookies))
    report = {"recordedAt": datetime.now(timezone.utc).isoformat(), "status": "not-passed",
              "surface": "packaged-api-static-openapi-contract", "baseUrl": base,
              "contractSha256": hashlib.sha256(CONTRACT.read_bytes()).hexdigest(),
              "validator": {"name": "jsonschema", "version": version("jsonschema"), "draft": "2020-12"},
              "steps": [], "failures": [], "coveredOperations": [], "cleanup": {},
              "limitations": "P1 seven operations only; future stages are not runtime-tested. Fault-injected 503 semantics are tested by SecurityHttpIntegrationTest. Synthetic account is disabled, not deleted, to preserve audit references.",
              "redaction": "No request/response payloads, cookies, tokens, passwords, environment dumps or exception messages retained."}
    covered = set()
    created = None
    creation_attempted = False
    token = None
    test_name = "p1_contract_" + secrets.token_hex(8)
    test_password = secrets.token_urlsafe(32)

    def request(name, method, route, expected, data=None, headers=None, contract_path=None):
        path = contract_path or route.split("?", 1)[0]
        step = {"name": name, "method": method, "path": path, "expectedStatus": expected,
                "actualStatus": None, "schemaValidated": False}
        report["steps"].append(step)
        req = urllib.request.Request(base + "/api/v1" + route, data=data, headers=headers or {}, method=method)
        try:
            response = client.open(req, timeout=15)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            payload = response.read(1_000_001)
            step["actualStatus"] = response.status
            require(len(payload) <= 1_000_000, "response-too-large")
            require(response.status == expected, "unexpected-http-status")
            require(bool(response.headers.get("X-Trace-Id")), "trace-id-missing")
            value = validate_response(document, path, method, response.status, response.headers, payload)
            step["schemaValidated"] = True
            covered.add(method + " " + path)
            return value, response.headers

    def csrf():
        value, _ = request("csrf-bootstrap", "GET", "/auth/csrf", 200)
        return {value["headerName"]: value["token"]}

    def json_request(name, method, route, expected, value, extra=None, path=None):
        headers = {"Content-Type": "application/json", **(token or {}), **(extra or {})}
        return request(name, method, route, expected, json.dumps(value).encode(), headers, path)

    try:
        request("anonymous-identity-denied", "GET", "/auth/me", 401)
        request("missing-csrf-denied", "POST", "/auth/login", 403,
                b"username=ignored&password=ignored", {"Content-Type": "application/x-www-form-urlencoded"})
        token = csrf()
        request("form-login", "POST", "/auth/login", 200, urllib.parse.urlencode(credentials).encode(),
                {"Content-Type": "application/x-www-form-urlencoded", **token})
        token = csrf()
        request("current-user", "GET", "/auth/me", 200)
        request("account-page", "GET", "/admin/users", 200)
        request("invalid-pagination", "GET", "/admin/users?page=-1", 400)
        generated_request = urllib.request.Request(base + "/v3/api-docs")
        with client.open(generated_request, timeout=15) as response:
            generated = json.loads(response.read(1_000_000))
        static_routes = {(path, method) for path, item in document["paths"].items()
                         for method, operation in item.items() if isinstance(operation, dict)
                         and operation.get("x-implementation-stage") == "P1"}
        generated_routes = {(path.removeprefix("/api/v1"), method)
                            for path, item in generated["paths"].items() if path.startswith("/api/v1/")
                            for method in item if method in {"get", "post", "put", "patch", "delete"}}
        filters = {("/auth/login", "post"), ("/auth/logout", "post")}
        require(generated_routes == static_routes - filters, "generated-controller-route-drift")
        headers = generated["paths"]["/api/v1/admin/users/{userId}"]["put"]["parameters"]
        require(any(item.get("name") == "If-Match" and item.get("in") == "header"
                    and item.get("required") is True for item in headers), "generated-if-match-missing")
        report["generatedControllerOperations"] = len(generated_routes)
        report["securityFilterOperations"] = sorted(method.upper() + " " + path for path, method in filters)
        body = {"username": test_name, "password": test_password, "displayName": "Contract verification", "globalRole": "USER"}
        json_request("invalid-account", "POST", "/admin/users", 400, {**body, "password": "short"})
        creation_attempted = True
        created, headers = json_request("create-account", "POST", "/admin/users", 201, body)
        require(headers.get("ETag") == '"' + str(created["version"]) + '"', "create-etag-mismatch")
        require(headers.get("Location") == "/api/v1/admin/users/" + created["id"], "create-location-mismatch")
        json_request("duplicate-account", "POST", "/admin/users", 409, body)
        route = "/admin/users/" + created["id"]
        path = "/admin/users/{userId}"
        change = {"enabled": False, "globalRole": "USER"}
        json_request("missing-if-match", "PUT", route, 400, change, path=path)
        json_request("malformed-if-match", "PUT", route, 400, change, {"If-Match": '*'}, path)
        previous = '"' + str(created["version"]) + '"'
        updated, headers = json_request("disable-synthetic-account", "PUT", route, 200, change, {"If-Match": previous}, path)
        require(updated["enabled"] is False and updated["globalRole"] == "USER", "synthetic-account-not-disabled")
        report["cleanup"]["syntheticAccountDisabled"] = True
        report["cleanup"]["syntheticAccountId"] = created["id"]
        require(headers.get("ETag") == '"' + str(updated["version"]) + '"', "update-etag-mismatch")
        json_request("stale-if-match", "PUT", route, 412, {"enabled": True, "globalRole": "USER"}, {"If-Match": previous}, path)
        request("malformed-json", "POST", "/admin/users", 400, b"{", {"Content-Type": "application/json", **token})
        request("unsupported-login-media", "POST", "/auth/login", 415, b"{}", {"Content-Type": "application/json", **token})
        request("logout", "POST", "/auth/logout", 204, headers=token)
        token = None
        request("logged-out-identity-denied", "GET", "/auth/me", 401)
        expected = {method.upper() + " " + path for path, method in static_routes}
        require(covered == expected and len(expected) == 7, "p1-operation-coverage-incomplete")
        report["status"] = "passed"
    except Exception as error:
        report["failures"].append(str(error) if isinstance(error, ContractFailure) else type(error).__name__)
    finally:
        if creation_attempted and not report["cleanup"].get("syntheticAccountDisabled"):
            try:
                token = csrf()
                accounts, _ = request("cleanup-account-page", "GET", "/admin/users?sort=id&direction=DESC&size=100", 200)
                current = next(item for item in accounts["items"] if item["username"] == test_name)
                require(current["globalRole"] == "USER", "synthetic-account-ownership-mismatch")
                value, _ = json_request("cleanup-disable-account", "PUT", "/admin/users/" + current["id"], 200,
                                        {"enabled": False, "globalRole": "USER"},
                                        {"If-Match": '"' + str(current["version"]) + '"'}, "/admin/users/{userId}")
                report["cleanup"]["syntheticAccountDisabled"] = value["enabled"] is False
                report["cleanup"]["syntheticAccountId"] = current["id"]
            except Exception:
                report["failures"].append("synthetic-account-cleanup-failed")
        if token:
            try:
                request("cleanup-logout", "POST", "/auth/logout", 204, headers=token)
            except Exception:
                report["failures"].append("session-cleanup-failed")
        if report["failures"]:
            report["status"] = "not-passed"
        report["coveredOperations"] = sorted(covered)
        report["completedAt"] = datetime.now(timezone.utc).isoformat()
        cases = [(step["name"], step["schemaValidated"]) for step in report["steps"]]
        cases.extend(("workflow-" + code, False) for code in report["failures"])
        failures = sum(not passed for _, passed in cases)
        suite = ET.Element("testsuite", {"name": "PackagedApiOpenApiContract", "tests": str(len(cases)),
                                       "failures": str(failures), "errors": "0", "skipped": "0"})
        for name, passed in cases:
            case = ET.SubElement(suite, "testcase", {"classname": "PackagedApiOpenApiContract", "name": name})
            if not passed:
                ET.SubElement(case, "failure")
        ET.indent(suite)
        ET.ElementTree(suite).write(args.output, encoding="utf-8", xml_declaration=True)
        args.output.with_suffix(".json").write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps({"status": report["status"], "checks": len(cases), "operations": len(covered), "failures": report["failures"]}))
    return 0 if report["status"] == "passed" else 1


if __name__ == "__main__":
    sys.exit(main())
