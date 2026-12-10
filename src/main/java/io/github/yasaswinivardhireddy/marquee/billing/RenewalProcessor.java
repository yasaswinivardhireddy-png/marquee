package io.github.yasaswinivardhireddy.marquee.billing;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.yasaswinivardhireddy.marquee.catalog.Catalog;
import io.github.yasaswinivardhireddy.marquee.common.Failpoints;
import io.github.yasaswinivardhireddy.marquee.common.MarqueeClock;
import io.github.yasaswinivardhireddy.marquee.common.MarqueeProperties;
import io.github.yasaswinivardhireddy.marquee.events.Outbox;
import io.github.yasaswinivardhireddy.marquee.membership.Billing;
import io.github.yasaswinivardhireddy.marquee.membership.Invoices;
import io.github.yasaswinivardhireddy.marquee.membership.Subscription;
import io.github.yasaswinivardhireddy.marquee.membership.Subscriptions;
import io.github.yasaswinivardhireddy.marquee.payments.ChargeRequest;
import io.github.yasaswinivardhireddy.marquee.payments.ChargeResult;
import io.github.yasaswinivardhireddy.marquee.payments.PaymentGateway;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Renews one claimed subscription. The charge happens between two short transactions and is keyed by
 * {@code renewal:<invoice>:<attempt>}: if this worker dies after charging, another worker re-runs the same attempt
 * with the same key and the processor returns the original result, so a member is never charged twice.
 * Unknown outcomes (timeouts) keep the attempt number; only definitive declines move dunning forward.
 */
@Component
public class RenewalProcessor {

    private record Pending(Subscription sub, Invoices.Invoice invoice) {
    }

    private final TransactionTemplate tx;
    private final Subscriptions subscriptions;
    private final Invoices invoices;
    private final Catalog catalog;
    private final Outbox outbox;
    private final PaymentGateway gateway;
    private final MarqueeClock clock;
    private final Failpoints failpoints;
    private final MeterRegistry meters;
    private final MarqueeProperties.Billing config;

    public RenewalProcessor(TransactionTemplate tx, Subscriptions subscriptions, Invoices invoices, Catalog catalog,
                            Outbox outbox, PaymentGateway gateway, MarqueeClock clock, Failpoints failpoints,
                            MeterRegistry meters, MarqueeProperties props) {
        this.tx = tx;
        this.subscriptions = subscriptions;
        this.invoices = invoices;
        this.catalog = catalog;
        this.outbox = outbox;
        this.gateway = gateway;
        this.clock = clock;
        this.failpoints = failpoints;
        this.meters = meters;
        this.config = props.billing();
    }

    public void process(UUID subscriptionId, String worker) {
        Pending pending = tx.execute(status -> prepare(subscriptionId, worker));
        if (pending == null) {
            return;
        }
        int attempt = pending.invoice().attempts() + 1;
        String key = "renewal:" + pending.invoice().id() + ":" + attempt;
        ChargeResult result = gateway.charge(new ChargeRequest(key, pending.sub().paymentToken(),
                pending.invoice().amountMinor(), pending.invoice().currency()));
        failpoints.hit("after-charge");
        tx.executeWithoutResult(status -> record(subscriptionId, worker, pending.invoice().id(), attempt, key, result));
    }

    private Pending prepare(UUID id, String worker) {
        Optional<Subscription> owned = subscriptions.lockOwned(id, worker);
        if (owned.isEmpty()) {
            return null;
        }
        Subscription sub = owned.get();
        Instant now = clock.instant();
        if (sub.cancelAtPeriodEnd() && !now.isBefore(sub.periodEnd())) {
            subscriptions.cancel(sub.id());
            outbox.append(sub.memberId(), "MEMBERSHIP_CANCELLED", Map.of("reason", "member-request"));
            return null;
        }
        if (sub.partnerBilled()) {
            Instant end = Billing.plusMonth(sub.periodEnd());
            subscriptions.partnerRollover(sub.id(), sub.periodEnd(), end);
            return null;
        }
        long price = catalog.price(sub.nextPlanCode(), sub.country()).orElseThrow().amountMinor();
        Invoices.Invoice invoice = invoices.renewalFor(sub, price, now);
        if (invoice.paid()) {
            completeRenewal(sub, invoice, now);
            return null;
        }
        return new Pending(sub, invoice);
    }

