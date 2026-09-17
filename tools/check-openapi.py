#!/usr/bin/env python3
"""Dependency-free structural guard for AppHub's JSON-encoded OpenAPI 3.1.

This is NOT official OpenAPI/JSON Schema validation, a payload validator, a
controller test, or production authorization. Run a standard OpenAPI linter
separately. These checks deliberately enforce this repository's contract subset:
local references, defined schemas, method/response shape, session/CSRF AND
requirements, stages, P1 DTOs, and selected file/secret/execution boundaries.

Usage: python3 -B tools/check-openapi.py [contract-path | -]
Exit 0: structural checks passed; 1: invalid contract; 2: CLI usage error.
'-' reads JSON from stdin, allowing mutation tests without temporary files.
"""

import argparse
from collections import Counter
import json
from pathlib import Path
import re
import sys
from urllib.parse import unquote


DEFAULT_CONTRACT = Path(__file__).resolve().parents[1] / "docs/contracts/openapi.yaml"
METHODS = frozenset({"get", "put", "post", "delete", "options", "head", "patch", "trace"})
WRITES = METHODS - {"get", "head", "options", "trace"}
PATH_FIELDS = frozenset({"summary", "description", "servers", "parameters"})
CAPABILITIES = frozenset({"SECRET_USE", "SECRET_MANAGE", "SECRET_REVEAL",
                          "DEPLOY_NONPROD", "DEPLOY_PROD", "CLEANUP"})
ROLES = frozenset({"PUBLIC", "AUTHENTICATED", "ADMIN", "VIEWER", "OPERATOR", "MAINTAINER"})
P1 = {
    ("/auth/csrf", "get"), ("/auth/login", "post"), ("/auth/logout", "post"),
    ("/auth/me", "get"), ("/admin/users", "get"), ("/admin/users", "post"),
    ("/admin/users/{userId}", "put"),
}
# Frozen coverage from http-api.md; no network/Java invocation or runtime claims.
REQUIRED_ROUTES = {
    "/auth/csrf": "get", "/auth/login": "post", "/auth/logout": "post",
    "/auth/me": "get", "/admin/users": "get post", "/admin/users/{userId}": "put",
    "/roots": "get post", "/roots/{rootId}/scans": "post", "/projects": "get",
    "/projects/{projectId}": "get", "/projects/{projectId}/archive": "post",
    "/projects/{projectId}/members": "get put", "/projects/{projectId}/tags": "put",
    "/projects/{projectId}/favorite": "put", "/projects/{projectId}/scripts": "get post",
    "/projects/{projectId}/scripts/{scriptId}": "get put delete",
    "/projects/{projectId}/scripts/{scriptId}/versions": "get post",
    "/projects/{projectId}/scripts/{scriptId}/versions/{scriptVersionId}": "get",
    "/projects/{projectId}/portal": "get put", "/projects/{projectId}/targets": "get put",
    "/projects/{projectId}/files": "get put",
    "/projects/{projectId}/config-versions": "get post",
    "/projects/{projectId}/config-versions/{configVersionId}": "get",
    "/projects/{projectId}/secrets": "get",
    "/projects/{projectId}/secrets/{secretName}": "put",
    "/projects/{projectId}/secrets/{secretName}/reveal": "post",
    "/projects/{projectId}/cache": "get", "/projects/{projectId}/cleanup-plans": "post",
    "/projects/{projectId}/cleanup-plans/{planId}": "get",
    "/projects/{projectId}/cleanups": "post", "/projects/{projectId}/runs": "post",
    "/projects/{projectId}/commands": "post", "/projects/{projectId}/instances": "get",
    "/instances/{instanceId}/stop": "post", "/jobs": "get", "/jobs/{jobId}": "get",
    "/jobs/{jobId}/cancel": "post", "/jobs/{jobId}/logs": "get",
    "/jobs/{jobId}/events": "get", "/projects/{projectId}/deployments": "get post",
    "/targets/{targetId}/rollbacks": "post", "/targets/{targetId}/health-checks": "post",
    "/portal/apps": "get", "/portal/custom-apps": "get post",
    "/portal/custom-apps/{customAppId}": "get put delete",
    "/portal/custom-apps/{customAppId}/icon": "get put",
    "/portal/visits/projects/{projectId}": "post",
    "/portal/visits/custom-apps/{customAppId}": "post",
    "/portal/interactions": "get",
    "/portal/likes/projects/{projectId}": "put",
    "/portal/likes/custom-apps/{customAppId}": "put",
    "/system/info": "get", "/audit-events": "get",
    "/ai/explanations": "post", "/admin/imports/preview": "post", "/admin/imports": "post",
}
TASK_PATHS = frozenset({
    "/roots/{rootId}/scans", "/projects/{projectId}/cleanups",
    "/projects/{projectId}/runs", "/projects/{projectId}/commands",
    "/instances/{instanceId}/stop", "/projects/{projectId}/deployments",
    "/targets/{targetId}/rollbacks", "/targets/{targetId}/health-checks",
})


