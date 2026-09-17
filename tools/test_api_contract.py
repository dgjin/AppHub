import importlib.util
import json
from pathlib import Path
import unittest

from jsonschema import Draft202012Validator, FormatChecker, ValidationError


TOOLS = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("api_contract", TOOLS / "verify-api-contract.py")
verify = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verify)
DOCUMENT = json.loads(verify.CONTRACT.read_text())


class PayloadTests(unittest.TestCase):
    def validate(self, value, path="/auth/me", method="GET", status=200, media="application/json"):
        return verify.validate_response(DOCUMENT, path, method, status, {"Content-Type": media}, json.dumps(value).encode())

    def test_user_response_matches_contract(self):
        user = {"id": "1", "username": "admin", "displayName": "Admin", "globalRole": "ADMIN"}
        self.assertEqual(self.validate(user), user)

    def test_invalid_user_payloads_are_rejected_without_disclosing_values(self):
        user = {"id": "1", "username": "admin", "displayName": "Admin", "globalRole": "ADMIN"}
        for mutation in ({"id": 1}, {"globalRole": "SUPERADMIN"}, {"password": "SECRET"}):
            with self.subTest(mutation=mutation), self.assertRaisesRegex(verify.ContractFailure, "^response-schema-mismatch$"):
                self.validate({**user, **mutation})
        del user["username"]
        with self.assertRaises(verify.ContractFailure):
            self.validate(user)

    def test_page_allof_and_closed_fields_are_validated(self):
        page = {"items": [], "page": 0, "size": 20, "total": 0}
        self.assertEqual(self.validate(page, "/admin/users"), page)
        for changed in ({"page": -1}, {"size": 101}, {"extra": "SECRET"}):
            with self.assertRaises(verify.ContractFailure):
                self.validate({**page, **changed}, "/admin/users")

    def test_problem_details_require_trace_and_no_internal_fields(self):
        problem = {"type": "urn:apphub:problem:unauthenticated", "title": "Unauthorized", "status": 401,
                   "detail": "Authentication required.", "instance": "/api/v1/auth/me", "code": "UNAUTHENTICATED",
                   "traceId": "925ebc0a-30b8-4c37-8c02-2546a90f7b51"}
        self.validate(problem, status=401, media="application/problem+json")
        for changed in ({"traceId": "invalid"}, {"stack": "SECRET"}, {"instance": "/api/v1/auth/me?password=SECRET"}):
            with self.assertRaises(verify.ContractFailure):
                self.validate({**problem, **changed}, status=401, media="application/problem+json")

    def test_unknown_status_and_media_type_are_rejected(self):
        with self.assertRaisesRegex(verify.ContractFailure, "undeclared-response-status"):
            self.validate({}, status=201)
        with self.assertRaisesRegex(verify.ContractFailure, "undeclared-response-media-type"):
            self.validate({}, media="text/html")

    def test_no_content_must_have_empty_body(self):
        self.assertIsNone(verify.validate_response(DOCUMENT, "/auth/logout", "POST", 204, {}, b""))
        with self.assertRaisesRegex(verify.ContractFailure, "nonempty-no-content-response"):
            verify.validate_response(DOCUMENT, "/auth/logout", "POST", 204, {}, b"SECRET")

    def test_invalid_account_etag_is_rejected(self):
        user = {"id": "1", "username": "test", "displayName": "Test", "globalRole": "USER",
                "enabled": False, "version": 1, "createdAt": "2026-09-13T00:00:00Z"}
        headers = {"Content-Type": "application/json", "ETag": 'W/"1"'}
        with self.assertRaisesRegex(verify.ContractFailure, "response-header-schema-mismatch"):
            verify.validate_response(DOCUMENT, "/admin/users/{userId}", "PUT", 200, headers, json.dumps(user).encode())

    def test_redirect_is_rejected(self):
        with self.assertRaisesRegex(verify.ContractFailure, "unexpected-redirect"):
            verify.NoRedirect().redirect_request(None, None, 302, "Found", {}, "https://invalid.example/")

    def test_all_p1_unavailable_payloads_match_declared_503(self):
        for path, method in (("/auth/csrf", "GET"), ("/auth/login", "POST"),
                             ("/auth/logout", "POST"), ("/auth/me", "GET"),
                             ("/admin/users", "GET"), ("/admin/users", "POST"),
                             ("/admin/users/{userId}", "PUT")):
            problem = {"type": "urn:apphub:problem:service_unavailable", "title": "Service Unavailable",
                       "status": 503, "detail": "Service temporarily unavailable.",
                       "instance": "/api/v1" + path.replace("{userId}", "1"),
                       "code": "SERVICE_UNAVAILABLE", "traceId": "925ebc0a-30b8-4c37-8c02-2546a90f7b51"}
            with self.subTest(path=path, method=method):
                self.assertEqual(self.validate(problem, path, method, 503, "application/problem+json"), problem)
                with self.assertRaisesRegex(verify.ContractFailure, "response-schema-mismatch"):
                    self.validate({**problem, "code": "SERVICE_UNAVAILABLE_TYPO"},
                                  path, method, 503, "application/problem+json")

    def test_request_failed_fallback_payload_and_enum_mutations(self):
        for path, method in (("/admin/users", "GET"), ("/admin/users", "POST"),
                             ("/admin/users/{userId}", "PUT")):
            problem = {"type": "urn:apphub:problem:request_failed", "title": "Internal Server Error",
                       "status": 500, "detail": "The request could not be completed.",
                       "instance": "/api/v1" + path.replace("{userId}", "1"),
                       "code": "REQUEST_FAILED", "traceId": "925ebc0a-30b8-4c37-8c02-2546a90f7b51"}
            with self.subTest(path=path, method=method):
                self.assertEqual(self.validate(problem, path, method, 500, "application/problem+json"), problem)
                for code in ("REQUEST_FAILED_TYPO", None):
                    with self.subTest(code=code), self.assertRaisesRegex(verify.ContractFailure, "response-schema-mismatch"):
                        self.validate({**problem, "code": code}, path, method, 500, "application/problem+json")


