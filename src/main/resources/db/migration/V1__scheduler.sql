CREATE TABLE schedules (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name text NOT NULL,
    handler text NOT NULL CHECK (handler IN ('statement', 'test')),
    payload jsonb NOT NULL,
    cron text,
    next_fire_at timestamptz,
    misfire_policy text NOT NULL CHECK (misfire_policy IN ('SKIP', 'CATCH_UP')),
    catch_up_limit integer NOT NULL CHECK (catch_up_limit BETWEEN 1 AND 100),
    grace_seconds integer NOT NULL CHECK (grace_seconds BETWEEN 0 AND 3600),
    max_attempts integer NOT NULL CHECK (max_attempts BETWEEN 1 AND 20),
    paused boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX schedules_due ON schedules(next_fire_at, id) WHERE NOT paused;

CREATE TABLE runs (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    schedule_id bigint NOT NULL REFERENCES schedules,
    scheduled_at timestamptz NOT NULL,
    trigger_type text NOT NULL CHECK (trigger_type IN ('SCHEDULED', 'MANUAL')),
    status text NOT NULL DEFAULT 'QUEUED' CHECK (status IN ('QUEUED', 'RUNNING', 'RETRY_WAIT', 'SUCCEEDED', 'FAILED')),
    max_attempts integer NOT NULL,
    attempt_token bigint NOT NULL DEFAULT 0,
    worker_id text,
    lease_until timestamptz,
    available_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    finished_at timestamptz,
    last_error text,
    CHECK ((status = 'RUNNING') = (worker_id IS NOT NULL AND lease_until IS NOT NULL))
);
CREATE UNIQUE INDEX runs_occurrence ON runs(schedule_id, scheduled_at) WHERE trigger_type = 'SCHEDULED';
CREATE INDEX runs_ready ON runs(available_at, id) WHERE status IN ('QUEUED', 'RETRY_WAIT');
CREATE INDEX runs_expiring ON runs(lease_until, id) WHERE status = 'RUNNING';

CREATE TABLE attempts (
    run_id bigint NOT NULL REFERENCES runs,
    token bigint NOT NULL,
    worker_id text NOT NULL,
    status text NOT NULL CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED', 'EXPIRED')),
    started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    last_heartbeat_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    ended_at timestamptz,
    error text,
    PRIMARY KEY (run_id, token)
);
CREATE UNIQUE INDEX attempts_current ON attempts(run_id) WHERE status = 'RUNNING';

CREATE TABLE attempt_events (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    run_id bigint NOT NULL,
    token bigint NOT NULL,
    event_type text NOT NULL,
    happened_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (run_id, token) REFERENCES attempts
);
CREATE INDEX attempt_events_run ON attempt_events(run_id, id);

CREATE TABLE results (
    run_id bigint PRIMARY KEY REFERENCES runs,
    attempt_token bigint NOT NULL,
    body jsonb NOT NULL,
    committed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (run_id, attempt_token) REFERENCES attempts(run_id, token)
);
