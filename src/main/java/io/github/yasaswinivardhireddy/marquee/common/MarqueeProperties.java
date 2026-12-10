package io.github.yasaswinivardhireddy.marquee.common;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("marquee")
public record MarqueeProperties(
        String instanceId,
        String clock,
        Background background,
        Billing billing,
        Signup signup,
        Payments payments,
        Messaging messaging,
        Sim sim,
        Map<String, Partner> partners) {

    public record Background(boolean enabled) {
    }

    public record Billing(Duration pollInterval, int batchSize, Duration lease, List<Duration> retrySchedule,
                          Duration gracePeriod, Duration errorBackoff) {

        /** The first attempt plus one retry per entry of the schedule. */
        public int maxAttempts() {
            return retrySchedule.size() + 1;
        }
    }

    public record Signup(Duration staleAfter) {
    }

    public record Payments(String baseUrl, Duration timeout, int maxRetries) {
    }

    public record Messaging(String transport, String topic, int relayBatchSize) {
    }

    public record Sim(boolean enabled, double errorRate, Duration slowDelay) {
    }

    public record Partner(String secret) {
    }

    /** A name for this process, used as the owner of billing leases. */
    public String worker() {
        if (instanceId != null && !instanceId.isBlank()) {
            return instanceId;
        }
        return ManagementFactory.getRuntimeMXBean().getName();
    }
}
