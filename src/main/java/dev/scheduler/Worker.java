package dev.scheduler;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "worker.enabled", havingValue = "true")
class Worker {
    private final Logger log = LoggerFactory.getLogger(Worker.class);
    private final ScheduledExecutorService heartbeats = Executors.newSingleThreadScheduledExecutor();
    private final Claims claims;
    private final Handlers handlers;
    private final ObjectMapper json;
    @Value("${worker.id:}") private String id;
    @Value("${worker.lease-ms:6000}") private long leaseMs;
    @Value("${worker.heartbeat-ms:1500}") private long heartbeatMs;
    @Value("${worker.demo-gate:}") private String gate;

    Worker(Claims claims, Handlers handlers, ObjectMapper json) {
        this.claims = claims;
        this.handlers = handlers;
        this.json = json;
    }

    @PostConstruct
    void configure() {
        if (heartbeatMs < 1 || leaseMs / 2 < heartbeatMs) {
            throw new IllegalArgumentException("Worker heartbeat must be positive and at most half the lease");
        }
        if (id.isBlank()) {
            id = "worker-" + UUID.randomUUID();
        }
    }

    @Scheduled(fixedDelayString = "${worker.recovery-poll-ms:150}")
    void recover() {
        for (int i = 0; i < 100 && claims.recoverOne(); i++) {
            // Recovery continues while this worker is executing a handler.
        }
    }

    @Scheduled(fixedDelayString = "${worker.poll-ms:150}")
    void tick() throws InterruptedException {
        for (int i = 0; i < 100 && !Thread.currentThread().isInterrupted(); i++) {
            Claims.Claim claim = claims.claim(id, leaseMs);
            if (claim == null) {
                break;
            }
            execute(claim);
        }
    }

    private void execute(Claims.Claim claim) throws InterruptedException {
        var heartbeat = heartbeats.scheduleAtFixedRate(() -> {
            try {
                claims.heartbeat(claim, leaseMs);
            } catch (RuntimeException ex) {
                log.warn("Heartbeat failed for run {}", claim.runId(), ex);
            }
        }, heartbeatMs, heartbeatMs, TimeUnit.MILLISECONDS);
        try {
            String result;
            try {
                Object value = handlers.run(claim, json.readTree(claim.payload()));
                result = json.writeValueAsString(value);
                if (!gate.isBlank()) {
                    claims.readyToCommit(claim);
                    while (!Files.exists(Path.of(gate))) {
                        Thread.sleep(40);
                    }
                }
            } catch (InterruptedException ex) {
                throw ex;
            } catch (Exception ex) {
                claims.reportFailure(claim, ex.toString());
                return;
            }
            if (!claims.complete(claim, result)) {
                log.info("Rejected stale completion for run {}, attempt {}", claim.runId(), claim.token());
            }
        } finally {
            heartbeat.cancel(false);
        }
    }

    @PreDestroy
    void stop() {
        heartbeats.shutdownNow();
    }
}
