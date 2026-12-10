package io.github.yasaswinivardhireddy.marquee.membership;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import io.github.yasaswinivardhireddy.marquee.common.MarqueeClock;
import io.github.yasaswinivardhireddy.marquee.common.MarqueeProperties;

/** Finishes sign-ups that a crash or a lost client left half done, so a charged card always gets a membership. */
@Component
public class SignupRecovery {

    private static final Logger log = LoggerFactory.getLogger(SignupRecovery.class);

    private final IdempotencyStore idempotency;
    private final SignupService signups;
    private final MarqueeClock clock;
    private final MarqueeProperties props;

    public SignupRecovery(IdempotencyStore idempotency, SignupService signups, MarqueeClock clock, MarqueeProperties props) {
        this.idempotency = idempotency;
        this.signups = signups;
        this.clock = clock;
        this.props = props;
    }

    @Scheduled(fixedDelay = 5000)
    public void poll() {
        if (props.background().enabled()) {
            recover();
        }
    }

    public int recover() {
        int recovered = 0;
        var cutoff = clock.instant().minus(props.signup().staleAfter());
        for (IdempotencyStore.Entry entry : idempotency.stale(SignupService.SCOPE, cutoff, 50)) {
            try {
                signups.finish(entry.key(), entry.resourceId());
                recovered++;
            } catch (RuntimeException e) {
                log.warn("could not finish sign-up {}: {}", entry.key(), e.getMessage());
            }
        }
        return recovered;
    }
}
