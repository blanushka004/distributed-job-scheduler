package dev.scheduler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
class Api {
    private static final Set<String> RUN_STATUSES = Set.of("QUEUED", "RUNNING", "RETRY_WAIT", "SUCCEEDED", "FAILED");
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final Submissions submissions;

    Api(JdbcTemplate db, ObjectMapper json, Submissions submissions) {
        this.db = db;
        this.json = json;
        this.submissions = submissions;
    }

    record Create(String name, String handler, JsonNode payload, OffsetDateTime at, String cron,
                  String misfirePolicy, Integer catchUpLimit, Integer graceSeconds, Integer maxAttempts) {}
    record Pause(Boolean paused) {}

    @PostMapping("/schedules")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Long> create(@RequestBody Create request,
                             @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return Map.of("id", submissions.submit("create-schedule", key, json.valueToTree(request).toString(),
            () -> insertSchedule(request)));
    }

    private long insertSchedule(Create request) {
        require(request.name() != null && !request.name().isBlank() && request.name().length() <= 160,
            "Enter a schedule name of 1–160 characters");
        require("statement".equals(request.handler()) || "test".equals(request.handler()), "Unknown handler");
        require(request.payload() != null && request.payload().isObject(), "Payload must be an object");
        validatePayload(request.handler(), request.payload());
        require((request.cron() == null) != (request.at() == null), "Provide exactly one of at or cron");
        OffsetDateTime fire = request.at();
        if (request.cron() != null) {
            try {
                var now = db.queryForObject("SELECT clock_timestamp()", (rs, row) -> rs.getObject(1, OffsetDateTime.class));
                fire = Schedules.next(CronExpression.parse(request.cron()), now);
            } catch (IllegalArgumentException ex) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enter a valid Spring cron expression");
            }
            require(fire != null, "Cron expression has no future occurrences");
        }
        String policy = request.misfirePolicy() == null ? "SKIP" : request.misfirePolicy();
        require(policy.equals("SKIP") || policy.equals("CATCH_UP"), "Unknown misfire policy");
        return db.queryForObject("""
            INSERT INTO schedules(name, handler, payload, cron, next_fire_at, misfire_policy,
                catch_up_limit, grace_seconds, max_attempts)
            VALUES (?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?) RETURNING id
            """, Long.class, request.name().strip(), request.handler(), request.payload().toString(),
            request.cron(), fire, policy, checked(request.catchUpLimit(), 5, 1, 100, "Catch-up limit"),
            checked(request.graceSeconds(), 2, 0, 3600, "Grace seconds"),
            checked(request.maxAttempts(), 3, 1, 20, "Maximum attempts"));
    }

    @GetMapping("/schedules")
    List<JsonNode> schedules(@RequestParam(defaultValue = "0") long before) {
        return rows("""
            SELECT row_to_json(s)::text FROM
                (SELECT * FROM schedules WHERE (? = 0 OR id < ?) ORDER BY id DESC LIMIT 100) s
            """, before, before);
    }

    @PatchMapping("/schedules/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void pause(@PathVariable long id, @RequestBody Pause request) {
        require(request.paused() != null, "Provide paused");
        found(db.update("UPDATE schedules SET paused = ? WHERE id = ?", request.paused(), id) == 1);
    }

    @PostMapping("/schedules/{id}/runs")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Long> trigger(@PathVariable long id,
                              @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return Map.of("id", submissions.submit("trigger:" + id, key, "null", () -> insertManualRun(id)));
    }

    private long insertManualRun(long id) {
        var ids = db.queryForList("""
            INSERT INTO runs(schedule_id, scheduled_at, trigger_type, max_attempts)
            SELECT id, clock_timestamp(), 'MANUAL', max_attempts FROM schedules WHERE id = ?
            RETURNING id
            """, Long.class, id);
        found(!ids.isEmpty());
        return ids.getFirst();
    }

    @PostMapping("/runs/{id}/rerun")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Long> rerun(@PathVariable long id,
                            @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return Map.of("id", submissions.submit("rerun:" + id, key, "null", () -> {
            var ids = db.queryForList("""
                INSERT INTO runs(schedule_id, scheduled_at, trigger_type, max_attempts, rerun_of)
                SELECT schedule_id, scheduled_at, 'MANUAL', max_attempts, id
                FROM runs WHERE id = ? AND status = 'FAILED'
                RETURNING id
                """, Long.class, id);
            if (ids.isEmpty()) {
                found(Boolean.TRUE.equals(db.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM runs WHERE id = ?)", Boolean.class, id)));
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Only failed runs can be rerun");
            }
            return ids.getFirst();
        }));
    }

    @GetMapping("/runs")
    List<JsonNode> runs(@RequestParam(defaultValue = "0") long before,
                       @RequestParam(defaultValue = "0") long scheduleId,
                       @RequestParam(defaultValue = "") String status) {
        require(status.isEmpty() || RUN_STATUSES.contains(status), "Unknown run status");
        return rows("""
            SELECT row_to_json(r)::text FROM (
                SELECT r.*, s.name, s.handler FROM runs r JOIN schedules s ON s.id = r.schedule_id
                WHERE (? = 0 OR r.id < ?) AND (? = 0 OR r.schedule_id = ?)
                  AND (? = '' OR r.status = ?)
                ORDER BY r.id DESC LIMIT 100
            ) r
            """, before, before, scheduleId, scheduleId, status, status);
    }

    @GetMapping("/runs/{id}")
    JsonNode run(@PathVariable long id) {
        var details = rows("""
            SELECT row_to_json(detail)::text FROM (
                SELECT r.*, s.name, s.handler,
                    (SELECT coalesce(json_agg(a ORDER BY a.token), '[]') FROM attempts a WHERE a.run_id=r.id) attempts,
                    (SELECT coalesce(json_agg(e ORDER BY e.id), '[]') FROM attempt_events e WHERE e.run_id=r.id) events,
                    (SELECT row_to_json(x) FROM results x WHERE x.run_id=r.id) result
                FROM runs r JOIN schedules s ON s.id = r.schedule_id WHERE r.id = ?
            ) detail
            """, id);
        found(!details.isEmpty());
        return details.getFirst();
    }

    private List<JsonNode> rows(String sql, Object... args) {
        return db.query(sql, (rs, row) -> {
            try {
                return json.readTree(rs.getString(1));
            } catch (JsonProcessingException ex) {
                throw new IllegalStateException("Database returned invalid JSON", ex);
            }
        }, args);
    }

    private static void validatePayload(String handler, JsonNode payload) {
        if (handler.equals("test")) {
            validateNumber(payload, "delayMs", 300_000);
            validateNumber(payload, "failAttempts", 20);
            return;
        }
        require(payload.path("accountId").isTextual() && !payload.path("accountId").asText().isBlank(),
            "Statement payload needs an accountId");
        require(!payload.has("openingBalance") || payload.path("openingBalance").isNumber(),
            "Opening balance must be numeric");
        require(!payload.has("entries") || payload.path("entries").isArray(), "Entries must be an array");
        for (JsonNode entry : payload.path("entries")) {
            require(entry.path("description").isTextual() && entry.path("amount").isNumber(),
                "Each entry needs a description and numeric amount");
        }
    }

    private static void validateNumber(JsonNode payload, String key, int max) {
        JsonNode value = payload.get(key);
        require(value == null || (value.isIntegralNumber() && value.canConvertToInt()
            && value.intValue() >= 0 && value.intValue() <= max), key + " must be an integer between 0 and " + max);
    }

    private static int checked(Integer value, int fallback, int min, int max, String name) {
        require(value == null || (value >= min && value <= max), name + " must be between " + min + " and " + max);
        return value == null ? fallback : value;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
        }
    }

    private static void found(boolean condition) {
        if (!condition) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Record not found");
        }
    }
}
