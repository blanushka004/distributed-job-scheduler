package dev.scheduler;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.scheduling.support.CronExpression;

@Component
public class Schedules {
    private final JdbcTemplate db;

    Schedules(JdbcTemplate db) {
        this.db = db;
    }

    static OffsetDateTime next(CronExpression cron, OffsetDateTime after) {
        return cron.next(after.withOffsetSameInstant(ZoneOffset.UTC));
    }

    record Due(long id, OffsetDateTime fire, String cron, String policy, int limit, int grace, int attempts) {}

    @Transactional
    public boolean materializeOne() {
        // Scheduler ownership and cursor advancement share the occurrence insert transaction.
        OffsetDateTime now = db.queryForObject("SELECT clock_timestamp()", (rs, row) -> rs.getObject(1, OffsetDateTime.class));
        List<Due> due = db.query("""
            SELECT * FROM schedules WHERE NOT paused AND next_fire_at <= ?
            ORDER BY next_fire_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
            """, (rs, row) -> new Due(rs.getLong("id"), rs.getObject("next_fire_at", OffsetDateTime.class),
                rs.getString("cron"), rs.getString("misfire_policy"), rs.getInt("catch_up_limit"),
                rs.getInt("grace_seconds"), rs.getInt("max_attempts")), now);
        if (due.isEmpty()) {
            return false;
        }
        Due schedule = due.getFirst();
        OffsetDateTime fire = schedule.fire();
        CronExpression cron = schedule.cron() == null ? null : CronExpression.parse(schedule.cron());
        boolean skip = schedule.policy().equals("SKIP");
        if (cron != null && skip) {
            OffsetDateTime cutoff = now.minusSeconds(schedule.grace());
            if (fire.isBefore(cutoff)) {
                fire = next(cron, cutoff.minusNanos(1));
            }
        }
        for (int count = 0; fire != null && !fire.isAfter(now) && count < (skip ? 100 : schedule.limit()); count++) {
            db.update("""
                INSERT INTO runs(schedule_id, scheduled_at, trigger_type, max_attempts)
                VALUES (?, ?, 'SCHEDULED', ?) ON CONFLICT DO NOTHING
                """, schedule.id(), fire, schedule.attempts());
            fire = cron == null ? null : next(cron, fire);
        }
        if (cron != null && !skip && fire != null && !fire.isAfter(now)) {
            fire = next(cron, now);
        }
        db.update("UPDATE schedules SET next_fire_at = ? WHERE id = ?", fire, schedule.id());
        return true;
    }
}
