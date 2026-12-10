package io.github.yasaswinivardhireddy.marquee.membership;

import java.time.Instant;
import java.util.UUID;

/** A member's membership as the API returns it. */
public record Membership(
        UUID memberId,
        String email,
        String country,
        String status,
        String plan,
        String pendingPlan,
        String billingSource,
        long priceMinor,
        String currency,
        Instant periodStart,
        Instant periodEnd,
        Instant nextBillingAt,
        boolean cancelAtPeriodEnd,
        long version) {
}