    private void record(UUID id, String worker, UUID invoiceId, int attempt, String key, ChargeResult result) {
        Optional<Subscription> owned = subscriptions.lockOwned(id, worker);
        if (owned.isEmpty()) {
            return;
        }
        Subscription sub = owned.get();
        Invoices.Invoice invoice = invoices.lock(invoiceId);
        Instant now = clock.instant();
        if (invoice.paid()) {
            completeRenewal(sub, invoice, now);
            return;
        }
        switch (result.outcome()) {
            case SUCCEEDED -> {
                invoices.recordPayment(invoiceId, attempt, key, result, now);
                invoices.markPaid(invoiceId, now);
                completeRenewal(sub, invoices.lock(invoiceId), now);
            }
            case SOFT_DECLINE -> {
                invoices.recordPayment(invoiceId, attempt, key, result, now);
                int attempts = invoices.recordDecline(invoiceId);
                dunning(sub, invoiceId, attempts, result, now);
            }
            case HARD_DECLINE -> {
                invoices.recordPayment(invoiceId, attempt, key, result, now);
                invoices.recordDecline(invoiceId);
                subscriptions.hold(sub.id());
                outbox.append(sub.memberId(), "PAYMENT_FAILED", failure(result, attempt, null));
                outbox.append(sub.memberId(), "MEMBERSHIP_ON_HOLD", Map.of("reason", result.declineCode()));
                meters.counter("marquee.renewals", "result", "hard_decline").increment();
            }
            case ERROR -> {
                subscriptions.release(sub.id(), now.plus(config.errorBackoff()));
                meters.counter("marquee.renewals", "result", "retry_later").increment();
            }
        }
    }

    /** A late payment (after dunning) starts the new period when it succeeds; an on-time one keeps the billing day. */
    private void completeRenewal(Subscription sub, Invoices.Invoice invoice, Instant now) {
        Instant start = invoice.attempts() == 0 ? invoice.dueAt() : invoice.paidAt();
        Instant end = Billing.plusMonth(start);
        subscriptions.renewed(sub.id(), invoice.planCode(), start, end);
        outbox.append(sub.memberId(), "RENEWED", Map.of("invoiceId", invoice.id().toString(),
                "amountMinor", invoice.amountMinor(), "currency", invoice.currency(), "periodEnd", end.toString()));
        meters.counter("marquee.renewals", "result", "paid").increment();
    }

    private void dunning(Subscription sub, UUID invoiceId, int attempts, ChargeResult result, Instant now) {
        if (attempts >= config.maxAttempts()) {
            invoices.markFailed(invoiceId);
            subscriptions.cancel(sub.id());
            outbox.append(sub.memberId(), "MEMBERSHIP_CANCELLED", Map.of("reason", "payment-failed"));
            meters.counter("marquee.renewals", "result", "cancelled").increment();
            return;
        }
        List<Duration> schedule = config.retrySchedule();
        Instant retryAt = now.plus(schedule.get(attempts - 1));
        subscriptions.scheduleRetry(sub.id(), retryAt, now.plus(config.gracePeriod()));
        outbox.append(sub.memberId(), "PAYMENT_FAILED", failure(result, attempts, retryAt));
        meters.counter("marquee.renewals", "result", "soft_decline").increment();
    }

    private static Map<String, Object> failure(ChargeResult result, int attempt, Instant retryAt) {
        Map<String, Object> data = new HashMap<>();
        data.put("declineCode", result.declineCode());
        data.put("attempt", attempt);
        if (retryAt != null) {
            data.put("retryAt", retryAt.toString());
        }
        return data;
    }
}
