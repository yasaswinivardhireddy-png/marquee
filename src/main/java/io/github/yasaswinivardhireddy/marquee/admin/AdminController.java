package io.github.yasaswinivardhireddy.marquee.admin;

import static io.github.yasaswinivardhireddy.marquee.common.Db.ts;

import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.github.yasaswinivardhireddy.marquee.common.ClockConfig;
import io.github.yasaswinivardhireddy.marquee.common.MarqueeClock;

/** Simulation-only endpoints (enabled with the simulated processor): move time forward and audit billing. */
@RestController
@RequestMapping("/admin")
@ConditionalOnProperty(name = "marquee.sim.enabled", havingValue = "true")
public class AdminController {

    public record Advance(long seconds) {
    }

    private final JdbcClient jdbc;
    private final MarqueeClock clock;
    private final ObjectProvider<ClockConfig.SharedClock> sharedClock;

    public AdminController(JdbcClient jdbc, MarqueeClock clock, ObjectProvider<ClockConfig.SharedClock> sharedClock) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.sharedClock = sharedClock;
    }

    @PostMapping("/clock/advance")
    public Map<String, Object> advance(@RequestBody Advance body) {
        ClockConfig.SharedClock shared = sharedClock.getIfAvailable();
        if (shared != null) {
            shared.advance(body.seconds());
        } else {
            clock.advance(java.time.Duration.ofSeconds(body.seconds()));
        }
        return Map.of("now", clock.instant().toString(), "offsetSeconds", clock.offsetSeconds());
    }

    /**
     * Billing invariants. {@code invoicesChargedTwice} counts invoices with more than one successful processor
     * charge; {@code paidWithoutExactlyOneCharge} counts paid invoices whose processor ledger disagrees.
     */
    @GetMapping("/audit")
    public Map<String, Object> audit() {
        return jdbc.sql("""
                        select
                          (select count(*) from members where status = 'ACTIVE') as active_members,
                          (select count(*) from subscriptions
                             where status in ('ACTIVE', 'ON_HOLD') and next_attempt_at <= :now) as due_now,
                          (select count(*) from invoices where kind = 'RENEWAL') as renewal_invoices,
                          (select count(*) from invoices where kind = 'RENEWAL' and status = 'PAID') as renewals_paid,
                          (select count(*) from (
                             select split_part(idempotency_key, ':', 2) from sim_charges
                             where outcome = 'SUCCEEDED' group by 1 having count(*) > 1) d) as invoices_charged_twice,
                          (select count(*) from invoices i where i.status = 'PAID' and (
                             select count(*) from sim_charges c
                             where c.outcome = 'SUCCEEDED' and split_part(c.idempotency_key, ':', 2) = i.id::text) <> 1)
                             as paid_without_exactly_one_charge,
                          (select count(*) from sim_charges) as processor_requests_recorded,
                          (select count(*) from outbox) as events,
                          (select count(*) from outbox where published_at is null) as unpublished_events,
                          (select count(*) from notifications) as notifications""")
                .param("now", ts(clock.instant()))
                .query().singleRow();
    }
}
