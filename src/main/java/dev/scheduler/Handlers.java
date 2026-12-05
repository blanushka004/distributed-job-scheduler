package dev.scheduler;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
class Handlers {
    @FunctionalInterface
    interface Handler {
        Object run(Claims.Claim claim, JsonNode payload) throws InterruptedException;
    }

    private final Map<String, Handler> registered = Map.of("statement", this::statement, "test", this::test);

    Object run(Claims.Claim claim, JsonNode payload) throws InterruptedException {
        return registered.get(claim.handler()).run(claim, payload);
    }

    private Object statement(Claims.Claim claim, JsonNode payload) {
        String account = payload.path("accountId").asText();
        YearMonth period = YearMonth.from(claim.scheduledAt().withOffsetSameInstant(ZoneOffset.UTC));
        BigDecimal balance = payload.path("openingBalance").isMissingNode()
            ? BigDecimal.ZERO : payload.path("openingBalance").decimalValue();
        BigDecimal opening = balance;
        var entries = new ArrayList<Map<String, Object>>();
        for (JsonNode entry : payload.path("entries")) {
            BigDecimal amount = entry.path("amount").decimalValue();
            balance = balance.add(amount);
            entries.add(Map.of("description", entry.path("description").asText(), "amount", amount));
        }
        return Map.of("accountId", account, "period", period.toString(), "entries", entries,
            "openingBalance", opening, "closingBalance", balance);
    }

    private Object test(Claims.Claim claim, JsonNode payload) throws InterruptedException {
        Thread.sleep(payload.path("delayMs").asLong());
        if (claim.token() <= payload.path("failAttempts").asLong()) {
            throw new IllegalStateException("Requested test failure on attempt " + claim.token());
        }
        return Map.of("runId", claim.runId(), "attempt", claim.token());
    }
}
