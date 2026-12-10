package io.github.yasaswinivardhireddy.marquee.billing;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.yasaswinivardhireddy.marquee.common.MarqueeClock;
import io.github.yasaswinivardhireddy.marquee.common.MarqueeProperties;
import io.github.yasaswinivardhireddy.marquee.events.Outbox;
import io.github.yasaswinivardhireddy.marquee.membership.Subscriptions;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * The billing loop that runs on every instance. Instances share the work through the database: each claims a batch
 * of due subscriptions with {@code FOR UPDATE SKIP LOCKED} and a lease, so adding instances adds throughput and a
 * crashed instance's batch is picked up when its lease expires.
 */
@Component
public class BillingEngine {

    private static final Logger log = LoggerFactory.getLogger(BillingEngine.class);

    private final TransactionTemplate tx;
    private final Subscriptions subscriptions;
    private final RenewalProcessor renewals;
    private final Outbox outbox;
    private final MarqueeClock clock;
    private final MarqueeProperties props;
    private final Timer batchTimer;

    public BillingEngine(TransactionTemplate tx, Subscriptions subscriptions, RenewalProcessor renewals, Outbox outbox,
                         MarqueeClock clock, MarqueeProperties props, MeterRegistry meters) {
        this.tx = tx;
        this.subscriptions = subscriptions;
        this.renewals = renewals;
        this.outbox = outbox;
        this.clock = clock;
        this.props = props;
        this.batchTimer = meters.timer("marquee.billing.batch");
    }

    @Scheduled(fixedDelayString = "${marquee.billing.poll-interval}")
    public void poll() {
        if (props.background().enabled()) {
            sweepHolds();
            drain(props.worker());
        }
    }

    /** Processes due subscriptions until none are left for this worker. */
    public int drain(String worker) {
        int total = 0;
        int n;
        while ((n = runOnce(worker)) > 0) {
            total += n;
        }
        return total;
    }

    public int runOnce(String worker) {
        Instant now = clock.instant();
        List<UUID> claimed = subscriptions.claimDue(worker, now, props.billing().batchSize(), now.plus(props.billing().lease()));
        if (claimed.isEmpty()) {
            return 0;
        }
        batchTimer.record(() -> {
            for (UUID id : claimed) {
                try {
                    renewals.process(id, worker);
                } catch (RuntimeException e) {
                    log.warn("renewal of {} failed on {}; its lease will expire and another worker will retry: {}",
                            id, worker, e.getMessage());
                }
            }
        });
        return claimed.size();
    }

    /** Members whose grace period ended without a successful payment go on hold. */
    public int sweepHolds() {
        Integer held = tx.execute(status -> {
            List<Subscriptions.Held> rows = subscriptions.sweepHolds(clock.instant());
            rows.forEach(r -> outbox.append(r.memberId(), "MEMBERSHIP_ON_HOLD", Map.of("reason", "grace-period-ended")));
            return rows.size();
        });
        return held == null ? 0 : held;
    }
}
