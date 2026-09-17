import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch


TOOLS = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("linux_packages", TOOLS / "verify-linux-packages.py")
verify = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verify)


class SafetyTests(unittest.TestCase):
    def test_docker_context_and_credentials_do_not_leak_to_cli(self):
        with patch.dict(os.environ, {"DOCKER_CONTEXT": "default", "DOCKER_HOST": "wrong",
                                     "DOCKER_TLS_VERIFY": "1", "APPHUB_DB_PASSWORD": "SECRET",
                                     "MYSQL_PWD": "SECRET"}):
            env = verify.docker_environment()
        self.assertEqual(env["DOCKER_HOST"], verify.HOST)
        for key in ("DOCKER_CONTEXT", "DOCKER_TLS_VERIFY", "APPHUB_DB_PASSWORD", "MYSQL_PWD"):
            self.assertNotIn(key, env)

    def test_failed_command_does_not_disclose_arguments_or_stderr(self):
        result = subprocess.CompletedProcess([], 1, "SECRET", "SECRET")
        with patch.object(verify.subprocess, "run", return_value=result):
            with self.assertRaisesRegex(verify.VerificationError, "^docker-command-failed$"):
                verify.docker("exec", "SECRET", input="SECRET")

    def test_timeout_does_not_disclose_sql(self):
        error = subprocess.TimeoutExpired(["SECRET"], 1, stderr="SECRET")
        with patch.object(verify.subprocess, "run", side_effect=error):
            with self.assertRaisesRegex(verify.VerificationError, "^docker-command-timeout$"):
                verify.docker("exec", input="SECRET")

    def test_mysql_requires_label_and_exact_loopback_binding(self):
        data = {"Config": {"Labels": {"dev.apphub.environment": "isolated-development"}},
                "HostConfig": {"PortBindings": {"3306/tcp": [
                    {"HostIp": "127.0.0.1", "HostPort": "33306"}]}, "NetworkMode": "bridge"},
                "State": {"Running": True}, "Image": "sha256:test"}
        with patch.object(verify, "inspect", return_value=data):
            self.assertTrue(verify.check_mysql()["isolationLabelVerified"])
            data["Config"]["Labels"] = {}
            with self.assertRaises(verify.VerificationError):
                verify.check_mysql()
            data["Config"]["Labels"] = {"dev.apphub.environment": "isolated-development"}
            data["HostConfig"]["PortBindings"]["3306/tcp"][0]["HostIp"] = "0.0.0.0"
            with self.assertRaises(verify.VerificationError):
                verify.check_mysql()

    def test_only_select_grants_are_accepted(self):
        grants = "GRANT USAGE ON *.* TO `example`@`%`\nGRANT SELECT ON `apphub`.* TO `example`@`%`"
        self.assertTrue(verify.select_only_grants(grants, "example"))
        for invalid in (grants.replace("SELECT", "SELECT, INSERT"),
                        grants + "\nGRANT `administrator`@`%` TO `example`@`%`",
                        grants.replace("`apphub`.*", "*.*"),
                        grants + " WITH GRANT OPTION", grants.replace("example", "other")):
            self.assertFalse(verify.select_only_grants(invalid, "example"))

    def test_private_env_permissions_and_endpoint(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "api.env"
            values = {"APPHUB_DB_USERNAME": "example", "APPHUB_DB_PASSWORD": "SECRET",
                      "APPHUB_BOOTSTRAP_ADMIN_PASSWORD": "SECRET"}
            verify.private_env(path, values)
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            self.assertEqual(verify.read_private_env(path), values)
            path.chmod(0o644)
            with self.assertRaises(verify.VerificationError):
                verify.read_private_env(path)
            path.chmod(0o600)
            with path.open("a") as stream:
                stream.write("APPHUB_DB_URL=jdbc:mysql://127.0.0.1:3306/shared\n")
            with self.assertRaises(verify.VerificationError):
                verify.read_private_env(path)

    def test_runtime_refuses_socket_mount_and_bootstrap_password(self):
        data = {"Name": "/temporary-api", "Image": "sha256:test", "Mounts": [],
                "HostConfig": {"NetworkMode": "host", "Privileged": False,
                               "LogConfig": {"Type": "none"}},
                "Config": {"Env": ["APPHUB_API_ADDRESS=127.0.0.1", "APPHUB_API_PORT=8082",
                                   "APPHUB_DB_URL=" + verify.DB_URL, "APPHUB_DB_USERNAME=example",
                                   "APPHUB_DB_PASSWORD=SECRET", "SPRING_FLYWAY_ENABLED=false",
                                   "SPRING_JPA_HIBERNATE_DDL_AUTO=validate"],
                           "Cmd": ["java", "-jar", "/apphub.jar"]}}
        self.assertTrue(verify.runtime_facts(data, "sha256:test", "api")["noSocketMount"])
        for invalid in ("SPRING_FLYWAY_ENABLED=true", "SPRING_JPA_HIBERNATE_DDL_AUTO=update",
                        "APPHUB_DB_URL=jdbc:mysql://127.0.0.1:3306/shared",
                        "SPRING_APPLICATION_JSON=SECRET", "JAVA_TOOL_OPTIONS=SECRET",
                        "APPHUB_RUNNER_DB_PASSWORD=SECRET"):
            data["Config"]["Env"].append(invalid)
            with self.assertRaises(verify.VerificationError):
                verify.runtime_facts(data, "sha256:test", "api")
            data["Config"]["Env"].pop()
        data["Mounts"] = [{"Destination": "/var/run/docker.sock"}]
        with self.assertRaises(verify.VerificationError):
            verify.runtime_facts(data, "sha256:test", "api")
        data["Mounts"] = []
        data["Config"]["Env"].append("APPHUB_BOOTSTRAP_ADMIN_PASSWORD=SECRET")
        with self.assertRaises(verify.VerificationError):
            verify.runtime_facts(data, "sha256:test", "api")

    def test_runtime_refuses_api_credentials_for_runner(self):
        data = {"Name": "/temporary-runner", "Image": "sha256:test", "Mounts": [],
                "HostConfig": {"NetworkMode": "host", "Privileged": False,
                               "LogConfig": {"Type": "none"}},
                "Config": {"Env": ["APPHUB_DB_URL=" + verify.DB_URL,
                                   "APPHUB_RUNNER_DB_USERNAME=example", "APPHUB_RUNNER_DB_PASSWORD=SECRET",
                                   "SPRING_FLYWAY_ENABLED=false", "SPRING_JPA_HIBERNATE_DDL_AUTO=validate",
                                   "SPRING_MAIN_WEB_APPLICATION_TYPE=none"],
                           "Cmd": ["java", "-jar", "/apphub.jar"]}}
        self.assertTrue(verify.runtime_facts(data, "sha256:test", "runner")["apiCredentialsAbsent"])
        data["Config"]["Env"].append("APPHUB_DB_USERNAME=example")
        with self.assertRaisesRegex(verify.VerificationError, "runner-received-api-credentials"):
            verify.runtime_facts(data, "sha256:test", "runner")

    def test_build_input_comparison_rejects_stale_source(self):
        import shutil
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            backend = root / "backend"
            files = ["pom.xml", "mvnw", ".mvn/wrapper/maven-wrapper.properties"]
            for module in ("apphub-core", "apphub-api", "apphub-runner"):
                files.extend([f"{module}/pom.xml", f"{module}/src/main/Application.java"])
            for name in files:
                path = backend / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("current-content")

            def copy(*args):
                source = backend / args[1].split(":/workspace/", 1)[1]
                target = Path(args[2])
                if source.is_dir():
                    shutil.copytree(source, target)
                else:
                    shutil.copy2(source, target)

            good = root / "good"
            good.mkdir()
            with patch.object(verify, "ROOT", root), patch.object(verify, "docker", side_effect=copy):
                facts = verify.build_inputs(good)
                self.assertTrue(facts["matchesCurrentWorkspace"])
                self.assertEqual(facts["fileCount"], len(files))
                for mutation in ("changed", "extra", "missing"):
                    def stale(*args):
                        copy(*args)
                        target = Path(args[2])
                        if args[1].endswith("apphub-api/src"):
                            if mutation == "changed":
                                (target / "main/Application.java").write_text("SECRET")
                            elif mutation == "extra":
                                (target / "main/Extra.java").write_text("SECRET")
                            else:
                                (target / "main/Application.java").unlink()
                    bad = root / mutation
                    bad.mkdir()
                    with patch.object(verify, "docker", side_effect=stale):
                        with self.assertRaises(verify.VerificationError) as error:
                            verify.build_inputs(bad)
                        self.assertNotIn("SECRET", str(error.exception))

    def test_marker_evidence_omits_logs(self):
        text = ("SECRET\nStarting AppHubRunnerApplication v0.1.0-SNAPSHOT using Java 21.0.11\n"
                "HikariPool-1 - Start completed.\nInitialized JPA EntityManagerFactory\n"
                "Started AppHubRunnerApplication in 4.21 seconds\n[ionShutdownHook]")
        result = verify.markers(text, "runner")
        self.assertTrue(result["springBootStarted"])
        self.assertTrue(result["java21Startup"])
        self.assertTrue(result["shutdownHookObserved"])
        self.assertFalse(result["webServerStarted"])
        self.assertNotIn("SECRET", json.dumps(result))
        self.assertFalse(verify.markers("APPLICATION FAILED TO START", "api")["springBootStarted"])

    def test_loopback_socket_evidence_refuses_wildcard(self):
        for address in ("0100007F:1F92", "0000000000000000FFFF00000100007F:1F92"):
            with patch.object(verify, "docker", return_value=subprocess.CompletedProcess([], 0, address + "\n", "")):
                self.assertTrue(verify.loopback_listener("temporary-api")["loopbackOnly"])
        for address in ("00000000:1F92", "", "0100007F:1F92\n00000000:1F92"):
            with patch.object(verify, "docker", return_value=subprocess.CompletedProcess([], 0, address, "")):
                with self.assertRaises(verify.VerificationError):
                    verify.loopback_listener("temporary-api")


if __name__ == "__main__":
    unittest.main()