class ContractError(ValueError):
    """Invalid JSON or violated AppHub structural contract."""


def require(condition, message):
    if not condition:
        raise ContractError(message)


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, f"duplicate JSON key: {key}")
        result[key] = value
    return result


def reject_constant(value):
    raise ContractError(f"non-JSON numeric constant: {value}")


def load_document(stream):
    try:
        document = json.load(stream, object_pairs_hook=unique_object,
                             parse_constant=reject_constant)
    except (json.JSONDecodeError, UnicodeError) as error:
        raise ContractError(f"invalid JSON (contract uses JSON/YAML 1.2): {error}") from error
    require(isinstance(document, dict), "document must be a JSON object")
    return document


def resolve_ref(document, reference):
    require(isinstance(reference, str) and reference.startswith("#/"),
            f"only local JSON Pointer $ref is supported: {reference!r}")
    target = document
    for encoded in unquote(reference[2:]).split("/"):
        require(not re.search(r"~(?![01])", encoded), f"invalid JSON Pointer escape: {reference}")
        key = encoded.replace("~1", "/").replace("~0", "~")
        if isinstance(target, dict) and key in target:
            target = target[key]
        elif isinstance(target, list) and re.fullmatch(r"0|[1-9][0-9]*", key):
            require(int(key) < len(target), f"unresolved $ref: {reference}")
            target = target[int(key)]
        else:
            raise ContractError(f"unresolved $ref: {reference}")
    require(isinstance(target, (dict, bool)), f"$ref target is not an object/schema: {reference}")
    return target


def dereference(document, node):
    """Resolve reference chains, rejecting unproductive reference-only cycles."""
    visited = set()
    siblings = {}
    while isinstance(node, dict) and "$ref" in node:
        reference = node["$ref"]
        require(reference not in visited, f"cyclic $ref chain: {reference}")
        visited.add(reference)
        # Used for structural inspection only, not JSON Schema evaluation.
        for key, value in node.items():
            if key != "$ref":
                siblings.setdefault(key, value)
        node = resolve_ref(document, reference)
    return {**node, **siblings} if isinstance(node, dict) else node


def walk(value, location="$", skip_examples=False):
    if isinstance(value, dict):
        yield location, value
        for key, child in value.items():
            if skip_examples and key in {"example", "examples"}:
                continue
            yield from walk(child, f"{location}/{key}", skip_examples)
    elif isinstance(value, list):
        for index, child in enumerate(value):
            yield from walk(child, f"{location}/{index}", skip_examples)


