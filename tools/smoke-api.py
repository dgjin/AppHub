#!/usr/bin/env python3
import argparse
from datetime import datetime, timezone
import http.cookiejar
import json
import os
from pathlib import Path
import urllib.error
import urllib.parse
import urllib.request


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, response, code, message, headers, new_url):
        raise RuntimeError("Unexpected API redirect")


def main():
    parser = argparse.ArgumentParser(description="Check the local packaged API without recording credentials or cookies.")
    parser.add_argument("--port", type=int, default=8081)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    password = os.environ.get("APPHUB_BOOTSTRAP_ADMIN_PASSWORD")
    if not password:
        raise SystemExit("APPHUB_BOOTSTRAP_ADMIN_PASSWORD is required")
    username = os.environ.get("APPHUB_BOOTSTRAP_ADMIN_USERNAME", "admin")
    base = f"http://127.0.0.1:{args.port}"
    cookies = http.cookiejar.CookieJar()
    client = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect(),
                                        urllib.request.HTTPCookieProcessor(cookies))
    steps = []

    def request(name, method, path, expected, body=None, headers=None):
        req = urllib.request.Request(base + path, data=body, headers=headers or {}, method=method)
        try:
            response = client.open(req, timeout=15)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            payload = response.read(65536)
            steps.append({"name": name, "method": method, "path": path,
                          "expectedStatus": expected, "actualStatus": response.status})
            if response.status != expected:
                raise RuntimeError(f"{name}: expected {expected}, received {response.status}")
            if not response.headers.get("X-Trace-Id"):
                raise RuntimeError(f"{name}: missing trace ID")
            return json.loads(payload) if payload else None

    report = {"recordedAt": datetime.now(timezone.utc).isoformat(), "baseUrl": base,
              "surface": "packaged-api-http", "steps": steps, "status": "not-passed"}
    try:
        health = request("anonymous health", "GET", "/actuator/health", 200)
        if health.get("status") != "UP" or set(health) - {"status", "groups"}:
            raise RuntimeError("Unexpected health response")
        request("anonymous identity denied", "GET", "/api/v1/auth/me", 401)
        request("login without CSRF denied", "POST", "/api/v1/auth/login", 403,
                b"username=ignored&password=ignored", {"Content-Type": "application/x-www-form-urlencoded"})
        token = request("CSRF bootstrap", "GET", "/api/v1/auth/csrf", 200)
        previous_session = next(cookie.value for cookie in cookies if cookie.name == "APPHUB_SESSION")
        form = urllib.parse.urlencode({"username": username, "password": password}).encode()
        user = request("local login", "POST", "/api/v1/auth/login", 200, form,
                       {"Content-Type": "application/x-www-form-urlencoded", token["headerName"]: token["token"]})
        session = next(cookie for cookie in cookies if cookie.name == "APPHUB_SESSION")
        if session.value == previous_session or not session.has_nonstandard_attr("HttpOnly"):
            raise RuntimeError("Session rotation or HttpOnly check failed")
        if session.get_nonstandard_attr("SameSite", "").lower() != "lax":
            raise RuntimeError("SameSite check failed")
        if set(user) != {"id", "username", "displayName", "globalRole"} or not isinstance(user["id"], str):
            raise RuntimeError("Unexpected identity contract")
        if request("authenticated identity", "GET", "/api/v1/auth/me", 200) != user:
            raise RuntimeError("Identity mismatch")
        request("administrator list", "GET", "/api/v1/admin/users", 200)
        request("logout without CSRF denied", "POST", "/api/v1/auth/logout", 403)
        token = request("relogin CSRF", "GET", "/api/v1/auth/csrf", 200)
        rejected = urllib.parse.urlencode({"username": username, "password": "invalid"}).encode()
        request("failed relogin", "POST", "/api/v1/auth/login", 401, rejected,
                {"Content-Type": "application/x-www-form-urlencoded", token["headerName"]: token["token"]})
        request("identity after failed relogin denied", "GET", "/api/v1/auth/me", 401)
        request("old authenticated cookie replay denied", "GET", "/api/v1/auth/me", 401,
                headers={"Cookie": "APPHUB_SESSION=" + session.value})
        token = request("fresh login CSRF", "GET", "/api/v1/auth/csrf", 200)
        request("fresh login after failure", "POST", "/api/v1/auth/login", 200, form,
                {"Content-Type": "application/x-www-form-urlencoded", token["headerName"]: token["token"]})
        token = request("refreshed CSRF", "GET", "/api/v1/auth/csrf", 200)
        request("logout", "POST", "/api/v1/auth/logout", 204,
                headers={token["headerName"]: token["token"]})
        request("identity after logout denied", "GET", "/api/v1/auth/me", 401)
        report["status"] = "passed"
    finally:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps({"status": report["status"], "checks": len(steps), "surface": report["surface"]}))


if __name__ == "__main__":
    main()
