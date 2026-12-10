package io.github.yasaswinivardhireddy.marquee.partners;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.yasaswinivardhireddy.marquee.catalog.Catalog;
import io.github.yasaswinivardhireddy.marquee.common.ApiException;
import io.github.yasaswinivardhireddy.marquee.common.MarqueeClock;
import io.github.yasaswinivardhireddy.marquee.events.Outbox;
import io.github.yasaswinivardhireddy.marquee.membership.Billing;
import io.github.yasaswinivardhireddy.marquee.membership.Members;
import io.github.yasaswinivardhireddy.marquee.membership.Membership;
import io.github.yasaswinivardhireddy.marquee.membership.MembershipService;
import io.github.yasaswinivardhireddy.marquee.membership.Subscription;
import io.github.yasaswinivardhireddy.marquee.membership.Subscriptions;

/** Memberships sold and billed by partners (for example a telecom bundle). Marquee never charges these members. */
@Service
public class PartnerService {

    public record Activation(String partnerRef, String email, String country, String plan) {
    }

    public record Result(Membership membership, boolean created) {
    }

    private final TransactionTemplate tx;
    private final Catalog catalog;
    private final Members members;
    private final Subscriptions subscriptions;
    private final MembershipService memberships;
    private final Outbox outbox;
    private final MarqueeClock clock;

    public PartnerService(TransactionTemplate tx, Catalog catalog, Members members, Subscriptions subscriptions,
                          MembershipService memberships, Outbox outbox, MarqueeClock clock) {
        this.tx = tx;
        this.catalog = catalog;
        this.members = members;
        this.subscriptions = subscriptions;
        this.memberships = memberships;
        this.outbox = outbox;
        this.clock = clock;
    }

    /** Idempotent by the partner's reference: repeating an activation returns the existing membership. */
    public Result activate(String partner, Activation req) {
        Catalog.Price price = catalog.price(req.plan(), req.country()).orElseThrow(() -> new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "plan-unavailable", "Plan " + req.plan() + " is not offered in " + req.country()));
        try {
            return tx.execute(status -> {
                var existing = subscriptions.findByPartnerRef(partner, req.partnerRef());
                if (existing.isPresent()) {
                    return new Result(memberships.view(existing.get().memberId()), false);
                }
                Instant now = clock.instant();
                UUID memberId = UUID.randomUUID();
                members.insert(memberId, req.email(), req.country(), "ACTIVE", now);
                Instant end = Billing.plusMonth(now);
                subscriptions.insert(UUID.randomUUID(), memberId, req.plan(), Subscription.ACTIVE, "PARTNER", partner,
                        req.partnerRef(), null, req.country(), price.currency(), now, end, end);
                outbox.append(memberId, "PARTNER_ACTIVATED", Map.of("partner", partner, "plan", req.plan()));
                return new Result(memberships.view(memberId), true);
            });
        } catch (DuplicateKeyException e) {
            // Either a concurrent activation with the same reference won the race, or the email already has a membership.
            return subscriptions.findByPartnerRef(partner, req.partnerRef())
                    .map(s -> new Result(memberships.view(s.memberId()), false))
                    .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "email-taken",
                            "A membership already exists for this email"));
        }
    }

    public Membership deactivate(String partner, String partnerRef) {
        return tx.execute(status -> {
            Subscription sub = subscriptions.lockByPartnerRef(partner, partnerRef).orElseThrow(() ->
                    new ApiException(HttpStatus.NOT_FOUND, "unknown-partner-ref", "No activation " + partnerRef));
            if (Subscription.ACTIVE.equals(sub.status()) && !sub.cancelAtPeriodEnd()) {
                subscriptions.setCancelAtPeriodEnd(sub.id(), true);
                outbox.append(sub.memberId(), "CANCELLATION_SCHEDULED", Map.of("endsAt", sub.periodEnd().toString(),
                        "partner", partner));
            }
            return memberships.view(sub.memberId());
        });
    }
}
