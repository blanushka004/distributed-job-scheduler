#!/usr/bin/env python3
"""Install and manage a project-local Apple Silicon development stack."""

import argparse
import json
import os
from pathlib import Path
import platform
import shutil
import signal
import subprocess
import sys
import time
from urllib.request import urlopen
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
LOCAL = ROOT / ".local/mac"
TOOLS = LOCAL / "tools"
LOGS = LOCAL / "logs"
DATA = LOCAL / "postgres"
VERSION = "1.0.0"
JAR = ROOT / f"target/job-scheduler-{VERSION}.jar"
JAVA = TOOLS / "java/bin/java"
MAVEN = TOOLS / "maven/bin/mvn"
NODE = TOOLS / "node/bin/node"
NPM = TOOLS / "node/bin/npm"
PGCTL = TOOLS / "pg/bin/pg_ctl"
PYTHON = TOOLS / "verification/bin/python"
PG_PORT = 55432
DATABASE_ENV = {
    "DB_URL": f"jdbc:postgresql://127.0.0.1:{PG_PORT}/scheduler",
    "DB_USER": "scheduler",
    "DB_PASSWORD": "",
    "SERVER_PORT": "8080",
    "BIND_ADDRESS": "127.0.0.1",
}
ENV = {**os.environ, **DATABASE_ENV, "JAVA_HOME": str(JAVA.parent.parent),
       "PATH": f"{NODE.parent}:{os.environ.get('PATH', '')}"}


def run(*args, **options):
    return subprocess.run(args, check=True, env=ENV, **options)


def download(url, path):
    if not path.exists():
        path.parent.mkdir(parents=True, exist_ok=True)
        partial = path.with_suffix(".part")
        run("curl", "--fail", "--location", "--silent", "--show-error", "--retry", "2",
            "--output", partial, url)
        partial.replace(path)


def unpack(name, binary, url, *, strip=1, zip_member=None):
    if binary.is_file():
        return
    archive = LOCAL / "downloads" / url.rsplit("/", 1)[-1]
    print(f"Installing {name} in {TOOLS}", flush=True)
    download(url, archive)
    destination = TOOLS / name
    temporary = TOOLS / f"{name}.partial"
    if temporary.exists():
        shutil.rmtree(temporary)
    temporary.mkdir(parents=True)
    if zip_member:
        with ZipFile(archive) as package, package.open(zip_member) as payload:
            run("tar", "-xJf", "-", "-C", temporary, input=payload.read())
    else:
        run("tar", "-xf", archive, "-C", temporary, "--strip-components", str(strip))
    temporary.replace(destination)
    if not binary.is_file():
        raise RuntimeError(f"Missing {binary} after installation")


def setup():
    if platform.system() != "Darwin" or platform.machine() != "arm64":
        raise RuntimeError("This installer targets Apple Silicon macOS. Use the README for other platforms.")
    unpack("java", JAVA, "https://cdn.azul.com/zulu/bin/zulu21.40.17-ca-jdk21.0.6-macosx_aarch64.tar.gz")
    unpack("maven", MAVEN, "https://repo.maven.apache.org/maven2/org/apache/maven/"
           "apache-maven/3.9.9/apache-maven-3.9.9-bin.tar.gz")
    unpack("node", NODE, "https://nodejs.org/dist/v22.21.1/node-v22.21.1-darwin-arm64.tar.gz")
    unpack("pg", PGCTL, "https://repo.maven.apache.org/maven2/io/zonky/test/postgres/"
           "embedded-postgres-binaries-darwin-arm64v8/16.4.0/"
           "embedded-postgres-binaries-darwin-arm64v8-16.4.0.jar",
           strip=0, zip_member="postgres-darwin-arm_64.txz")
    if not PYTHON.is_file():
        run(sys.executable, "-m", "venv", PYTHON.parent.parent)
    run(PYTHON, "-m", "pip", "install", "-r", ROOT / "scripts/requirements.txt")
    run(MAVEN, "-B", "package", cwd=ROOT)
    run(NPM, "ci", cwd=ROOT / "dashboard")
    run(NPM, "run", "build", cwd=ROOT / "dashboard")


