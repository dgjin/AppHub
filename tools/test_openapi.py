#!/usr/bin/env python3
"""Pure Python contract guard tests, not API/controller or official schema tests.

Run: python3 -B tools/test_openapi.py
Mutations live only in memory; CLI cases use stdin, never rewrite the contract.
No Maven, service, database, network or third-party dependencies are invoked.
"""

import copy
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import sys
import unittest


sys.dont_write_bytecode = True
TOOLS = Path(__file__).resolve().parent
CHECKER = TOOLS / "check-openapi.py"
SPEC = importlib.util.spec_from_file_location("check_openapi", CHECKER)
checker = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(checker)
with checker.DEFAULT_CONTRACT.open(encoding="utf-8") as stream:
    CONTRACT = checker.load_document(stream)


class ContractTests(unittest.TestCase):
    def setUp(self):
        self.document = copy.deepcopy(CONTRACT)

    def reject(self, expected):
        with self.assertRaisesRegex(checker.ContractError, expected):
            checker.validate(self.document)

    def operation(self, path="/auth/login", method="post"):
        return self.document["paths"][path][method]

    def test_complete_contract_passes_and_p1_is_only_seven_operations(self):
        result = checker.validate(self.document)
        expected = sum(len(methods.split()) for methods in checker.REQUIRED_ROUTES.values())
        self.assertEqual(result["operations"], expected)
        self.assertEqual(result["paths"], len(checker.REQUIRED_ROUTES))
        self.assertEqual(result["stages"]["P1"], 7)
        self.assertEqual(set(result["stages"]), {"P1", "P2", "P3", "P4", "P5"})
        self.assertGreater(result["schemas"], 80)

    def test_bad_reference_is_rejected(self):
        self.operation()["requestBody"]["content"]["application/x-www-form-urlencoded"]["schema"] = {
            "$ref": "#/components/schemas/NoSuchSchema"}
        self.reject("unresolved \\$ref")

    def test_external_reference_is_rejected_without_network(self):
        self.document["components"]["schemas"]["Id"] = {"$ref": "https://invalid.example/schema"}
        self.reject("only local")

    def test_reference_only_cycle_is_rejected(self):
        self.document["components"]["schemas"]["Loop"] = {"$ref": "#/components/schemas/Loop"}
        self.reject("cyclic \\$ref chain")

    def test_pointer_escaping_and_array_indices(self):
        value = {"a/b": {"~name": [{"type": "string"}]}}
        self.assertEqual(checker.resolve_ref(value, "#/a~1b/~0name/0"), {"type": "string"})
        self.assertEqual(checker.resolve_ref(value, "#/a~1b/%7E0name/0"), {"type": "string"})
        for reference in ("#/a~2b", "#/a~1b/~0name/1", "#/a~1b/~0name/-1"):
            with self.subTest(reference=reference), self.assertRaises(checker.ContractError):
                checker.resolve_ref(value, reference)

    def test_duplicate_operation_id_is_rejected(self):
        self.operation("/auth/me", "get")["operationId"] = "login"
        self.reject("duplicate operationId")

    def test_missing_csrf_header_is_rejected_even_with_security_scheme(self):
        self.operation()["parameters"] = []
        self.reject("X-CSRF-TOKEN")

    def test_missing_csrf_scheme_is_rejected_even_with_header(self):
        self.operation()["security"] = [{"SessionCookie": []}]
        self.reject("CSRF.*AND")

    def test_csrf_and_cookie_cannot_be_or_alternatives(self):
        self.operation()["security"] = [{"SessionCookie": []}, {"CsrfToken": []}]
        self.reject("CSRF.*AND")

    def test_optional_csrf_override_is_rejected(self):
        self.operation()["parameters"] = [{"name": "X-CSRF-TOKEN", "in": "header",
                                            "required": False, "schema": {"type": "string"}}]
        self.reject("X-CSRF-TOKEN")

    def test_all_state_changing_methods_require_csrf(self):
        for path, methods in checker.REQUIRED_ROUTES.items():
            for method in methods.split():
                if method not in checker.WRITES:
                    continue
                with self.subTest(path=path, method=method):
                    document = copy.deepcopy(CONTRACT)
                    document["paths"][path][method]["security"] = [{"SessionCookie": []}]
                    with self.assertRaisesRegex(checker.ContractError, "CSRF"):
                        checker.validate(document)

    def test_authenticated_read_cannot_be_anonymous(self):
        self.operation("/auth/me", "get")["security"] = []
        self.reject("session security missing")

    def test_wrong_cookie_name_is_rejected(self):
        self.document["components"]["securitySchemes"]["SessionCookie"]["name"] = "SESSION"
        self.reject("incorrect security scheme")

    def test_required_path_parameter_cannot_be_optional(self):
        self.document["components"]["parameters"]["ProjectId"]["required"] = False
        self.reject("path parameter projectId must be required")

    def test_missing_path_parameter_is_rejected(self):
        self.document["paths"]["/admin/users/{userId}"]["parameters"] = []
        self.reject("missing/extra path parameters")

    def test_duplicate_parameter_is_rejected(self):
        self.operation()["parameters"].append({"$ref": "#/components/parameters/Csrf"})
        self.reject("duplicate parameter")

    def test_p1_route_coverage_is_required(self):
        del self.document["paths"]["/auth/me"]
        self.reject("coverage missing")

    def test_later_contract_routes_are_required_too(self):
        del self.document["paths"]["/projects/{projectId}/cleanup-plans"]
        self.reject("coverage missing")

    def test_future_route_cannot_claim_implemented(self):
        self.operation("/system/info", "get")["x-implementation-status"] = "implemented"
        self.reject("must not claim implementation")

    def test_future_route_cannot_claim_p1(self):
        self.operation("/system/info", "get")["x-implementation-stage"] = "P1"
        self.reject("P1 coverage/stage drift")

    def test_unknown_http_method_is_rejected(self):
        self.document["paths"]["/auth/me"]["fetch"] = {}
        self.reject("unsupported method")

    def test_invalid_response_status_code_is_rejected(self):
        self.operation()["responses"]["600"] = {"$ref": "#/components/responses/BadRequest"}
        self.reject("invalid status code")

    def test_no_success_response_is_rejected(self):
        del self.operation()["responses"]["200"]
        self.reject("no success response")

    def test_response_without_content_is_rejected(self):
        self.operation("/auth/me", "get")["responses"]["200"] = {"description": "Not actually implemented"}
        self.reject("content is empty")

    def test_empty_object_response_is_rejected(self):
        self.operation("/auth/me", "get")["responses"]["200"]["content"]["application/json"]["schema"] = {"type": "object"}
        self.reject("empty object placeholder")

    def test_null_only_success_response_is_rejected(self):
        self.operation("/auth/me", "get")["responses"]["200"]["content"]["application/json"]["schema"] = {"type": "null"}
        self.reject("null-only response")

    def test_204_must_not_have_content(self):
        self.document["components"]["responses"]["NoContent"]["content"] = {
            "application/json": {"schema": {"type": "string"}}}
        self.reject("204 cannot contain a body")

    def test_incomplete_problem_detail_is_rejected(self):
        self.document["components"]["schemas"]["ProblemDetail"]["required"].remove("traceId")
        self.reject("incomplete ProblemDetail")

    def test_required_field_must_be_defined(self):
        self.document["components"]["schemas"]["UserSummary"]["required"].append("phantom")
        self.reject("required field is undefined")

    def test_password_cannot_appear_in_responses(self):
        self.document["components"]["schemas"]["UserSummary"]["properties"]["passwordHash"] = {"type": "string"}
        self.reject("password returned")

    def test_p1_login_requires_form_not_json(self):
        body = self.operation()["requestBody"]
        body["content"]["application/json"] = body["content"].pop("application/x-www-form-urlencoded")
        self.reject("missing application/x-www-form-urlencoded")

    def test_p1_dto_field_drift_is_rejected(self):
        self.document["components"]["schemas"]["UpdateUserRequest"]["properties"]["displayName"] = {"type": "string"}
        self.reject("P1 update DTO")

    def test_p1_account_update_requires_if_match(self):
        operation = self.operation("/admin/users/{userId}", "put")
        operation["parameters"] = [{"$ref": "#/components/parameters/Csrf"}]
        self.reject("If-Match")

    def test_files_require_if_match_and_412(self):
        operation = self.operation("/projects/{projectId}/files", "put")
        del operation["responses"]["412"]
        self.reject("If-Match needs 400/412")

    def test_files_cannot_accept_secret_writeback(self):
        schema = self.document["components"]["schemas"]["WriteFileRequest"]
        schema["properties"]["secrets"] = {"type": "string"}
        self.reject("ordinary file write: unexpected/missing fields")

    def test_files_cannot_open_unknown_body_fields(self):
        self.document["components"]["schemas"]["WriteFileRequest"]["additionalProperties"] = True
        self.reject("ordinary file write: unknown fields")

    def test_files_cannot_have_reveal_query_mode(self):
        self.operation("/projects/{projectId}/files", "get").setdefault("parameters", []).append({
            "name": "reveal", "in": "query", "schema": {"type": "boolean"}})
        self.reject("files must not accept reveal")

    def test_no_url_security_tokens_in_sse(self):
        self.operation("/jobs/{jobId}/events", "get").setdefault("parameters", []).append({
            "name": "access_token", "in": "query", "schema": {"type": "string"}})
        self.reject("security token/credential in URL")

    def test_task_requires_idempotency_key(self):
        operation = self.operation("/projects/{projectId}/commands")
        operation["parameters"] = [{"$ref": "#/components/parameters/Csrf"}]
        self.reject("Idempotency-Key")

    def test_task_cannot_return_sync_success(self):
        operation = self.operation("/projects/{projectId}/commands")
        operation["responses"]["200"] = operation["responses"].pop("202")
        self.reject("task needs 202")

    def test_command_cannot_accept_arbitrary_shell(self):
        schema = self.document["components"]["schemas"]["ExecuteScriptRequest"]
        schema["properties"]["command"] = {"type": "string"}
        self.reject("approved script execution: unexpected/missing fields")

    def test_cleanup_must_confirm_plan_not_targets(self):
        schema = self.document["components"]["schemas"]["ConfirmCleanupRequest"]
        schema["properties"]["targets"] = {"type": "array", "items": {"type": "string"}}
        self.reject("cleanup confirmation: unexpected/missing fields")

    def test_secret_keep_cannot_carry_value(self):
        variant = self.document["components"]["schemas"]["PutSecretRequest"]["oneOf"][0]
        variant["properties"]["value"] = {"type": "string"}
        self.reject("PutSecretRequest/keep")

    def test_secret_set_must_require_value(self):
        variant = self.document["components"]["schemas"]["PutSecretRequest"]["oneOf"][1]
        variant["required"].remove("value")
        self.reject("PutSecretRequest/set: required fields drift")

    def test_secret_references_cannot_accept_plaintext(self):
        variant = self.document["components"]["schemas"]["SecretReferenceChange"]["oneOf"][1]
        variant["properties"]["value"] = {"type": "string"}
        self.reject("SecretReferenceChange/set")

    def test_secret_reveal_requires_no_store(self):
        self.document["components"]["headers"]["NoStore"]["schema"]["const"] = "public"
        self.reject("Cache-Control no-store")

    def test_sensitive_action_needs_role_and_capability(self):
        self.operation("/projects/{projectId}/cleanups")["x-required-role"] = "VIEWER"
        self.reject("requires role AND CLEANUP")

    def test_sensitive_capability_cannot_be_removed(self):
        self.operation("/projects/{projectId}/secrets/{secretName}", "put")["x-required-capabilities"] = []
        self.reject("requires role AND SECRET_MANAGE")

    def test_deployment_needs_environment_capability(self):
        self.operation("/projects/{projectId}/deployments")["x-conditional-capabilities"] = []
        self.reject("environment deployment")

    def test_ownership_scope_is_required(self):
        del self.operation("/projects/{projectId}", "get")["x-resource-scope"]
        self.reject("missing x-resource-scope")

    def test_health_cannot_use_legacy_healthy_enum(self):
        self.document["components"]["schemas"]["HealthStatus"]["enum"] = ["HEALTHY", "UNHEALTHY"]
        self.reject("Health must use")

    def test_immutable_marker_is_required(self):
        self.document["components"]["schemas"]["ScriptVersion"]["x-immutable"] = False
        self.reject("immutable marker")

    def test_p1_account_etag_syntax_and_password_byte_rule(self):
        schemas = self.document["components"]["schemas"]
        pattern = schemas["AccountETag"]["pattern"]
        import re
        self.assertIsNotNone(re.fullmatch(pattern, '"0"'))
        self.assertIsNotNone(re.fullmatch(pattern, '"17"'))
        for bad in ('*', 'W/"0"', '"01"', '"-1"', '0', '"0", "1"'):
            self.assertIsNone(re.fullmatch(pattern, bad))
        # A 6-character multibyte password can meet 16 UTF-8 bytes; minLength=16 would drift.
        password = schemas["CreateUserRequest"]["properties"]["password"]
        self.assertLess(password["minLength"], 16)
        self.assertEqual(password["x-utf8-min-bytes"], 16)

    def test_every_p1_operation_requires_unavailable_503(self):
        for path, method in sorted(checker.P1):
            for mutation in ("remove", "wrong-response"):
                with self.subTest(path=path, method=method, mutation=mutation):
                    self.document = copy.deepcopy(CONTRACT)
                    responses = self.operation(path, method)["responses"]
                    if mutation == "remove":
                        del responses["503"]
                    else:
                        responses["503"] = {"$ref": "#/components/responses/InternalError"}
                    self.reject("503 Unavailable")

    def test_account_operations_require_internal_error_500(self):
        for path, method in (("/admin/users", "get"), ("/admin/users", "post"),
                             ("/admin/users/{userId}", "put")):
            for mutation in ("remove", "wrong-response"):
                with self.subTest(path=path, method=method, mutation=mutation):
                    self.document = copy.deepcopy(CONTRACT)
                    responses = self.operation(path, method)["responses"]
                    if mutation == "remove":
                        del responses["500"]
                    else:
                        responses["500"] = {"$ref": "#/components/responses/Unavailable"}
                    self.reject("500 InternalError")

    def test_request_failed_cannot_be_removed_from_problem_code_enum(self):
        for mutation in ("remove-code", "remove-enum"):
            with self.subTest(mutation=mutation):
                self.document = copy.deepcopy(CONTRACT)
                schema = self.document["components"]["schemas"]["ProblemCode"]
                if mutation == "remove-code":
                    schema["enum"].remove("REQUEST_FAILED")
                else:
                    del schema["enum"]
                self.reject("ProblemCode must include REQUEST_FAILED")

    def test_sse_media_requires_job_event_data_reference(self):
        for mutation in ("remove", "wrong-schema", "inside-wire-schema"):
            with self.subTest(mutation=mutation):
                self.document = copy.deepcopy(CONTRACT)
                media = self.operation("/jobs/{jobId}/events", "get")["responses"]["200"]["content"]["text/event-stream"]
                reference = media.pop("x-event-data-schema")
                if mutation == "wrong-schema":
                    media["x-event-data-schema"] = {"$ref": "#/components/schemas/Job"}
                elif mutation == "inside-wire-schema":
                    media["schema"]["x-event-data-schema"] = reference
                self.reject("SSE media x-event-data-schema must reference JobEvent")

    def test_sse_cannot_be_declared_as_ordinary_json_media(self):
        content = self.operation("/jobs/{jobId}/events", "get")["responses"]["200"]["content"]
        content["application/json"] = content.pop("text/event-stream")
        self.reject("SSE must retain text/event-stream")

    def test_sse_wire_schema_cannot_be_a_job_event_object(self):
        media = self.operation("/jobs/{jobId}/events", "get")["responses"]["200"]["content"]["text/event-stream"]
        media["schema"] = {"$ref": "#/components/schemas/JobEvent"}
        self.reject("SSE wire schema must remain a string")


