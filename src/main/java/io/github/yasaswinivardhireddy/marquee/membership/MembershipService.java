package io.github.yasaswinivardhireddy.marquee.membership;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.yasaswinivardhireddy.marquee.catalog.Catalog;
import io.github.yasaswinivardhireddy.marquee.common.ApiException;
import io.github.yasaswinivardhireddy.marquee.common.MarqueeClock;
import io.github.yasaswinivardhireddy.marquee.events.Outbox;

/** Membership changes made by members: plan changes, cancellation, and payment method updates. */
@Service
public class MembershipService {

    private final TransactionTemplate tx;
    private final Catalog catalog;
    private final Members members;
    private final Subscriptions subscriptions;
    private final Invoices invoices;
    private final Outbox outbox;
    private final MarqueeClock clock;

    public MembershipService(TransactionTemplate tx, Catalog catalog, Members members, Subscriptions subscriptions,
                             Invoices invoices, Outbox outbox, MarqueeClock clock) {
        this.tx = tx;
        this.catalog = catalog;
        this.members = members;
        this.subscriptions = subscriptions;
        this.invoices = invoices;
        this.outbox = outbox;
        this.clock = clock;
    }

    public Membership view(UUID memberId) {
        Members.Member member = members.find(memberId).orElseThrow(MembershipService::notFound);
        Subscription sub = subscriptions.findByMember(memberId).orElseThrow(MembershipService::notFound);
        long price = catalog.price(sub.nextPlanCode(), sub.country()).map(Catalog.Price::amountMinor).orElse(0L);
        boolean billed = Subscription.ACTIVE.equals(sub.status()) || Subscription.ON_HOLD.equals(sub.status());
        return new Membership(memberId, member.email(), member.country(), sub.status(), sub.planCode(),
                sub.pendingPlanCode(), sub.billingSource(), price, sub.currency(), sub.periodStart(), sub.periodEnd(),
                billed && !sub.cancelAtPeriodEnd() ? sub.nextAttemptAt() : null, sub.cancelAtPeriodEnd(), sub.version());
    }

    /**
     * Upgrades start now and add a prorated charge to the next invoice; downgrades start at the next billing date.
     * {@code expectedVersion} (from If-Match) rejects changes based on a stale read.
     */
    public Membership changePlan(UUID memberId, String plan, Long expectedVersion) {
        return tx.execute(status -> {
            Subscription sub = lockActive(memberId, expectedVersion);
            if (sub.partnerBilled()) {
                throw new ApiException(HttpStatus.CONFLICT, "partner-billed", "Plan changes for this membership go through the partner");
            }
            Catalog.Plan current = catalog.plan(sub.planCode()).orElseThrow();
            Catalog.Plan target = catalog.plan(plan).orElseThrow(() ->
                    new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "unknown-plan", "Unknown plan " + plan));
            long oldPrice = price(sub.planCode(), sub.country());
            long newPrice = price(plan, sub.country());
            Instant now = clock.instant();
            Map<String, Object> data = new HashMap<>(Map.of("from", current.code(), "to", target.code()));
            if (target.rank() == current.rank()) {
                if (sub.pendingPlanCode() != null) {
                    subscriptions.schedulePlan(sub.id(), null);
                }
            } else if (target.rank() > current.rank()) {
                long prorated = Billing.prorate(oldPrice, newPrice, sub.periodStart(), sub.periodEnd(), now);
                if (prorated > 0) {
                    invoices.addAdjustment(sub.id(), prorated, "upgrade " + current.code() + " to " + target.code(), now);
                }
                subscriptions.changePlanNow(sub.id(), target.code());
                data.put("proratedMinor", prorated);
                outbox.append(memberId, "PLAN_CHANGED", data);
            } else {
                subscriptions.schedulePlan(sub.id(), target.code());
                data.put("effectiveAt", sub.periodEnd().toString());
                outbox.append(memberId, "PLAN_CHANGE_SCHEDULED", data);
            }
            return view(memberId);
        });
    }

    public Membership cancel(UUID memberId, Long expectedVersion) {
        return tx.execute(status -> {
            Subscription sub = lock(memberId, expectedVersion);
            switch (sub.status()) {
                case Subscription.ACTIVE -> {
                    if (!sub.cancelAtPeriodEnd()) {
                        subscriptions.setCancelAtPeriodEnd(sub.id(), true);
                        outbox.append(memberId, "CANCELLATION_SCHEDULED", Map.of("endsAt", sub.periodEnd().toString()));
                    }
                }
                case Subscription.ON_HOLD -> {
                    subscriptions.cancel(sub.id());
                    outbox.append(memberId, "MEMBERSHIP_CANCELLED", Map.of("reason", "member-request"));
                }
                default -> throw new ApiException(HttpStatus.CONFLICT, "not-cancellable", "Membership is " + sub.status());
            }
            return view(memberId);
        });
    }

    public Membership resume(UUID memberId, Long expectedVersion) {
        return tx.execute(status -> {
            Subscription sub = lockActive(memberId, expectedVersion);
            if (sub.cancelAtPeriodEnd()) {
                subscriptions.setCancelAtPeriodEnd(sub.id(), false);
                outbox.append(memberId, "CANCELLATION_REVOKED", Map.of());
            }
            return view(memberId);
        });
    }

    /** A new payment method retries an overdue invoice right away instead of waiting for the next dunning attempt. */
    public Membership updatePaymentMethod(UUID memberId, String token, Long expectedVersion) {
        return tx.execute(status -> {
            Subscription sub = lock(memberId, expectedVersion);
            if (sub.partnerBilled()) {
                throw new ApiException(HttpStatus.CONFLICT, "partner-billed", "This membership is billed by a partner");
            }
            if (!Subscription.ACTIVE.equals(sub.status()) && !Subscription.ON_HOLD.equals(sub.status())) {
                throw new ApiException(HttpStatus.CONFLICT, "not-active", "Membership is " + sub.status());
            }
            boolean overdue = Subscription.ON_HOLD.equals(sub.status()) || invoices.hasOpenRenewalInDunning(sub.id());
            subscriptions.updatePaymentToken(sub.id(), token, overdue ? clock.instant() : null);
            outbox.append(memberId, "PAYMENT_METHOD_UPDATED", Map.of("retryNow", overdue));
            return view(memberId);
        });
    }

    private Subscription lockActive(UUID memberId, Long expectedVersion) {
        Subscription sub = lock(memberId, expectedVersion);
        if (!Subscription.ACTIVE.equals(sub.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "not-active", "Membership is " + sub.status());
        }
        return sub;
    }

    private Subscription lock(UUID memberId, Long expectedVersion) {
        Subscription sub = subscriptions.lockByMember(memberId).orElseThrow(MembershipService::notFound);
        if (expectedVersion != null && expectedVersion != sub.version()) {
            throw new ApiException(HttpStatus.PRECONDITION_FAILED, "stale-version",
                    "Membership changed since version " + expectedVersion + " (now " + sub.version() + ")");
        }
        return sub;
    }

    private long price(String plan, String country) {
        return catalog.price(plan, country).map(Catalog.Price::amountMinor).orElseThrow(() ->
                new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "plan-unavailable", "Plan " + plan + " is not offered in " + country));
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "member-not-found", "No such member");
    }
}