def postgres_up():
    return DATA.is_dir() and subprocess.run(
        [PGCTL, "-D", DATA, "status"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL
    ).returncode == 0


def ensure_database(name):
    code = """
import sys
import psycopg
from psycopg import sql
port, name = sys.argv[1:]
with psycopg.connect(host="127.0.0.1", port=int(port), user="scheduler",
                     dbname="postgres", autocommit=True) as conn:
    if conn.execute("SELECT 1 FROM pg_database WHERE datname = %s", (name,)).fetchone() is None:
        conn.execute(sql.SQL("CREATE DATABASE {}").format(sql.Identifier(name)))
"""
    run(PYTHON, "-c", code, str(PG_PORT), name)


def start_postgres():
    LOGS.mkdir(parents=True, exist_ok=True)
    if not (DATA / "PG_VERSION").exists():
        run(PGCTL.parent / "initdb", "-D", DATA, "-U", "scheduler",
            "-A", "trust", "--no-locale", "--encoding=UTF8")
    if not postgres_up():
        run(PGCTL, "-D", DATA, "-l", LOGS / "postgres.log",
            "-o", f"-h 127.0.0.1 -p {PG_PORT}", "-w", "start")


def pid_for(role):
    path = LOGS / f"{role}.pid"
    if not path.exists():
        return None
    pid = int(path.read_text())
    process = subprocess.run(["ps", "-p", str(pid), "-o", "stat=", "-o", "command="],
                             capture_output=True, text=True)
    command = process.stdout.strip()
    if not command or command.startswith("Z"):
        return None
    expected = str(NODE if role == "dashboard" else JAVA)
    return pid if expected in command else None


def launch(role, cmd, cwd=ROOT):
    if pid_for(role):
        return
    with (LOGS / f"{role}.log").open("a") as output:
        process = subprocess.Popen(cmd, cwd=cwd, env=ENV, stdin=subprocess.DEVNULL, stdout=output,
                                   stderr=subprocess.STDOUT, start_new_session=True)
    (LOGS / f"{role}.pid").write_text(str(process.pid))


ROLES = ("api", "scheduler-a", "scheduler-b", "worker-a", "worker-b", "dashboard")
DASHBOARD = "http://127.0.0.1:5173"


def read_json(url):
    with urlopen(url, timeout=3) as response:
        return json.load(response)


def start():
    if not all(path.exists() for path in (JAVA, NODE, PGCTL, PYTHON, JAR, ROOT / "dashboard/node_modules/vite/bin/vite.js")):
        setup()
    start_postgres()
    ensure_database("scheduler")
    command = [JAVA, "-jar", JAR]
    headless = ["--spring.main.web-application-type=none"]
    launch("api", command)
    for suffix in ("a", "b"):
        launch(f"scheduler-{suffix}", [*command, *headless, "--scheduler.enabled=true"])
        launch(f"worker-{suffix}", [*command, *headless, "--worker.enabled=true",
                                     f"--worker.id=mac-worker-{suffix}"])
    launch("dashboard", [NODE, "node_modules/vite/bin/vite.js", "--host", "127.0.0.1",
                          "--strictPort"], ROOT / "dashboard")
    for _ in range(50):
        try:
            if all(pid_for(role) for role in ROLES):
                read_json(f"{DASHBOARD}/api/schedules")
                print(f"Dashboard running at {DASHBOARD}")
                return
        except (OSError, ValueError):
            pass
        time.sleep(0.4)
    raise RuntimeError(f"Stack did not become ready. See {LOGS}")


def stop():
    processes = {role: pid for role in ROLES if (pid := pid_for(role))}
    for pid in processes.values():
        os.kill(pid, signal.SIGTERM)
    for _ in range(40):
        if not any(pid_for(role) for role in processes):
            break
        time.sleep(0.25)
    if postgres_up():
        run(PGCTL, "-D", DATA, "-m", "fast", "-w", "stop")


def status():
    print(f"PostgreSQL: {'running' if postgres_up() else 'stopped'}")
    for role in ROLES:
        pid = pid_for(role)
        print(f"{role}: PID {pid}" if pid else f"{role}: stopped")
    try:
        read_json(f"{DASHBOARD}/api/schedules")
        print(f"Dashboard and API responding at {DASHBOARD}")
    except (OSError, ValueError):
        print("Dashboard or API unavailable")


def verify(jobs):
    if not all(path.exists() for path in (PGCTL, PYTHON, JAR)):
        setup()
    start_postgres()
    db = f"verify_{time.time_ns()}"
    ensure_database(db)
    verify_env = {**ENV, "DB_URL": f"jdbc:postgresql://127.0.0.1:{PG_PORT}/{db}"}
    subprocess.run([PYTHON, ROOT / "scripts/verify.py", "--java", JAVA, "--jobs", str(jobs)],
                   check=True, env=verify_env, cwd=ROOT)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("setup", "start", "status", "stop", "verify"))
    parser.add_argument("--jobs", type=int, default=1000, help="Number of jobs for verify")
    options = parser.parse_args()
    if options.action == "verify":
        verify(options.jobs)
    else:
        globals()[options.action]()


if __name__ == "__main__":
    main()
