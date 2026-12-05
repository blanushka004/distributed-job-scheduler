package dev.scheduler;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "scheduler.enabled", havingValue = "true")
class SchedulerLoop {
    private final Schedules schedules;

    SchedulerLoop(Schedules schedules) {
        this.schedules = schedules;
    }

    @Scheduled(fixedDelayString = "${scheduler.poll-ms:250}")
    void tick() {
        for (int i = 0; i < 100 && schedules.materializeOne(); i++) {
            // Each schedule is processed in its own transaction.
        }
    }
}
