package dev.scheduler;

import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class Claims {
    private final JdbcTemplate db;

    Claims(JdbcTemplate db) {
        this.db = db;
    }

    record Claim(long runId, long token, String worker, String handler, String payload, OffsetDateTime scheduledAt) {}
    record Expired(long runId, long token) {}

    @Transactional
    public boolean recoverOne() {
        List<Expired> expired = db.query("""
            SELECT id, attempt_token FROM runs
            WHERE status = 'RUNNING' AND lease_until <= statement_timestamp()
            ORDER BY lease_until, id LIMIT 1 FOR UPDATE SKIP LOCKED
            """, (rs, row) -> new Expired(rs.getLong(1), rs.getLong(2)));
        if (expired.isEmpty()) {
            return false;
        }
        Expired run = expired.getFirst();
        fail(run.runId(), run.token(), "EXPIRED", "Worker lease expired");
        return true;
    }

    @Transactional
    public Claim claim(String worker, long leaseMs) {
        List<Claim> claims = db.query("""
            WITH candidate AS (
                SELECT id FROM runs
                WHERE status IN ('QUEUED', 'RETRY_WAIT') AND available_at <= statement_timestamp()
                ORDER BY available_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
            )
            UPDATE runs r SET status = 'RUNNING', worker_id = ?, attempt_token = attempt_token + 1,
                lease_until = clock_timestamp() + ? * interval '1 millisecond'
            FROM candidate c, schedules s WHERE r.id = c.id AND s.id = r.schedule_id
            RETURNING r.id, r.attempt_token, s.handler, s.payload::text, r.scheduled_at
            """, (rs, row) -> new Claim(rs.getLong(1), rs.getLong(2), worker, rs.getString(3),
                rs.getString(4), rs.getObject(5, OffsetDateTime.class)), worker, leaseMs);
        if (claims.isEmpty()) {
            return null;
        }
        Claim claim = claims.getFirst();
        db.update("INSERT INTO attempts(run_id, token, worker_id, status) VALUES (?, ?, ?, 'RUNNING')",
            claim.runId(), claim.token(), worker);
        return claim;
    }

    @Transactional
    public boolean heartbeat(Claim claim, long leaseMs) {
        lock(claim);
        int changed = db.update("""
            UPDATE runs SET lease_until = clock_timestamp() + ? * interval '1 millisecond'
            WHERE id = ? AND attempt_token = ? AND worker_id = ? AND status = 'RUNNING'
              AND lease_until > clock_timestamp()
            """, leaseMs, claim.runId(), claim.token(), claim.worker());
        if (changed == 1) {
            db.update("UPDATE attempts SET last_heartbeat_at = clock_timestamp() WHERE run_id = ? AND token = ?",
                claim.runId(), claim.token());
        }
        return changed == 1;
    }

    @Transactional
    public boolean complete(Claim claim, String result) {
        lock(claim);
        int changed = db.update("""
            UPDATE runs SET status = 'SUCCEEDED', worker_id = NULL, lease_until = NULL,
                finished_at = clock_timestamp(), last_error = NULL
            WHERE id = ? AND attempt_token = ? AND worker_id = ? AND status = 'RUNNING'
              AND lease_until > clock_timestamp()
            """, claim.runId(), claim.token(), claim.worker());
        if (changed == 0) {
            event(claim, "STALE_COMPLETION_REJECTED");
            return false;
        }
        db.update("INSERT INTO results(run_id, attempt_token, body) VALUES (?, ?, ?::jsonb)",
            claim.runId(), claim.token(), result);
        endAttempt(claim.runId(), claim.token(), "SUCCEEDED", null);
        return true;
    }

    @Transactional
    public boolean reportFailure(Claim claim, String reason) {
        lock(claim);
        boolean current = Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM runs WHERE id = ? AND attempt_token = ? AND worker_id = ?
                AND status = 'RUNNING' AND lease_until > clock_timestamp())
            """, Boolean.class, claim.runId(), claim.token(), claim.worker()));
        if (!current) {
            event(claim, "STALE_FAILURE_REJECTED");
            return false;
        }
        fail(claim.runId(), claim.token(), "FAILED", reason);
        return true;
    }

    @Transactional
    public void readyToCommit(Claim claim) {
        event(claim, "READY_TO_COMMIT");
    }

    private void lock(Claim claim) {
        // Acquire the row lock before evaluating database time, including after any lock wait.
        db.queryForObject("SELECT id FROM runs WHERE id = ? FOR UPDATE", Long.class, claim.runId());
    }

    private void fail(long id, long token, String outcome, String reason) {
        db.update("""
            UPDATE runs SET status = CASE WHEN attempt_token >= max_attempts THEN 'FAILED' ELSE 'RETRY_WAIT' END,
                available_at = clock_timestamp() + least(60, power(2, attempt_token - 1)) * interval '1 second',
                finished_at = CASE WHEN attempt_token >= max_attempts THEN clock_timestamp() END,
                worker_id = NULL, lease_until = NULL, last_error = ?
            WHERE id = ?
            """, reason, id);
        endAttempt(id, token, outcome, reason);
    }

    private void endAttempt(long id, long token, String status, String error) {
        db.update("""
            UPDATE attempts SET status = ?, ended_at = clock_timestamp(), error = ?
            WHERE run_id = ? AND token = ?
            """, status, error, id, token);
    }

    private void event(Claim claim, String type) {
        db.update("INSERT INTO attempt_events(run_id, token, event_type) VALUES (?, ?, ?)",
            claim.runId(), claim.token(), type);
    }
}
