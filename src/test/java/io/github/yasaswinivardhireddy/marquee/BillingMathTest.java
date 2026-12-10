package io.github.yasaswinivardhireddy.marquee;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import io.github.yasaswinivardhireddy.marquee.common.ApiException;
import io.github.yasaswinivardhireddy.marquee.common.MarqueeProperties;
import io.github.yasaswinivardhireddy.marquee.membership.Billing;
import io.github.yasaswinivardhireddy.marquee.partners.PartnerSignature;

class BillingMathTest {

    private static final Instant START = Instant.parse("2026-01-31T10:00:00Z");

    @Test
    void periodsAreCalendarMonths() {
        assertThat(Billing.plusMonth(START)).isEqualTo(Instant.parse("2026-02-28T10:00:00Z"));
        assertThat(Billing.plusMonth(Instant.parse("2028-01-31T00:00:00Z"))).isEqualTo(Instant.parse("2028-02-29T00:00:00Z"));
        assertThat(Billing.plusMonth(Instant.parse("2026-12-15T08:30:00Z"))).isEqualTo(Instant.parse("2027-01-15T08:30:00Z"));
    }

    @Test
    void upgradesArePricedForTheUnusedPartOfThePeriod() {
        Instant start = Instant.parse("2026-04-01T00:00:00Z");
        Instant end = Instant.parse("2026-05-01T00:00:00Z");
        assertThat(Billing.prorate(1599, 2299, start, end, start)).isEqualTo(700);
        assertThat(Billing.prorate(1599, 2299, start, end, Instant.parse("2026-04-16T00:00:00Z"))).isEqualTo(350);
        assertThat(Billing.prorate(1599, 2299, start, end, Instant.parse("2026-04-21T00:00:00Z"))).isEqualTo(233);
        assertThat(Billing.prorate(1599, 2299, start, end, end)).isZero();
        assertThat(Billing.prorate(2299, 999, start, end, start)).as("downgrades cost nothing").isZero();
        assertThat(Billing.prorate(999, 2299, start, end, Instant.parse("2026-03-01T00:00:00Z"))).isEqualTo(1300);
    }

    @Test
    void partnerSignaturesCoverTheTimestampAndTheBody() {
        var props = new MarqueeProperties(null, "system", null, null, null, null, null, null,
                java.util.Map.of("TELCO1", new MarqueeProperties.Partner("s3cret")));
        var verifier = new PartnerSignature(props);
        Instant now = Instant.parse("2026-12-01T00:00:00Z");
        String ts = String.valueOf(now.getEpochSecond());
        String sig = PartnerSignature.sign("s3cret", ts, "{\"a\":1}");

        verifier.verify("TELCO1", ts, sig, "{\"a\":1}", now);
        verifier.verify("TELCO1", ts, sig.toUpperCase(), "{\"a\":1}", now.plusSeconds(299));
        assertThatThrownBy(() -> verifier.verify("TELCO1", ts, sig, "{\"a\":2}", now))
                .isInstanceOf(ApiException.class).hasMessageContaining("Signature");
        assertThatThrownBy(() -> verifier.verify("TELCO1", ts, sig, "{\"a\":1}", now.plusSeconds(301)))
                .isInstanceOf(ApiException.class).hasMessageContaining("window");
        assertThatThrownBy(() -> verifier.verify("OTHER", ts, sig, "{\"a\":1}", now))
                .isInstanceOf(ApiException.class).hasMessageContaining("Unknown partner");
    }
}