def check_schema(document, schema, location, seen=frozenset()):
    require(isinstance(schema, dict) and bool(schema), f"{location}: empty/unconstrained schema")
    if "$ref" in schema:
        reference = schema["$ref"]
        resolved = dereference(document, schema)
        if reference in seen:  # Productive recursive structures may reference themselves.
            return
        return check_schema(document, resolved, location, seen | {reference})
    kind = schema.get("type")
    kinds = kind if isinstance(kind, list) else [kind] if kind else []
    require(all(k in {"object", "array", "string", "integer", "number", "boolean", "null"}
                for k in kinds), f"{location}: invalid schema type")
    require(bool(kinds) or any(k in schema for k in
                              ("allOf", "anyOf", "oneOf", "const", "enum", "properties", "not", "if")),
            f"{location}: schema lacks shape/constraints")
    if "object" in kinds:
        typed_map = isinstance(schema.get("additionalProperties"), dict) and bool(schema["additionalProperties"])
        require(bool(schema.get("properties")) or typed_map,
                f"{location}: empty object placeholder; define fields or typed dictionary values")
    properties = schema.get("properties", {})
    require(isinstance(properties, dict), f"{location}: properties must be an object")
    required = schema.get("required", [])
    require(isinstance(required, list) and all(isinstance(k, str) for k in required),
            f"{location}: invalid required list")
    require(len(set(required)) == len(required), f"{location}: duplicate required fields")
    require(set(required) <= set(properties), f"{location}: required field is undefined")
    for name, child in properties.items():
        check_schema(document, child, f"{location}/properties/{name}", seen)
    for key in ("additionalProperties", "unevaluatedProperties", "items", "propertyNames",
                "if", "then", "else", "not", "contains"):
        if key in schema and isinstance(schema[key], dict):
            check_schema(document, schema[key], f"{location}/{key}", seen)
    if "array" in kinds:
        require(isinstance(schema.get("items"), dict), f"{location}: array needs typed items")
    for key in ("allOf", "anyOf", "oneOf"):
        if key in schema:
            require(isinstance(schema[key], list) and bool(schema[key]), f"{location}: empty {key}")
            for index, child in enumerate(schema[key]):
                check_schema(document, child, f"{location}/{key}/{index}", seen)
    if "enum" in schema:
        require(isinstance(schema["enum"], list) and bool(schema["enum"]), f"{location}: empty enum")
    if "pattern" in schema:
        try:
            re.compile(schema["pattern"])
        except (re.error, TypeError) as error:
            raise ContractError(f"{location}: invalid pattern: {error}") from error


def schema_nodes(document, schema, seen=frozenset()):
    """Traverse reachable schema nodes, including allOf and typed maps."""
    if not isinstance(schema, dict):
        return
    if "$ref" in schema:
        reference = schema["$ref"]
        if reference in seen:
            return
        yield from schema_nodes(document, dereference(document, schema), seen | {reference})
        return
    yield schema
    for child in schema.get("properties", {}).values():
        yield from schema_nodes(document, child, seen)
    for key in ("items", "additionalProperties", "if", "then", "else", "not"):
        yield from schema_nodes(document, schema.get(key), seen)
    for key in ("oneOf", "anyOf", "allOf"):
        for child in schema.get(key, []):
            yield from schema_nodes(document, child, seen)


def shape(document, schema):
    """Collect direct fields from allOf only; do not flatten alternative variants."""
    schema = dereference(document, schema)
    require(isinstance(schema, dict), "schema shape must be an object")
    properties = dict(schema.get("properties", {}))
    required = set(schema.get("required", []))
    for child in schema.get("allOf", []):
        child_properties, child_required = shape(document, child)
        properties.update(child_properties)
        required.update(child_required)
    return properties, required


def parameters(document, path_item, operation, location):
    merged = {}
    for owner in (path_item, operation):
        entries = owner.get("parameters", [])
        require(isinstance(entries, list), f"{location}: parameters must be a list")
        local = set()
        for entry in entries:
            item = dereference(document, entry)
            require(isinstance(item, dict), f"{location}: parameter must be an object")
            name, where = item.get("name"), item.get("in")
            require(isinstance(name, str) and bool(name) and where in {"path", "query", "header", "cookie"},
                    f"{location}: invalid parameter name/in")
            key = (where, name.lower() if where == "header" else name)
            require(key not in local, f"{location}: duplicate parameter {key}")
            local.add(key)
            require(where != "path" or item.get("required") is True,
                    f"{location}: path parameter {name} must be required")
            if where == "query":
                require(not re.search(r"token|session|password|csrf|authorization", name, re.I),
                        f"{location}: security token/credential in URL parameter")
            require("schema" in item, f"{location}: parameter needs schema")
            check_schema(document, item["schema"], f"{location}/parameter/{name}")
            merged[key] = item
    return merged