class JobPayloadTests(unittest.TestCase):
    """Synthetic payloads against the frozen schema, not future-stage runtime tests."""

    TYPES = ("SCAN", "COMMAND", "SERVICE", "STOP", "CLEANUP", "DEPLOY", "ROLLBACK", "HEALTH_CHECK")
    ID_FIELDS = ("id", "rootId", "projectId", "targetId", "scriptId", "scriptVersionId",
                 "buildScriptVersionId", "startScriptVersionId", "configVersionId", "cleanupPlanId", "requestedBy")

    @classmethod
    def setUpClass(cls):
        Draft202012Validator.check_schema(DOCUMENT["components"]["schemas"]["Job"])
        cls.validator = Draft202012Validator(
            {"$ref": "#/components/schemas/Job", "components": DOCUMENT["components"]},
            format_checker=FormatChecker())

    def job(self, kind):
        value = {"id": "42", "rootId": "1", "projectId": None if kind == "SCAN" else "2",
                 "targetId": None, "type": kind, "status": "QUEUED", "scriptId": None,
                 "scriptVersionId": None, "buildScriptVersionId": None, "startScriptVersionId": None,
                 "configVersionId": None, "cleanupPlanId": None, "requestedBy": "3",
                 "requestedAt": "2026-01-01T00:00:00Z", "startedAt": None, "finishedAt": None,
                 "exitCode": None, "errorCode": None, "traceId": "925ebc0a-30b8-4c37-8c02-2546a90f7b51",
                 "cancelRequested": False, "cleanupResult": None}
        if kind in {"COMMAND", "SERVICE"}:
            value.update(scriptId="17", scriptVersionId="23")
        if kind in {"DEPLOY", "ROLLBACK", "HEALTH_CHECK"}:
            value["targetId"] = "4"
        if kind in {"DEPLOY", "ROLLBACK"}:
            value.update(buildScriptVersionId="24", startScriptVersionId="25", configVersionId="31")
        if kind == "CLEANUP":
            value["cleanupPlanId"] = "32"
        return value

    def reject_reference_mutations(self, kinds, fields):
        for kind in kinds:
            for field in fields:
                value = self.job(kind)
                value[field] = {"items": [], "removedBytes": 0} if field == "cleanupResult" else "99"
                with self.subTest(kind=kind, field=field), self.assertRaises(ValidationError):
                    self.validator.validate(value)

    def test_valid_scan_deploy_command_and_other_frozen_job_types(self):
        for kind in self.TYPES:
            with self.subTest(kind=kind):
                self.validator.validate(self.job(kind))

    def test_scan_rejects_all_non_root_reference_mutations(self):
        self.reject_reference_mutations(("SCAN",), (
            "projectId", "targetId", "scriptId", "scriptVersionId", "buildScriptVersionId",
            "startScriptVersionId", "configVersionId", "cleanupPlanId", "cleanupResult"))

    def test_non_execution_jobs_reject_script_references(self):
        self.reject_reference_mutations(
            (kind for kind in self.TYPES if kind not in {"COMMAND", "SERVICE"}),
            ("scriptId", "scriptVersionId"))

    def test_non_deployment_jobs_reject_build_and_start_versions(self):
        self.reject_reference_mutations(
            (kind for kind in self.TYPES if kind not in {"DEPLOY", "ROLLBACK"}),
            ("buildScriptVersionId", "startScriptVersionId"))

    def test_unrelated_config_and_target_references_are_rejected(self):
        self.reject_reference_mutations(("SCAN", "HEALTH_CHECK", "STOP", "CLEANUP"), ("configVersionId",))
        self.reject_reference_mutations(("SCAN", "COMMAND", "SERVICE", "CLEANUP"), ("targetId",))

    def test_non_cleanup_jobs_reject_cleanup_plan_and_result(self):
        self.reject_reference_mutations(
            (kind for kind in self.TYPES if kind != "CLEANUP"), ("cleanupPlanId", "cleanupResult"))

    def test_required_ids_cannot_be_null_and_reference_keys_cannot_be_omitted(self):
        for kind in self.TYPES:
            for field in self.ID_FIELDS:
                value = self.job(kind)
                with self.subTest(kind=kind, field=field, mutation="missing"):
                    del value[field]
                    with self.assertRaises(ValidationError):
                        self.validator.validate(value)
                value = self.job(kind)
                if value[field] is not None:
                    with self.subTest(kind=kind, field=field, mutation="null"):
                        value[field] = None
                        with self.assertRaises(ValidationError):
                            self.validator.validate(value)

    def test_command_and_service_allow_optional_config(self):
        for kind in ("COMMAND", "SERVICE"):
            for config in (None, "31"):
                with self.subTest(kind=kind, config=config):
                    self.validator.validate({**self.job(kind), "configVersionId": config})

    def test_stop_allows_ordinary_or_deployed_instance_target(self):
        for target in (None, "4"):
            with self.subTest(target=target):
                self.validator.validate({**self.job("STOP"), "targetId": target})

    def test_cleanup_allows_pending_or_observed_result(self):
        for result in (None, {"items": [], "removedBytes": 0}):
            with self.subTest(result=result):
                self.validator.validate({**self.job("CLEANUP"), "cleanupResult": result})

    def test_switching_job_type_cannot_reuse_unrelated_pinned_references(self):
        for source, destination in (("SCAN", "COMMAND"), ("COMMAND", "DEPLOY"),
                                    ("DEPLOY", "COMMAND"), ("DEPLOY", "HEALTH_CHECK"),
                                    ("CLEANUP", "STOP")):
            with self.subTest(source=source, destination=destination), self.assertRaises(ValidationError):
                self.validator.validate({**self.job(source), "type": destination})


class EventPayloadTests(unittest.TestCase):
    def test_sse_wire_and_data_json_have_separate_schemas(self):
        media = DOCUMENT["paths"]["/jobs/{jobId}/events"]["get"]["responses"]["200"]["content"]["text/event-stream"]
        wire = Draft202012Validator(media["schema"])
        data = Draft202012Validator(
            {**media["x-event-data-schema"], "components": DOCUMENT["components"]},
            format_checker=FormatChecker())
        frame = media["example"]
        event = json.loads(next(line.removeprefix("data: ") for line in frame.splitlines() if line.startswith("data: ")))
        wire.validate(frame)
        data.validate(event)
        with self.assertRaises(ValidationError):
            wire.validate(event)
        with self.assertRaises(ValidationError):
            data.validate(frame)
        with self.assertRaises(ValidationError):
            data.validate({**event, "status": "NOT_A_STATUS"})


if __name__ == "__main__":
    unittest.main()
