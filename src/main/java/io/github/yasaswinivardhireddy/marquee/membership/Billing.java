package io.github.yasaswinivardhireddy.marquee.membership;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

/** Billing arithmetic: calendar-month periods and time-based proration, in integer minor units. */
public final class Billing {

    private Billing() {
    }

    /** One calendar month later in UTC (Jan 31 becomes Feb 28 or 29). */
    public static Instant plusMonth(Instant t) {
        return t.atZone(ZoneOffset.UTC).plusMonths(1).toInstant();
    }

    /**
     * The charge for upgrading at {@code at}: the price difference for the unused part of the current period,
     * rounded half up. Downgrades and changes outside the period cost nothing.
     */
    public static long prorate(long oldPrice, long newPrice, Instant periodStart, Instant periodEnd, Instant at) {
        long total = Duration.between(periodStart, periodEnd).toSeconds();
        if (newPrice <= oldPrice || total <= 0) {
            return 0;
        }
        long remaining = Math.max(0, Math.min(total, Duration.between(at, periodEnd).toSeconds()));
        return BigDecimal.valueOf(newPrice - oldPrice)
                .multiply(BigDecimal.valueOf(remaining))
                .divide(BigDecimal.valueOf(total), 0, RoundingMode.HALF_UP)
                .longValueExact();
    }
}