def require_header(params, name, location):
    require(params.get(("header", name.lower()), {}).get("required") is True,
            f"{location}: required {name} header missing")


def media_schemas(document, content, location):
    require(isinstance(content, dict) and bool(content), f"{location}: response/request content is empty")
    for media_type, media in content.items():
        require("/" in media_type and isinstance(media, dict) and "schema" in media,
                f"{location}: media type needs schema")
        check_schema(document, media["schema"], f"{location}/{media_type}")
        yield media_type, media["schema"]


def check_security(document, operation, path, method, params):
    location = f"{method.upper()} {path}"
    schemes = document["components"]["securitySchemes"]
    security = operation.get("security", document.get("security"))
    require(isinstance(security, list), f"{location}: security must be explicit or inherited")
    public_bootstrap = (path, method) == ("/auth/csrf", "get")
    if public_bootstrap:
        require(security == [], f"{location}: CSRF bootstrap must allow anonymous access")
        return
    require(bool(security), f"{location}: session security missing")
    for alternative in security:
        require(isinstance(alternative, dict) and "SessionCookie" in alternative,
                f"{location}: each security alternative requires SessionCookie")
        require(set(alternative) <= set(schemes), f"{location}: unknown security scheme")
        require(all(value == [] for value in alternative.values()), f"{location}: apiKey scopes must be empty")
        if method in WRITES:
            require("CsrfToken" in alternative,
                    f"{location}: CSRF and SessionCookie must be AND, not OR")
    if method in WRITES:
        require_header(params, "X-CSRF-TOKEN", location)
        require("403" in operation["responses"], f"{location}: missing CSRF 403 response")


