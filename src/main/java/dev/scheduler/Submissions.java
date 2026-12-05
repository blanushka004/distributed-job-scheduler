package dev.scheduler;

import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Component
class Submissions {
    private final JdbcTemplate db;

    Submissions(JdbcTemplate db) {
        this.db = db;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public long submit(String operation, String key, String body, Supplier<Long> create) {
        if (key == null) {
            return create.get();
        }
        if (!key.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid Idempotency-Key");
        }
        int inserted = db.update("""
            INSERT INTO submission_requests(operation, request_key, request_body)
            VALUES (?, ?, ?::jsonb) ON CONFLICT DO NOTHING
            """, operation, key, body);
        if (inserted == 1) {
            long id = create.get();
            db.update("""
                UPDATE submission_requests SET resource_id = ? WHERE operation = ? AND request_key = ?
                """, id, operation, key);
            return id;
        }
        // A conflicting insert waits for its owner. This separate statement sees the committed response.
        return db.queryForObject("""
            SELECT resource_id, request_body = ?::jsonb AS matches
            FROM submission_requests WHERE operation = ? AND request_key = ?
            """, (rs, row) -> {
                if (!rs.getBoolean("matches")) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Idempotency-Key was already used for a different request");
                }
                return rs.getLong("resource_id");
            }, body, operation, key);
    }
}
