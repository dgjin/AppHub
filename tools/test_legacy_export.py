#!/usr/bin/env python3
"""Verifies the legacy export tool is genuinely read-only.

A local mock legacy service records every request it receives, so the test can prove the tool never calls
the routes that rescan, fabricate or expose files, and that it refuses anything off the allowlist.
"""
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import subprocess
import tempfile
import threading
import unittest
import urllib.parse

ROOT = Path(__file__).resolve().parents[1]
TOOL = ROOT / "tools" / "legacy-export.ts"


class MockLegacyService:
    def __init__(self):
        self.requests = []
        recorder = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):  # noqa: N802 - required by BaseHTTPRequestHandler
                recorder.requests.append(("GET", self.path))
                if self.path.startswith("/api/system/info"):
                    self._json({"version": "legacy-1.2.3", "targetDir": "/tmp/legacy"})
                elif self.path.startswith("/api/deployments"):
                    self._json([{"id": "dep-1", "status": "SUCCESS"}, {"id": "dep-2", "status": "FAILED"}])
                elif self.path.startswith("/api/projects/activity"):
                    self._json([{"id": "fabricated"}])
                elif self.path.startswith("/api/projects/file"):
                    self._json({"relativePath": ".env", "content": "SECRET_MARKER"})
                else:
                    self._json([])

            def do_POST(self):  # noqa: N802 - required by BaseHTTPRequestHandler
                recorder.requests.append(("POST", self.path))
                self._json({"success": True})

            def _json(self, payload):
                body = json.dumps(payload).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *_args):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *_exc):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=10)

    @property
    def base_url(self):
        return f"http://127.0.0.1:{self.port}"


class LegacyExportTests(unittest.TestCase):
    def run_tool(self, *arguments):
        return subprocess.run(
            ["node", str(TOOL), *arguments], cwd=ROOT, capture_output=True, text=True, timeout=120)

    def test_exports_only_side_effect_free_endpoints_and_records_gaps(self):
        with MockLegacyService() as legacy, tempfile.TemporaryDirectory() as output:
            result = self.run_tool("--base-url", legacy.base_url, "--out", output)
            self.assertEqual(result.returncode, 0, result.stderr)
            manifest = json.loads((Path(output) / "legacy-export-manifest.json").read_text())
            payload = json.loads((Path(output) / "legacy-export.json").read_text())

            self.assertTrue(manifest["readOnly"])
            self.assertEqual(manifest["methodsUsed"], ["GET"])
            paths = [endpoint["path"] for endpoint in manifest["endpoints"]]
            self.assertEqual(paths, ["/api/system/info", "/api/deployments"])
            for endpoint in manifest["endpoints"]:
                self.assertEqual(endpoint["status"], 200)
                self.assertRegex(endpoint["sha256"], r"^[a-f0-9]{64}$")
                self.assertFalse(endpoint["truncated"])
            self.assertEqual(manifest["endpoints"][1]["itemCount"], 2)
            self.assertIn("version", manifest["endpoints"][0]["topLevelKeys"])
            self.assertEqual(payload["payloads"]["/api/system/info"]["version"], "legacy-1.2.3")
            self.assertEqual(len(payload["payloads"]["/api/deployments"]), 2)

            reasons = {entry["path"]: entry["reason"] for entry in manifest["refusedPaths"]}
            self.assertIn("/api/projects", reasons)
            self.assertIn("seed", reasons["/api/projects"])
            self.assertIn("/api/projects/activity", reasons)
            self.assertIn("/api/projects/file", reasons)
            self.assertTrue(any(gap["area"] == "project inventory" for gap in manifest["gaps"]))

            # The decisive check: the mutating and secret-exposing routes were never requested.
            requested = [path for _method, path in legacy.requests]
            self.assertEqual([path for path in requested if path.startswith("/api/projects")], [],
                             f"mutating project routes must never be requested: {requested}")
            self.assertTrue(all(method == "GET" for method, _ in legacy.requests), legacy.requests)

    def test_refuses_non_loopback_and_off_allowlist_targets(self):
        with tempfile.TemporaryDirectory() as output:
            external = self.run_tool("--base-url", "http://example.invalid:3000", "--out", output)
            self.assertEqual(external.returncode, 1)
            self.assertIn("non-loopback", external.stderr)

            credentials = self.run_tool("--base-url", "http://user:secret@127.0.0.1:3000", "--out", output)
            self.assertEqual(credentials.returncode, 1)
            self.assertNotIn("secret", credentials.stderr)

        with MockLegacyService() as legacy, tempfile.TemporaryDirectory() as output:
            for target in ("/api/projects", "/api/projects/activity", "/api/projects/file",
                           "/api/terminal/exec", "/api/not-a-route"):
                refused = self.run_tool("--base-url", legacy.base_url, "--out", output,
                                        "--endpoint", target)
                self.assertEqual(refused.returncode, 1, target)
                self.assertIn("Refusing", refused.stderr)
            self.assertEqual(legacy.requests, [])
            self.assertFalse(list(Path(output).iterdir()))

    def test_exports_one_operator_supplied_project_read_only(self):
        with MockLegacyService() as legacy, tempfile.TemporaryDirectory() as output:
            result = self.run_tool("--base-url", legacy.base_url, "--out", output,
                                   "--endpoint", "/api/projects/logs?path=/tmp/legacy/app")
            self.assertEqual(result.returncode, 0, result.stderr)
            manifest = json.loads((Path(output) / "legacy-export-manifest.json").read_text())
            self.assertEqual([endpoint["path"] for endpoint in manifest["endpoints"]], ["/api/projects/logs"])
            recorded = urllib.parse.urlsplit(manifest["endpoints"][0]["url"])
            self.assertEqual(urllib.parse.parse_qs(recorded.query), {"path": ["/tmp/legacy/app"]})
            self.assertTrue(all(method == "GET" for method, _ in legacy.requests))

    def test_rejects_extra_query_parameters_on_allowlisted_paths(self):
        with MockLegacyService() as legacy, tempfile.TemporaryDirectory() as output:
            result = self.run_tool("--base-url", legacy.base_url, "--out", output,
                                   "--endpoint", "/api/system/info?dir=/etc")
            self.assertEqual(result.returncode, 1)
            self.assertIn("query parameters", result.stderr)
            self.assertEqual(legacy.requests, [])


if __name__ == "__main__":
    unittest.main()
