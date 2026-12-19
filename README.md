# Distributed Job Scheduler

[![Scheduler integration](https://github.com/blanushka004/distributed-job-scheduler/actions/workflows/ci.yml/badge.svg)](https://github.com/blanushka004/distributed-job-scheduler/actions/workflows/ci.yml)

A local Java 21 and PostgreSQL scheduler with a React dashboard. Run multiple scheduler and worker processes against one database. A **schedule** determines when work is due. A **run** is a single occurrence or manual trigger. An **attempt** is one worker's try at executing a run.

## Engineering Highlights

- **Distributed coordination:** Multiple scheduler and worker instances coordinated through PostgreSQL row-level locking.
- **Fault tolerance:** Automatic worker recovery, lease expiration, heartbeats, and exponential retry backoff.
- **Concurrency control:** Fencing tokens prevent stale workers from committing results.
- **Idempotency:** Persistent request deduplication and at-most-once result commitment.
- **Scheduling reliability:** Cron-based scheduling with configurable missed-run recovery policies.
- **Performance validation:** 1,000 job runs completed in 21.7 seconds with zero duplicate committed results.
- **Observability:** Interactive dashboard for execution history, worker ownership, retries, and job outcomes.

## Video demo

**[Watch the Distributed Job Scheduler walkthrough (0:53)](https://cdn.jsdelivr.net/gh/blanushka004/distributed-job-scheduler@ababbee17f1bc68b5cf8e4999ca78c49fad39d3a/docs/demo/walkthrough.mp4)** · [Download MP4](https://github.com/blanushka004/distributed-job-scheduler/raw/refs/heads/main/docs/demo/walkthrough.mp4)

Schedule a test job, watch it retry after a failure and inspect the committed result.

<a href="https://cdn.jsdelivr.net/gh/blanushka004/distributed-job-scheduler@ababbee17f1bc68b5cf8e4999ca78c49fad39d3a/docs/demo/walkthrough.mp4"><img src="docs/demo/preview.jpg" alt="Play the Distributed Job Scheduler demo (0:53)" width="540"></a>

## Project metrics

| Local benchmark | Result |
| --- | ---: |
| Job runs | 1,000 |
| Elapsed time | 21.7 seconds |
| Average completion rate | 46.1 runs/second |
| Duplicate committed results | 0 |

The average is 1,000 runs divided by 21.7 seconds. This measurement predates the hosted packaging change. See [repeatable verification and benchmark](#repeatable-verification-and-benchmark) for the test procedure.

## Problem this solves

A monthly statement is due even when the API process restarts. A worker can lose its connection after computing a statement and later return with stale work. The caller can also time out after submitting the request and have no way to tell whether it was accepted. The platform persists the schedule, deduplicates client retries, and lets a replacement worker finish while the database rejects the expired worker's result.

For an on-demand statement, send an `Idempotency-Key` with the trigger request. Save one key per business operation, such as an account statement generation request for a specific month, and reuse it on retries of that operation. Use a fresh key when you intentionally want a new run.

## Architecture

```mermaid
flowchart TD
    UI["React dashboard and API clients"] --> API["Spring Boot API"]
    API <-->|Schedules, manual runs and history| DB[("PostgreSQL")]
    S["Scheduler instances"] -->|Lock due schedules and create runs| DB
    DB -->|Ready runs| W["Worker instances"]
    W -->|Claim, renew lease and commit result| DB
    W --> H["Job handlers"]
    H -->|Outcome| W
```

PostgreSQL holds the queue and coordinates the processes. The [scheduler](src/main/java/dev/scheduler/SchedulerLoop.java) creates a run and advances the schedule in one transaction. Each [worker](src/main/java/dev/scheduler/Worker.java) claims a run before executing its handler. The [claim and completion checks](src/main/java/dev/scheduler/Claims.java) reject stale workers after a lease expires or ownership changes.

The local multi-process setup can run several schedulers and workers against one database. The [Render demo](#free-hosted-demo) runs one scheduler and one worker alongside the API.

| State | Stored as | Uniqueness |
| --- | --- | --- |
| Schedule | Cron or one-time timestamp and next occurrence | One row per accepted create request |
| Run | Scheduled occurrence or manual trigger | One scheduled run per schedule and timestamp |
| Attempt | Worker, fencing token, heartbeat, and outcome | One current attempt per run |
| Result | Statement body and winning fencing token | One committed result per run |

The fenced completion transaction uses PostgreSQL's clock and row locks. A worker can compute the same statement twice across attempts. Only the worker with a current lease can publish the result. External systems need their own idempotency contract before a handler sends an email or calls an external service.

## Start on Apple Silicon macOS

From the project directory, use Python 3.10 or later to install and run the app. The installer keeps Java 21, Maven, Node.js with npm, PostgreSQL, logs, and database files under the project's ignored `.local/mac` directory. The native stack listens on loopback and uses a dedicated local PostgreSQL cluster. It starts two schedulers and two workers.

```sh
python3 scripts/mac.py start
python3 scripts/mac.py status
```

Open the [dashboard](http://127.0.0.1:5173). Use `python3 scripts/mac.py stop` to stop all project processes and `python3 scripts/mac.py setup` to rebuild both applications after source changes. Database files survive stop and start.

Run the full integration demo and benchmark in a separate verification database with `python3 scripts/mac.py verify --jobs 1000`. The running dashboard keeps its main database while verification runs.

## Start with Docker Compose

Requires Docker with Compose.

```sh
docker compose up --build --scale scheduler=2 --scale worker=2
```

Open the [dashboard](http://127.0.0.1:5173). The API is at [port 8080](http://127.0.0.1:8080/api/schedules). The app is a local demo with unauthenticated endpoints bound to loopback in the supplied setup.

Create a schedule with **New schedule**, then choose **Run now** to trigger a separate on-demand run. Select a run to see its worker, lease, retry time, transitions, and committed result. The test handler accepts `{"delayMs":1000,"failAttempts":1}` to exercise retries. The statement handler accepts an account identifier, opening balance, and ledger entries. It derives the statement month from the run's scheduled time in UTC and computes the closing balance using decimal arithmetic.

### Run the processes directly

With Java 21, Maven, Node.js 22, npm, and a running PostgreSQL server, build once and start the roles in separate terminals.

```sh
mvn package
java -jar target/job-scheduler-1.0.0.jar
java -jar target/job-scheduler-1.0.0.jar --spring.main.web-application-type=none --scheduler.enabled=true
java -jar target/job-scheduler-1.0.0.jar --spring.main.web-application-type=none --worker.enabled=true --worker.id=worker-a
java -jar target/job-scheduler-1.0.0.jar --spring.main.web-application-type=none --worker.enabled=true --worker.id=worker-b
npm --prefix dashboard ci
npm --prefix dashboard run dev
```

Repeat the scheduler command for a second scheduler. Export `DB_URL`, `DB_USER`, and `DB_PASSWORD` when using a database other than the defaults (`jdbc:postgresql://localhost:5432/scheduler`, user and password `scheduler`). Flyway applies the schema on startup. Workers use a six-second lease with a heartbeat every 1.5 seconds by default. Override with `--worker.lease-ms` and `--worker.heartbeat-ms`.

## API

| Method | Path | Effect |
| --- | --- | --- |
| POST | `/api/schedules` | Create a one-time or recurring schedule |
| GET | `/api/schedules` | List schedules, newest first |
| PATCH | `/api/schedules/{id}` | Pause or resume with `{"paused":true}` or `{"paused":false}` |
| POST | `/api/schedules/{id}/runs` | Trigger a new manual run immediately, including when paused |
| GET | `/api/runs` | List runs, optionally filtered by `scheduleId` and `status` |
| GET | `/api/runs/{id}` | Fetch status, ownership, attempts, events, and result |
| POST | `/api/runs/{id}/rerun` | Queue a new run from a failed run and preserve its scheduled timestamp |

All POST endpoints accept an optional `Idempotency-Key` of 1–128 letters, digits, periods, underscores, colons, or hyphens. A retry returns the original resource ID and HTTP 201. Schedule creation keys are scoped to the create endpoint. Manual trigger keys are scoped to the individual schedule. Reusing a schedule creation key with different request data returns HTTP 409. Keys remain in PostgreSQL across application restarts.

Run statuses are `QUEUED`, `RUNNING`, `RETRY_WAIT`, `SUCCEEDED`, and `FAILED`. The dashboard keeps the selected status in the URL. Lists return up to 100 records. Use the last record ID as the next request's `before` parameter. Provide exactly one of `at` (ISO 8601 with an offset) or `cron` (six-field Spring cron in UTC, seconds first).

```sh
curl -fsS http://127.0.0.1:8080/api/schedules -H 'Content-Type: application/json' -d '{
  "name": "Monthly statement",
  "handler": "statement",
  "payload": {"accountId":"AC-1001","openingBalance":1000,"entries":[{"description":"Deposit","amount":250}]},
  "cron": "0 0 0 1 * *",
  "misfirePolicy": "CATCH_UP",
  "catchUpLimit": 3,
  "maxAttempts": 3
}'
```

## Scheduling and recovery rules

- One-time schedules materialize once, including when overdue. Pausing stops future materialization. Runs already created remain eligible for execution.
- **Skip** materializes occurrences within the grace window (two seconds by default). Older occurrences are skipped.
- **Catch up** materializes the oldest due occurrences up to the configured limit (five by default). It discards any excess from the current backlog and advances to the first future occurrence.
- Each scheduler locks a due schedule using `FOR UPDATE SKIP LOCKED`. Inserting runs and advancing its schedule cursor happen in a single transaction. A unique index enforces one scheduled run per schedule and occurrence.
- Workers claim ready runs using `FOR UPDATE SKIP LOCKED`. Claiming advances the fencing token, records the worker and lease, and inserts the attempt in the same transaction. Recovery scans run independently of handler execution. Expiry or handler failure schedules a retry after 1, 2, 4 seconds and so on, capped at 60 seconds. At the attempt limit the run becomes failed.
- Completion takes the run row lock and checks the token, worker, and lease against PostgreSQL's clock. The valid completion transitions the run and attempt and inserts the single result in one transaction. A stale completion records its rejection against its old attempt. Handler execution can repeat, and the database commits at most one result per run. External effects such as sending email need receiver-side idempotency using the run ID.

## Repeatable verification and benchmark

On macOS or Linux, use Python 3.10+, the built JAR, and a **dedicated empty PostgreSQL database**. For example, with the Compose database service running, create a separate verification database.

```sh
docker compose up -d postgres
docker compose exec postgres createdb -U scheduler scheduler_verify
python3 -m venv /tmp/scheduler-demo-venv
/tmp/scheduler-demo-venv/bin/pip install -r scripts/requirements.txt
DB_URL=jdbc:postgresql://127.0.0.1:5432/scheduler_verify \
  /tmp/scheduler-demo-venv/bin/python scripts/verify.py --jobs 1000
```

The verifier manages separate Java processes. It pauses Worker A after computation using a worker-local file gate and `SIGSTOP`. Worker B acquires the retry and waits at its own gate. The verifier resumes A, checks the stale rejection while B still owns the run, then lets B commit and queries PostgreSQL for the result count. It also kills a worker, verifies that a busy peer still detects the expired lease, validates takeover, deduplicates concurrent client retries, tests both downtime policies with two schedulers, checks terminal failure and backoff, and runs the load test.

The output reports kill-to-takeover time, p95 scheduling delay (scheduled time to run creation), p95 time to claim, and duplicate committed results. Process logs are preserved in the printed temporary directory and verification data remains in the database. Use a fresh database for each repetition. For a dashboard walkthrough of the persisted demo, start the API with that database URL and run the dashboard. Open the stale run ID printed by the verifier in Run Details.


## Free hosted demo

The repository includes a [Render Blueprint](https://render.com/docs/infrastructure-as-code) for one free Docker web service and uses [Neon](https://neon.com/) for PostgreSQL. The Docker image serves the React dashboard and Java API from one origin. Hosted mode protects the dashboard and API with operator authentication and requires a CSRF token on writes. The public health endpoint exposes status only.

1. Create an empty Neon database and connect the GitHub repository in Render as a Blueprint.
2. Enter `DB_URL` as a JDBC URL such as `jdbc:postgresql://YOUR_NEON_HOST/neondb?sslmode=require`. Supply `DB_USER` and `DB_PASSWORD` from Neon. Render generates `APP_PASSWORD` for a new service. Retrieve it from the Render service’s Environment tab and sign in as `operator`.
3. When the service is healthy, open its HTTPS URL and sign in. Use synthetic statement data in the hosted demo.

Render's free web service sleeps after inactivity. Polling the database does not keep the web service awake, and jobs cannot execute while its process is asleep. They resume according to the configured missed-run policies. This profile runs one scheduler and one worker alongside the API. Use the local or Compose topology to demonstrate multi-process failover. For continuous execution, run that topology on an always-on VM or a plan with dedicated worker compute. [Render free-tier behavior](https://render.com/docs/free)

### Vercel frontend

Import the repository in Vercel with the root directory set to `dashboard` and the Vite preset. Set the Vercel build environment variable `BACKEND_ORIGIN` to the backend's HTTPS origin, for example `https://scheduler-api.example.com`. Redeploy after changing it. The frontend sends `/api` requests through Vercel to that origin. Database credentials and the operator password belong only on the backend.

## VM backend

Use this deployment for a backend that keeps polling while the VM is running. It starts two schedulers, two workers, a Spring Boot API, and PostgreSQL with a persistent Docker volume. Caddy terminates HTTPS and exposes the API and health check. PostgreSQL has no published port.

1. On a Linux VM with Docker Compose, clone this repository. Point a DNS hostname such as `scheduler-api.example.com` to the VM, and permit inbound TCP 80 and 443.
2. On the VM, set `BACKEND_HOST` to that hostname, set a strong `DB_PASSWORD`, and set an `APP_PASSWORD` of 16–72 UTF-8 bytes. Put the values in a private `.env` file in the repository root and restrict it to the deployment user.
3. Run `docker compose -f compose.vm.yaml up -d --build`. Check `https://<BACKEND_HOST>/actuator/health` before connecting Vercel.
4. Set Vercel's `BACKEND_ORIGIN` to `https://<BACKEND_HOST>` and redeploy the dashboard. Verify that `/api/schedules` through Vercel challenges unauthenticated callers. To begin an operator session, open `/api/csrf` on the Vercel domain and sign in as `operator`, then open the dashboard on the same domain.

Back up PostgreSQL separately before upgrading or replacing the VM. This single-VM topology recovers from individual worker failures and relies on the VM and disk staying available.

## Verification

GitHub Actions builds React and Java, runs the integration harness against PostgreSQL, and builds the Docker image on pushes. The integration harness drives real JVM processes and uses process signals for the stale-worker and crash scenarios. The latest local 1,000-run benchmark before the hosted packaging change finished in 21.7 seconds with zero duplicate committed results.
