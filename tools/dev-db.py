#!/usr/bin/env python3
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import time


ROOT = Path(__file__).resolve().parents[1]
LOCAL = ROOT / ".local"
HOST = f"unix://{Path.home()}/.colima/apphub/docker.sock"
NAME = "apphub-dev-mysql"
LABEL = "dev.apphub.environment"
ENV = {key: value for key, value in os.environ.items() if not key.startswith("DOCKER_")}
ENV["DOCKER_HOST"] = HOST


def docker(*args, **kwargs):
    return subprocess.run(["docker", *args], env=ENV, check=True, **kwargs)


def main():
    LOCAL.mkdir(mode=0o700, exist_ok=True)
    if LOCAL.is_symlink() or LOCAL.stat().st_mode & 0o077:
        raise SystemExit(".local must be an owner-only real directory")
    credentials = LOCAL / "mysql.env"
    existing = docker("ps", "-a", "--filter", f"name=^/{NAME}$", "--format", "{{.ID}}", capture_output=True, text=True).stdout.strip()
    if existing:
        data = json.loads(docker("inspect", NAME, capture_output=True, text=True).stdout)[0]
        if data["Config"]["Labels"].get(LABEL) != "isolated-development":
            raise SystemExit("Refusing to reuse an unrecognized container")
        if not credentials.is_file():
            raise SystemExit("Existing database credentials are missing; no reset attempted")
        docker("start", NAME, stdout=subprocess.DEVNULL)
    else:
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 33306))
        volumes = docker("volume", "ls", "--filter", "name=^apphub-dev-mysql-data$", "-q", capture_output=True, text=True).stdout.strip()
        if volumes:
            raise SystemExit("Existing database volume requires explicit recovery; refusing reinitialization")
        if not credentials.exists():
            password = secrets.token_urlsafe(36)
            root_password = secrets.token_urlsafe(36)
            with open(credentials, "x", opener=lambda path, flags: os.open(path, flags, 0o600)) as output:
                output.write(f"MYSQL_DATABASE=apphub\nMYSQL_USER=apphub_api\nMYSQL_PASSWORD={password}\nMYSQL_ROOT_PASSWORD={root_password}\n")
            with open(LOCAL / "api.env", "x", opener=lambda path, flags: os.open(path, flags, 0o600)) as output:
                output.write(f"APPHUB_DB_USERNAME=apphub_api\nAPPHUB_DB_PASSWORD={password}\nAPPHUB_BOOTSTRAP_ADMIN_PASSWORD={secrets.token_urlsafe(36)}\n")
        docker("volume", "create", "--label", f"{LABEL}=isolated-development", "apphub-dev-mysql-data", stdout=subprocess.DEVNULL)
        docker("run", "-d", "--name", NAME, "--label", f"{LABEL}=isolated-development",
               "--publish", "127.0.0.1:33306:3306", "--env-file", str(credentials),
               "--mount", "type=volume,source=apphub-dev-mysql-data,target=/var/lib/mysql",
               "--health-cmd", "mysqladmin ping --silent", "--health-interval", "2s", "--health-timeout", "2s", "--health-retries", "60",
               "mysql:8.4", "--default-time-zone=+00:00", stdout=subprocess.DEVNULL)
    for _ in range(60):
        data = json.loads(docker("inspect", NAME, capture_output=True, text=True).stdout)[0]
        if data["State"].get("Health", {}).get("Status") == "healthy":
            print("Isolated MySQL is healthy at 127.0.0.1:33306; private credentials are in .local/api.env.")
            return
        if not data["State"]["Running"]:
            raise SystemExit("MySQL exited; inspect its logs without exposing credentials")
        time.sleep(2)
    raise SystemExit("MySQL did not become healthy within 120 seconds")


if __name__ == "__main__":
    main()