def check_operation(document, path, method, operation, path_item, ids):
    location = f"{method.upper()} {path}"
    require(isinstance(operation, dict), f"{location}: operation must be an object")
    operation_id = operation.get("operationId")
    require(isinstance(operation_id, str) and re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*", operation_id),
            f"{location}: missing/invalid operationId")
    require(operation_id not in ids, f"duplicate operationId: {operation_id}")
    ids.add(operation_id)
    for key in ("summary", "description", "x-resource-scope"):
        require(isinstance(operation.get(key), str) and bool(operation[key].strip()),
                f"{location}: missing {key}")
    stage = operation.get("x-implementation-stage")
    require(stage in {"P1", "P2", "P3", "P4", "P5"}, f"{location}: invalid implementation stage")
    is_p1 = (path, method) in P1
    require((stage == "P1") == is_p1, f"{location}: P1 coverage/stage drift")
    require(operation.get("x-implementation-status") == ("source-aligned" if is_p1 else "planned"),
            f"{location}: planned endpoint must not claim implementation")
    role = operation.get("x-required-role")
    require(role in ROLES, f"{location}: missing/invalid role")
    require(role != "PUBLIC" or path in {"/auth/csrf", "/auth/login", "/auth/logout"},
            f"{location}: unexpected public endpoint")
    caps = operation.get("x-required-capabilities")
    require(isinstance(caps, list) and all(cap in CAPABILITIES for cap in caps),
            f"{location}: missing/invalid capabilities")
    for conditional in operation.get("x-conditional-capabilities", []):
        require(isinstance(conditional, dict) and bool(conditional.get("when")),
                f"{location}: conditional capability needs a condition")
        require(isinstance(conditional.get("allOf"), list) and bool(conditional["allOf"])
                and all(cap in CAPABILITIES for cap in conditional["allOf"]),
                f"{location}: conditional capability needs conjunctive grants")
    params = parameters(document, path_item, operation, location)
    expected = set(re.findall(r"\{([^{}]+)\}", path))
    actual = {name for where, name in params if where == "path"}
    require(actual == expected, f"{location}: missing/extra path parameters: {expected ^ actual}")
    bodyless_posts = {"/auth/logout", "/roots/{rootId}/scans", "/projects/{projectId}/archive",
                      "/instances/{instanceId}/stop", "/jobs/{jobId}/cancel",
                      "/targets/{targetId}/health-checks",
                      "/portal/visits/projects/{projectId}", "/portal/visits/custom-apps/{customAppId}"}
    needs_body = method == "put" or (method == "post" and path not in bodyless_posts)
    require(("requestBody" in operation) == needs_body,
            f"{location}: requestBody presence does not match the HTTP contract")
    if "requestBody" in operation:
        require(method in WRITES, f"{location}: read method must not have a request body")
        body = dereference(document, operation["requestBody"])
        require(isinstance(body, dict) and body.get("required") is True,
                f"{location}: defined request body must be required")
        list(media_schemas(document, body.get("content"), f"{location}/request"))
    responses = operation.get("responses")
    require(isinstance(responses, dict) and bool(responses), f"{location}: responses missing/empty")
    require(any(re.fullmatch(r"2[0-9]{2}", code) for code in responses), f"{location}: no success response")
    for code, raw_response in responses.items():
        require(re.fullmatch(r"[1-5][0-9]{2}", code) is not None, f"{location}: invalid status code {code}")
        response = dereference(document, raw_response)
        require(isinstance(response, dict) and bool(response.get("description")),
                f"{location}/{code}: response needs description")
        if code == "204":
            require("content" not in response, f"{location}: 204 cannot contain a body")
            continue
        for media_type, schema in media_schemas(document, response.get("content"), f"{location}/{code}"):
            nodes = list(schema_nodes(document, schema))
            require(any(n.get("type") not in (None, "null") for n in nodes),
                    f"{location}/{code}: null-only response is not a payload")
            if int(code) >= 400:
                require(media_type == "application/problem+json", f"{location}/{code}: errors need ProblemDetail media")
                _, required = shape(document, schema)
                require({"type", "title", "status", "detail", "instance", "code", "traceId"} <= required,
                        f"{location}/{code}: incomplete ProblemDetail")
            for node in nodes:
                require(not ({"password", "passwordHash", "password_hash"} & set(node.get("properties", {}))),
                        f"{location}/{code}: password returned in response")
                require(not node.get("writeOnly"), f"{location}/{code}: writeOnly field reachable in response")
                require(not node.get("x-sensitive") or path.endswith("/reveal"),
                        f"{location}/{code}: secret plaintext reachable outside reveal")
    check_security(document, operation, path, method, params)
    if method == "post" and (path in TASK_PATHS or operation.get("x-async-task")):
        require(operation.get("x-async-task") is True, f"{location}: async marker missing")
        require_header(params, "Idempotency-Key", location)
        require("202" in responses and "409" in responses, f"{location}: task needs 202 and conflict response")
        require(not any(code.startswith("2") and code != "202" for code in responses),
                f"{location}: task submission must return 202")
        response = dereference(document, responses["202"])
        task_schema = response["content"]["application/json"]["schema"]
        task_fields, task_required = shape(document, task_schema)
        require({"jobId", "status"} <= task_required, f"{location}: task acknowledgment lacks jobId/status")
        require(dereference(document, task_fields["jobId"]).get("type") == "string",
                f"{location}: jobId must be a string")
    # Idempotent boolean assignments (favorites, portal likes) replace nothing
    # versioned and the secret head uses the explicit baseVersion body field, so
    # they take no If-Match; every other PUT/DELETE is a strong-precondition CAS.
    if method in {"put", "delete"} and not path.endswith(
            ("/favorite", "/secrets/{secretName}",
             "/portal/likes/projects/{projectId}", "/portal/likes/custom-apps/{customAppId}")):
        require_header(params, "If-Match", location)
    if ("header", "if-match") in params:
        require({"400", "412"} <= set(responses), f"{location}: If-Match needs 400/412 errors")
    return stage


def request_schema(document, path, method="post", media="application/json"):
    operation = document["paths"][path][method]
    require("requestBody" in operation, f"{method.upper()} {path}: required requestBody missing")
    body = dereference(document, operation["requestBody"])
    require(media in body.get("content", {}), f"{path}: missing {media} request")
    return dereference(document, body["content"][media]["schema"])


def exact_fields(document, schema, fields, required, label, closed=True):
    properties, actual_required = shape(document, schema)
    require(set(properties) == set(fields), f"{label}: unexpected/missing fields")
    require(actual_required == set(required), f"{label}: required fields drift")
    if closed:
        require(schema.get("additionalProperties") is False, f"{label}: unknown fields must be forbidden")
    return properties


