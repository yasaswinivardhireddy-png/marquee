package io.github.yasaswinivardhireddy.marquee.common;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;

/**
 * UTC clock with an adjustable offset, so that tests and simulations can move time forward to billing dates.
 * In production the offset stays zero.
 */
public class MarqueeClock extends Clock {

    private final AtomicLong offsetSeconds = new AtomicLong();

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return ZoneOffset.UTC.equals(zone) ? this : Clock.offset(Clock.system(zone), Duration.ofSeconds(offsetSeconds.get()));
    }

    @Override
    public Instant instant() {
        return Instant.now().plusSeconds(offsetSeconds.get());
    }

    public void advance(Duration duration) {
        offsetSeconds.addAndGet(duration.toSeconds());
    }

    public void setOffsetSeconds(long seconds) {
        offsetSeconds.set(seconds);
    }

    public long offsetSeconds() {
        return offsetSeconds.get();
    }
}
