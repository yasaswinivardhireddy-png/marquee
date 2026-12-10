package io.github.yasaswinivardhireddy.marquee.membership;

import java.time.Instant;
import java.util.UUID;

public record Subscription(
        UUID id,
        UUID memberId,
        String planCode,
        String pendingPlanCode,
        String status,
        String billingSource,
        String partnerCode,
        String partnerRef,
        String paymentToken,
        String country,
        String currency,
        Instant periodStart,
        Instant periodEnd,
        boolean cancelAtPeriodEnd,
        Instant graceUntil,
        Instant nextAttemptAt,
        String leaseOwner,
        Instant leaseUntil,
        long version) {

    public static final String PENDING = "PENDING";
    public static final String ACTIVE = "ACTIVE";
    public static final String ON_HOLD = "ON_HOLD";
    public static final String CANCELLED = "CANCELLED";
    public static final String DECLINED = "DECLINED";

    public boolean partnerBilled() {
        return "PARTNER".equals(billingSource);
    }

    /** The plan the next renewal bills: a scheduled downgrade takes effect then. */
    public String nextPlanCode() {
        return pendingPlanCode != null ? pendingPlanCode : planCode;
    }
}