def check_boundaries(document):
    schemas = document["components"]["schemas"]
    files = document["paths"]["/projects/{projectId}/files"]
    for method in ("get", "put"):
        operation = files[method]
        require(operation.get("x-secret-access") == "forbidden", f"files {method}: secret access must be forbidden")
        require(operation.get("x-reject-unknown-query") is True, f"files {method}: reject reveal/unknown query")
        params = parameters(document, files, operation, f"files {method}")
        query_names = {name for where, name in params if where == "query"}
        require(query_names <= {"relativePath"}, "files must not accept reveal/secret query modes")
        response = dereference(document, operation["responses"]["200"])
        schema = dereference(document, response["content"]["application/json"]["schema"])
        exact_fields(document, schema, {"relativePath", "content", "etag", "editable"},
                     {"relativePath", "content", "etag", "editable"}, "File response")
    exact_fields(document, request_schema(document, "/projects/{projectId}/files", "put"),
                 {"relativePath", "content"}, {"relativePath", "content"}, "ordinary file write")
    for suffix in ("runs", "commands"):
        schema = request_schema(document, f"/projects/{{projectId}}/{suffix}")
        exact_fields(document, schema, {"scriptId", "scriptVersionId", "configVersionId", "parameters"},
                     {"scriptId", "parameters"}, "approved script execution")
        operation = document["paths"][f"/projects/{{projectId}}/{suffix}"]["post"]
        conditional = {cap for rule in operation.get("x-conditional-capabilities", []) for cap in rule["allOf"]}
        require(operation["x-required-role"] == "OPERATOR" and "SECRET_USE" in conditional,
                f"{suffix}: approved execution requires OPERATOR and conditional SECRET_USE")
    for path, method, schema_name in (
        ("/projects/{projectId}/secrets/{secretName}", "put", "PutSecretRequest"),
        ("/projects/{projectId}/config-versions", "post", "CreateConfigVersionRequest"),
    ):
        require(request_schema(document, path, method) == dereference(document, schemas[schema_name]),
                f"{path}: structured mutation schema was replaced")
    config = request_schema(document, "/projects/{projectId}/config-versions")
    exact_fields(document, config, {"relativePath", "baseVersion", "fields", "secrets"},
                 {"relativePath", "baseVersion", "fields", "secrets"}, "config version mutation")
    exact_fields(document, request_schema(document, "/projects/{projectId}/cleanups"),
                 {"planId", "version"}, {"planId", "version"}, "cleanup confirmation")
    for name, set_field, base in (("FieldChange", "value", set()),
                                  ("SecretReferenceChange", "secretVersionId", set()),
                                  ("PutSecretRequest", "value", {"baseVersion"})):
        schema = dereference(document, schemas[name])
        variants = schema.get("oneOf", [])
        require(len(variants) == 3, f"{name}: keep/set/delete require three distinct variants")
        ops = set()
        for raw in variants:
            variant = dereference(document, raw)
            op = variant.get("properties", {}).get("op", {}).get("const")
            require(op in {"keep", "set", "delete"} and op not in ops, f"{name}: invalid mutation discriminator")
            ops.add(op)
            fields = base | {"op"} | ({set_field} if op == "set" else set())
            exact_fields(document, variant, fields, fields, f"{name}/{op}")
    for name in ("Secret", "SecretReference"):
        for node in schema_nodes(document, schemas[name]):
            require(not ({"value", "content", "ciphertext", "storageKey"} & set(node.get("properties", {}))),
                    f"{name}: metadata exposes secret body/storage")
    reveal = document["paths"]["/projects/{projectId}/secrets/{secretName}/reveal"]["post"]
    response = dereference(document, reveal["responses"]["200"])
    header = dereference(document, response.get("headers", {}).get("Cache-Control", {}))
    require(header.get("schema", {}).get("const") == "no-store", "secret reveal requires Cache-Control no-store")
    for path, method, cap in (
        ("/projects/{projectId}/secrets/{secretName}", "put", "SECRET_MANAGE"),
        ("/projects/{projectId}/secrets/{secretName}/reveal", "post", "SECRET_REVEAL"),
        ("/projects/{projectId}/cleanup-plans", "post", "CLEANUP"),
        ("/projects/{projectId}/cleanup-plans/{planId}", "get", "CLEANUP"),
        ("/projects/{projectId}/cleanups", "post", "CLEANUP"),
    ):
        operation = document["paths"][path][method]
        require(operation["x-required-role"] == "MAINTAINER" and cap in operation["x-required-capabilities"],
                f"{path}: sensitive action requires role AND {cap}")
    for path in ("/projects/{projectId}/deployments", "/targets/{targetId}/rollbacks"):
        operation = document["paths"][path]["post"]
        conditional = {cap for rule in operation.get("x-conditional-capabilities", []) for cap in rule["allOf"]}
        require(operation["x-required-role"] == "MAINTAINER"
                and {"DEPLOY_PROD", "DEPLOY_NONPROD", "SECRET_USE"} <= conditional,
                f"{path}: environment deployment and secret-use authorization missing")
    for path, item in document["paths"].items():
        if path.endswith(("/{scriptVersionId}", "/{configVersionId}", "/{planId}")):
            require(set(item) & METHODS == {"get"}, f"{path}: immutable version/plan must not be mutable")
    for name in ("ScriptVersion", "ConfigVersion", "Release", "CleanupPlan"):
        require(schemas[name].get("x-immutable") is True, f"{name}: immutable marker missing")
    require(set(schemas["HealthStatus"]["enum"]) == {"UP", "DOWN", "UNKNOWN"}, "Health must use UP/DOWN/UNKNOWN")
    require(schemas["Id"].get("type") == "string", "IDs must be strings")
    require(schemas["UtcTime"].get("format") == "date-time" and schemas["UtcTime"].get("pattern") == "Z$",
            "timestamps must be UTC date-time")
    events = document["paths"]["/jobs/{jobId}/events"]["get"]
    content = dereference(document, events["responses"]["200"])["content"]
    require(set(content) == {"text/event-stream"}, "SSE must retain text/event-stream media")
    media = content["text/event-stream"]
    require(dereference(document, media["schema"]).get("type") == "string",
            "SSE wire schema must remain a string, not ordinary JSON")
    require(media.get("x-event-data-schema", {}).get("$ref") == "#/components/schemas/JobEvent",
            "SSE media x-event-data-schema must reference JobEvent for each data JSON")


