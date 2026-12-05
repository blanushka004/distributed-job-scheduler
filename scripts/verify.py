#!/usr/bin/env python3
"""Run the integration demo against a dedicated, empty PostgreSQL database."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
import json
import math
import os
from pathlib import Path
import signal
import subprocess
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

import psycopg
from psycopg.conninfo import make_conninfo

ROOT = Path(__file__).resolve().parents[1]
JAR = ROOT / "target/job-scheduler-1.0.0.jar"


def check(condition, message):
    if not condition:
        raise AssertionError(message)


def wait_for(read, predicate=bool, timeout=45):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        value = read()
        if predicate(value):
            return value
        time.sleep(0.08)
    raise TimeoutError(f"Condition was not reached. Last observation: {value!r}")


def as_datetime(value):
    return datetime.fromisoformat(value)


def at_offset(seconds):
    return (datetime.now(timezone.utc) + timedelta(seconds=seconds)).isoformat()


class Demo:
    def __init__(self, logs, args):
        self.logs = Path(logs)
        self.args = args
        self.processes = []
        self.api_base = f"http://127.0.0.1:{args.port}/api"
        jdbc = os.environ.get("DB_URL", "jdbc:postgresql://127.0.0.1:5432/scheduler")
        self.db = psycopg.connect(make_conninfo(jdbc.removeprefix("jdbc:"),
            user=os.environ.get("DB_USER", "scheduler"),
            password=os.environ.get("DB_PASSWORD", "scheduler")), autocommit=True)

    def sql(self, query, params=None):
        return self.db.execute(query, params).fetchall()

    def api(self, path, body=None, method=None, key=None):
        data = json.dumps(body).encode() if body is not None else None
        headers = {"Content-Type": "application/json"}
        if key is not None:
            headers["Idempotency-Key"] = key
        req = Request(self.api_base + path, data, headers, method=method)
        with urlopen(req, timeout=5) as response:
            return json.load(response) if response.status != 204 else None

    def launch(self, name, *arguments):
        env = {**os.environ, "SERVER_PORT": str(self.args.port)}
        path = self.logs / f"{name}.log"
        with path.open("w") as output:
            proc = subprocess.Popen([self.args.java, "-jar", str(JAR), *arguments], env=env,
                                    stdout=output, stderr=subprocess.STDOUT)
        self.processes.append(proc)

        def ready():
            content = path.read_text()
            if proc.poll() is not None:
                raise RuntimeError(f"{name} stopped during startup\n{content}")
            return "Started Application" in content

        wait_for(ready)
        return proc

    def scheduler(self, name):
        return self.launch(name, "--spring.main.web-application-type=none", "--scheduler.enabled=true")

    def worker(self, name, gate=None):
        args = ["--spring.main.web-application-type=none", "--worker.enabled=true",
                f"--worker.id={name}", "--worker.lease-ms=2200", "--worker.heartbeat-ms=400"]
        if gate:
            args.append(f"--worker.demo-gate={gate}")
        return self.launch(name, *args)

    def stop(self, proc):
        if proc.poll() is None:
            proc.send_signal(signal.SIGCONT)
            proc.terminate()
            try:
                proc.wait(timeout=8)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()

    def cleanup(self):
        for proc in reversed(self.processes):
            self.stop(proc)
        self.db.close()

    def schedule(self, name, *, handler="statement", payload=None, **timing):
        return self.api("/schedules", {
            "name": name, "handler": handler,
            "payload": {"accountId": "AC-DEMO", "openingBalance": 10,
                        "entries": [{"description": "Payment", "amount": 0.25}]} if payload is None else payload,
            **timing
        })["id"]

    def trigger(self, schedule):
        return self.api(f"/schedules/{schedule}/runs", method="POST")["id"]

    def detail(self, run):
        return self.api(f"/runs/{run}")

    def until_run(self, run, predicate):
        return wait_for(lambda: self.detail(run), predicate)

    def events(self, detail, token, kind):
        return any(event["token"] == token and event["event_type"] == kind for event in detail["events"])

    def run(self):
        self.launch("api")
        try:
            self.api("/schedules")
        except URLError as error:
            raise RuntimeError("API is unavailable") from error
        check(self.sql("SELECT count(*) FROM schedules")[0][0] == 0, "Verification needs an empty database")

        gate_a, gate_b = self.logs / "release-a", self.logs / "release-b"
        worker_a = self.worker("worker-a", gate_a)
        schedule = self.schedule("Stale completion demo", at=at_offset(-1))
        run = self.trigger(schedule)
        self.until_run(run, lambda detail: self.events(detail, 1, "READY_TO_COMMIT"))
        self.worker("worker-b", gate_b)
        worker_a.send_signal(signal.SIGSTOP)
        self.until_run(run, lambda detail: self.events(detail, 2, "READY_TO_COMMIT"))
        worker_a.send_signal(signal.SIGCONT)
        gate_a.touch()
        snapshot = self.until_run(run, lambda detail: self.events(detail, 1, "STALE_COMPLETION_REJECTED"))
        check(snapshot["status"] == "RUNNING" and snapshot["worker_id"] == "worker-b" and snapshot["result"] is None,
              "A's stale completion changed B's claim or saved a result")
        check([attempt["status"] for attempt in snapshot["attempts"]] == ["EXPIRED", "RUNNING"],
              "Expected A to remain expired with B as the only current attempt")
        gate_b.touch()
        result = self.until_run(run, lambda detail: detail["status"] == "SUCCEEDED")["result"]
        check(result["attempt_token"] == 2 and result["body"]["closingBalance"] == 10.25,
              "B did not commit the expected statement")
        check(self.sql("SELECT count(*) FROM results WHERE run_id = %s", (run,)) == [(1,)],
              "Stale-worker run has an incorrect result count")
        print(f"Stale worker: run {run}, attempt 1 rejected while worker-b held attempt 2, one committed result", flush=True)

        # Stop the existing workers so the targeted crash worker claims the next run.
        for process in self.processes[1:]:
            self.stop(process)
        crash_worker = self.worker("crash-worker", self.logs / "never-release")
        crash_run = self.trigger(schedule)
        self.until_run(crash_run, lambda value: self.events(value, 1, "READY_TO_COMMIT"))
        busy_gate = self.logs / "release-busy-worker"
        self.worker("recovery-worker", busy_gate)
        busy_run = self.trigger(schedule)
        self.until_run(busy_run, lambda value: self.events(value, 1, "READY_TO_COMMIT"))
        detail = self.detail(crash_run)
        fired = datetime.now(timezone.utc)
        crash_worker.kill()
        crash_worker.wait()
        expired = self.until_run(crash_run, lambda value: value["status"] == "RETRY_WAIT")
        check(self.detail(busy_run)["status"] == "RUNNING", "Expected the recovery worker to still be occupied")
        check(expired["attempts"][0]["status"] == "EXPIRED", "Busy worker did not record expiry")
        busy_gate.touch()
        recovered = self.until_run(crash_run, lambda detail: detail["status"] == "SUCCEEDED")
        check([att["status"] for att in recovered["attempts"]] == ["EXPIRED", "SUCCEEDED"], "Crash did not recover")
        takeover = as_datetime(recovered["attempts"][1]["started_at"])
        print(f"Crash recovery: {(takeover - fired).total_seconds():.3f}s from kill to takeover, "
              f"{(takeover - as_datetime(detail['lease_until'])).total_seconds():.3f}s after last observed lease deadline", flush=True)

        print("Recovery polling continued while the only surviving worker was executing another run", flush=True)
        self.submission_retries()
        self.downtime()
        self.worker("batch-worker")
        self.batch()

    def submission_retries(self):
        body = {"name": "Client retry demo", "handler": "test", "payload": {},
                "at": at_offset(3600)}
        with ThreadPoolExecutor(max_workers=12) as pool:
            schedules = list(pool.map(lambda _: self.api(
                "/schedules", body, key="schedule-001")["id"], range(12)))
            check(len(set(schedules)) == 1, "Repeated requests created multiple schedules")
            route = f"/schedules/{schedules[0]}/runs"
            runs = list(pool.map(lambda _: self.api(
                route, method="POST", key="run-001")["id"], range(12)))
            check(len(set(runs)) == 1, "Repeated requests created multiple runs")
        try:
            self.api("/schedules", {**body, "name": "Different request"}, key="schedule-001")
        except HTTPError as error:
            check(error.code == 409, "Mismatched request did not return a conflict")
        else:
            raise AssertionError("A key was reused for a different request")
        check(self.sql("SELECT count(*) FROM schedules WHERE name = %s", (body["name"],)) == [(1,)],
              "Expected exactly one persisted schedule")
        check(self.sql("SELECT count(*) FROM runs WHERE schedule_id = %s", (schedules[0],)) == [(1,)],
              "Expected exactly one persisted manual run")
        print("API retries: concurrent schedule and run submissions deduplicated, changed request rejected", flush=True)

    def downtime(self):
        # Keep the one-time demo schedule paused so it does not add a scheduled run.
        demo_id = self.sql("SELECT id FROM schedules WHERE name = 'Stale completion demo'")[0][0]
        self.api(f"/schedules/{demo_id}", {"paused": True}, "PATCH")
        self.stop(self.scheduler("scheduler-before-outage"))
        skip = self.schedule("Skip downtime", cron="* * * * * *", misfirePolicy="SKIP", graceSeconds=1)
        catch = self.schedule("Catch up downtime", cron="* * * * * *", misfirePolicy="CATCH_UP", catchUpLimit=2)
        first = self.sql("SELECT next_fire_at FROM schedules WHERE id=%s", (catch,))[0][0]
        time.sleep(5)
        check(self.sql("SELECT count(*) FROM runs WHERE schedule_id IN (%s, %s)", (skip, catch)) == [(0,)],
              "A scheduler was still running during downtime")
        self.scheduler("scheduler-a")

        def caught_up():
            return self.sql("SELECT scheduled_at FROM runs WHERE schedule_id=%s ORDER BY scheduled_at", (catch,))

        wait_for(caught_up, lambda rows: len(rows) >= 2)
        actual = [row[0] for row in caught_up()]
        check(actual[:2] == [first, first + timedelta(seconds=1)], "Catch-up did not keep the oldest two")
        check(first + timedelta(seconds=2) not in actual, "Catch-up did not discard excess missed occurrences")
        wait_for(lambda: self.sql("SELECT count(*) FROM runs WHERE schedule_id=%s", (skip,))[0][0])
        old_skips = self.sql("""
            SELECT count(*) FROM runs WHERE schedule_id=%s AND created_at - scheduled_at > interval '1.1 seconds'
            """, (skip,))[0][0]
        check(old_skips == 0, "Skip materialized an occurrence past the grace window")
        self.api(f"/schedules/{skip}", {"paused": True}, "PATCH")
        self.api(f"/schedules/{catch}", {"paused": True}, "PATCH")

        self.scheduler("scheduler-b")
        concurrent = self.schedule("Competing schedulers", cron="* * * * * *", graceSeconds=2)
        wait_for(lambda: self.sql("""
            SELECT count(*) FROM runs WHERE schedule_id=%s AND trigger_type='SCHEDULED'
            """, (concurrent,))[0][0], lambda count: count >= 3)
        self.api(f"/schedules/{concurrent}", {"paused": True}, "PATCH")
        occurrences = self.sql("""
            SELECT count(*), count(DISTINCT scheduled_at), max(scheduled_at)-min(scheduled_at)
            FROM runs WHERE schedule_id=%s
            """, (concurrent,))[0]
        check(occurrences[0] == occurrences[1] == occurrences[2].total_seconds() + 1, "Recurring occurrences had a duplicate or gap")
        retry = self.schedule("Retry to maximum", at=at_offset(-1),
                              handler="test", payload={"failAttempts": 2}, maxAttempts=2)
        retry_run = wait_for(lambda: self.api(f"/runs?scheduleId={retry}"))[0]["id"]
        failed = self.until_run(retry_run, lambda detail: detail["status"] == "FAILED")
        attempts = failed["attempts"]
        check(len(attempts) == 2 and (as_datetime(attempts[1]["started_at"]) -
              as_datetime(attempts[0]["ended_at"])).total_seconds() >= 0.98, "Retry count or backoff was incorrect")
        print("Scheduling: skip and bounded catch-up passed, two schedulers produced one run per occurrence", flush=True)
        print("Retry: one-second backoff and terminal failure at the maximum attempt count passed", flush=True)

    def batch(self):
        start = time.monotonic()
        with ThreadPoolExecutor(max_workers=12) as pool:
            list(pool.map(lambda index: self.schedule(f"Load {index}", handler="test",
                payload={"delayMs": 35}, at=at_offset(0)), range(self.args.jobs)))
        rows = wait_for(lambda: self.sql("""
            SELECT extract(epoch FROM r.created_at - r.scheduled_at) * 1000,
                   extract(epoch FROM a.started_at - r.scheduled_at) * 1000, a.worker_id
            FROM runs r JOIN schedules s ON s.id=r.schedule_id
            JOIN attempts a ON a.run_id=r.id AND a.token=r.attempt_token
            WHERE s.name LIKE 'Load %' AND r.status='SUCCEEDED'
            """), lambda rows: len(rows) == self.args.jobs)
        duplicate_results = self.sql("""
            SELECT count(*) FROM (
                SELECT run_id FROM results GROUP BY run_id HAVING count(*) > 1
            ) duplicates
            """)[0][0]
        result_count = self.sql("""
            SELECT count(*) FROM results x JOIN runs r ON x.run_id=r.id
            JOIN schedules s ON s.id=r.schedule_id WHERE s.name LIKE 'Load %'
            """)[0][0]
        workers = {row[2] for row in rows}
        check(duplicate_results == 0 and result_count == self.args.jobs and len(workers) == 2,
              "Load result counts or worker distribution were incorrect")

        def p95(index):
            return float(sorted(row[index] for row in rows)[math.ceil(.95 * len(rows)) - 1])

        print(f"Load: {self.args.jobs} runs, {len(workers)} workers, {time.monotonic() - start:.2f}s, "
              f"p95 scheduling delay {p95(0):.1f}ms, p95 time to claim {p95(1):.1f}ms, "
              f"{duplicate_results} duplicate committed results", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jobs", type=int, default=100)
    parser.add_argument("--port", type=int, default=18080)
    args = parser.parse_args()
    if args.jobs < 10 or not JAR.is_file():
        parser.error("Build the Java JAR and pass at least 10 jobs")
    logs = tempfile.mkdtemp(prefix="scheduler-verification-")
    print(f"Process logs: {logs}", flush=True)
    demo = Demo(logs, args)
    try:
        demo.run()
    finally:
        demo.cleanup()


if __name__ == "__main__":
    main()
