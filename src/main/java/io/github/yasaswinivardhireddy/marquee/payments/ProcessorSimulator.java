package io.github.yasaswinivardhireddy.marquee.payments;

import static io.github.yasaswinivardhireddy.marquee.common.Db.ts;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.github.yasaswinivardhireddy.marquee.common.MarqueeClock;
import io.github.yasaswinivardhireddy.marquee.common.MarqueeProperties;

/**
 * A payment processor simulator with the guarantee real processors give: one charge per idempotency key. Tokens
 * choose the behavior: {@code tok_visa} succeeds, {@code tok_insufficient_funds} soft-declines, {@code tok_expired}
 * hard-declines, {@code tok_flaky} fails once with 503, {@code tok_slow} answers after the client has timed out, and
 * {@code tok_succeed_on_attempt_N} soft-declines until billing attempt N.
 */
@RestController
@RequestMapping("/sim/processor")
@ConditionalOnProperty(name = "marquee.sim.enabled", havingValue = "true")
public class ProcessorSimulator {

    public record ChargeBody(String token, long amountMinor, String currency) {
    }

    private record Charge(String idempotencyKey, String outcome, String declineCode, String processorRef) {
    }

    private record Decision(String outcome, String declineCode) {
    }

    private final JdbcClient jdbc;
    private final MarqueeClock clock;
    private final MarqueeProperties.Sim config;
    private final Set<String> flakySeen = ConcurrentHashMap.newKeySet();

    public ProcessorSimulator(JdbcClient jdbc, MarqueeClock clock, MarqueeProperties props) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.config = props.sim();
    }

    @PostMapping("/charges")
    public ResponseEntity<Map<String, Object>> charge(@RequestHeader("Idempotency-Key") String key,
                                                      @RequestBody ChargeBody body) throws InterruptedException {
        Optional<Charge> existing = find(key);
        if (existing.isPresent()) {
            return respond(existing.get());
        }
        if (config.errorRate() > 0 && ThreadLocalRandom.current().nextDouble() < config.errorRate()) {
            return ResponseEntity.status(503).build();
        }
        if ("tok_flaky".equals(body.token()) && flakySeen.add(key)) {
            return ResponseEntity.status(503).build();
        }
        if ("tok_slow".equals(body.token())) {
            Thread.sleep(config.slowDelay());
        }
        Decision d = decide(body.token(), key);
        jdbc.sql("""
                        insert into sim_charges (idempotency_key, token, amount_minor, currency, outcome, decline_code,
                                                 processor_ref, created_at)
                        values (:key, :token, :amount, :currency, :outcome, :decline, :ref, :at)
                        on conflict (idempotency_key) do nothing""")
                .param("key", key)
                .param("token", body.token())
                .param("amount", body.amountMinor())
                .param("currency", body.currency())
                .param("outcome", d.outcome())
                .param("decline", d.declineCode())
                .param("ref", "ch_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20))
                .param("at", ts(clock.instant()))
                .update();
        return respond(find(key).orElseThrow());
    }

    private static Decision decide(String token, String key) {
        switch (token) {
            case "tok_insufficient_funds":
                return new Decision("SOFT_DECLINE", "insufficient_funds");
            case "tok_do_not_honor":
                return new Decision("SOFT_DECLINE", "do_not_honor");
            case "tok_expired":
                return new Decision("HARD_DECLINE", "expired_card");
            case "tok_stolen":
                return new Decision("HARD_DECLINE", "stolen_card");
            default:
                break;
        }
        if (token.startsWith("tok_succeed_on_attempt_")) {
            int needed = Integer.parseInt(token.substring("tok_succeed_on_attempt_".length()));
            String last = key.substring(key.lastIndexOf(':') + 1);
            int attempt = !last.isEmpty() && last.chars().allMatch(Character::isDigit) ? Integer.parseInt(last) : 1;
            return attempt >= needed ? new Decision("SUCCEEDED", null) : new Decision("SOFT_DECLINE", "insufficient_funds");
        }
        return token.startsWith("tok_") ? new Decision("SUCCEEDED", null) : new Decision("HARD_DECLINE", "invalid_token");
    }

    private Optional<Charge> find(String key) {
        return jdbc.sql("select idempotency_key, outcome, decline_code, processor_ref from sim_charges where idempotency_key = :k")
                .param("k", key).query(Charge.class).optional();
    }

    private static ResponseEntity<Map<String, Object>> respond(Charge c) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotencyKey", c.idempotencyKey());
        body.put("outcome", c.outcome());
        body.put("processorRef", c.processorRef());
        body.put("declineCode", c.declineCode());
        return ResponseEntity.status("SUCCEEDED".equals(c.outcome()) ? 200 : 402).body(body);
    }
}