def check_p1(document):
    schemas = document["components"]["schemas"]
    exact_fields(document, schemas["UserSummary"], {"id", "username", "displayName", "globalRole"},
                 {"id", "username", "displayName", "globalRole"}, "P1 UserSummary")
    admin = {"id", "username", "displayName", "globalRole", "enabled", "version", "createdAt"}
    exact_fields(document, schemas["AdminUser"], admin, admin, "P1 AdminUser")
    exact_fields(document, request_schema(document, "/auth/login", media="application/x-www-form-urlencoded"),
                 {"username", "password"}, {"username", "password"}, "P1 login form", closed=False)
    create = request_schema(document, "/admin/users")
    exact_fields(document, create, {"username", "password", "displayName", "globalRole"},
                 {"username", "password", "displayName", "globalRole"}, "P1 create user", closed=False)
    password = create["properties"]["password"]
    require(password.get("writeOnly") is True and password.get("x-utf8-min-bytes") == 16
            and password.get("x-utf8-max-bytes") == 72, "P1 password policy/writeOnly drift")
    exact_fields(document, request_schema(document, "/admin/users/{userId}", "put"),
                 {"enabled", "globalRole"}, {"enabled", "globalRole"}, "P1 update DTO", closed=False)
    fields, required = shape(document, schemas["UserPage"])
    require(set(fields) == required == {"items", "page", "size", "total"}, "P1 UserPage shape drift")
    expected = {("/auth/csrf", "get"): "200", ("/auth/login", "post"): "200",
                ("/auth/logout", "post"): "204", ("/auth/me", "get"): "200",
                ("/admin/users", "get"): "200", ("/admin/users", "post"): "201",
                ("/admin/users/{userId}", "put"): "200"}
    for (path, method), status in expected.items():
        responses = document["paths"][path][method]["responses"]
        require(status in responses, f"P1 {path}: success status drift")
        require(responses.get("503", {}).get("$ref") == "#/components/responses/Unavailable",
                f"P1 {method.upper()} {path}: missing/incorrect 503 Unavailable response")
        if path.startswith("/admin/users"):
            require(responses.get("500", {}).get("$ref") == "#/components/responses/InternalError",
                    f"P1 {method.upper()} {path}: missing/incorrect 500 InternalError response")
    require("REQUEST_FAILED" in schemas["ProblemCode"].get("enum", []),
            "P1 ProblemCode must include REQUEST_FAILED")