class JsonAndCliTests(unittest.TestCase):
    def cli(self, content=None, *args):
        return subprocess.run([sys.executable, "-B", str(CHECKER), *args],
                              input=content, capture_output=True, text=True, timeout=30,
                              cwd=str(TOOLS.parent))

    def test_duplicate_json_keys_are_rejected(self):
        with self.assertRaisesRegex(checker.ContractError, "duplicate JSON key"):
            checker.load_document(io.StringIO('{"openapi":"3.1.0","openapi":"3.0.0"}'))

    def test_non_json_numeric_constants_are_rejected(self):
        for literal in ("NaN", "Infinity", "-Infinity"):
            with self.subTest(literal=literal), self.assertRaises(checker.ContractError):
                checker.load_document(io.StringIO('{"value":' + literal + '}'))

    def test_cli_default_contract_exit_zero(self):
        result = self.cli()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("PASS structural checks", result.stdout)
        self.assertIn("Not official OpenAPI/JSON Schema validation", result.stdout)

    def test_cli_explicit_path_exit_zero(self):
        result = self.cli(None, str(checker.DEFAULT_CONTRACT))
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_cli_stdin_exit_zero(self):
        result = self.cli(json.dumps(CONTRACT), "-")
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_cli_missing_csrf_exits_one(self):
        bad = copy.deepcopy(CONTRACT)
        bad["paths"]["/auth/login"]["post"]["parameters"] = []
        result = self.cli(json.dumps(bad), "-")
        self.assertEqual(result.returncode, 1)
        self.assertIn("X-CSRF-TOKEN", result.stderr)
        self.assertNotIn("PASS", result.stdout)

    def test_cli_bad_reference_exits_one(self):
        bad = copy.deepcopy(CONTRACT)
        bad["components"]["schemas"]["Id"] = {"$ref": "#/missing"}
        result = self.cli(json.dumps(bad), "-")
        self.assertEqual(result.returncode, 1)
        self.assertIn("unresolved $ref", result.stderr)

    def test_cli_duplicate_operation_id_exits_one(self):
        bad = copy.deepcopy(CONTRACT)
        bad["paths"]["/auth/me"]["get"]["operationId"] = "login"
        result = self.cli(json.dumps(bad), "-")
        self.assertEqual(result.returncode, 1)
        self.assertIn("duplicate operationId", result.stderr)

    def test_cli_malformed_json_exits_one_without_traceback(self):
        result = self.cli('{"openapi":', "-")
        self.assertEqual(result.returncode, 1)
        self.assertIn("invalid JSON", result.stderr)
        self.assertNotIn("Traceback", result.stderr)

    def test_cli_missing_file_exits_one(self):
        missing = TOOLS / "does-not-exist-openapi-test.json"
        self.assertFalse(missing.exists())
        result = self.cli(None, str(missing))
        self.assertEqual(result.returncode, 1)
        self.assertNotIn("Traceback", result.stderr)

    def test_cli_usage_exits_two(self):
        result = self.cli(None, "--not-a-real-option")
        self.assertEqual(result.returncode, 2)


if __name__ == "__main__":
    unittest.main(verbosity=2)