def validate(document):
    """Return actual counts on success; raise ContractError on the first failure."""
    require(isinstance(document, dict), "document must be an object")
    require(document.get("openapi") == "3.1.0", "OpenAPI 3.1.0 is required")
    require(document.get("x-contract-status") == "contract-first", "contract-first status is required")
    require(document.get("servers") and document["servers"][0].get("url") == "/api/v1", "server base must be /api/v1")
    require(isinstance(document.get("info"), dict) and bool(document["info"].get("title"))
            and bool(document["info"].get("version")), "info title/version missing")
    components = document.get("components")
    require(isinstance(components, dict), "components missing")
    schemes = components.get("securitySchemes", {})
    for name, where, wire_name in (("SessionCookie", "cookie", "APPHUB_SESSION"),
                                   ("CsrfToken", "header", "X-CSRF-TOKEN")):
        scheme = schemes.get(name, {})
        require(scheme.get("type") == "apiKey" and scheme.get("in") == where and scheme.get("name") == wire_name,
                f"{name}: incorrect security scheme/token name")
    for location, node in walk(document, skip_examples=True):
        if "$ref" in node:
            resolve_ref(document, node["$ref"])
    schemas = components.get("schemas")
    require(isinstance(schemas, dict) and bool(schemas), "typed component schemas required")
    for name, schema in schemas.items():
        check_schema(document, schema, f"schemas/{name}")
    paths = document.get("paths")
    require(isinstance(paths, dict) and bool(paths), "paths missing")
    ids, stages, present = set(), Counter(), set()
    for path, item in paths.items():
        require(path.startswith("/") and not path.startswith("/api/v1/") and "?" not in path,
                f"invalid relative API path: {path}")
        require(isinstance(item, dict), f"{path}: path item must be an object")
        require(any(key in METHODS for key in item), f"{path}: no methods")
        for method, operation in item.items():
            if method in METHODS:
                stages[check_operation(document, path, method, operation, item, ids)] += 1
                present.add((path, method))
            else:
                require(method in PATH_FIELDS or method.startswith("x-"), f"{path}: unsupported method/path field {method}")
    expected = {(path, method) for path, methods in REQUIRED_ROUTES.items() for method in methods.split()}
    require(expected <= present, f"required P1/full HTTP path coverage missing: {sorted(expected - present)}")
    check_p1(document)
    check_boundaries(document)
    return {"paths": len(paths), "operations": len(ids), "schemas": len(schemas), "stages": dict(sorted(stages.items()))}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("contract", nargs="?", default=str(DEFAULT_CONTRACT), help="JSON-encoded OpenAPI path, or - for stdin")
    args = parser.parse_args(argv)
    try:
        if args.contract == "-":
            document = load_document(sys.stdin)
        else:
            with Path(args.contract).expanduser().resolve().open(encoding="utf-8") as stream:
                document = load_document(stream)
        counts = validate(document)
    except (ContractError, OSError, RecursionError, KeyError, TypeError, AttributeError) as error:
        print(f"INVALID: {error}", file=sys.stderr)
        return 1
    print(f"PASS structural checks: {counts['operations']} operations, {counts['paths']} paths, "
          f"{counts['schemas']} schemas; stages={counts['stages']}")
    print("Not official OpenAPI/JSON Schema validation, controller coverage, or runtime authorization. Run standard lint separately.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
