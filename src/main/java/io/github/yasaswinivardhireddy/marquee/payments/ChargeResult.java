package io.github.yasaswinivardhireddy.marquee.payments;

/**
 * Outcome of a charge. {@code ERROR} means the outcome is unknown (timeouts, processor outages): callers must retry
 * with the same idempotency key rather than assume the charge failed.
 */
public record ChargeResult(Outcome outcome, String processorRef, String declineCode) {

    public enum Outcome { SUCCEEDED, SOFT_DECLINE, HARD_DECLINE, ERROR }

    public static ChargeResult error(String reason) {
        return new ChargeResult(Outcome.ERROR, null, reason);
    }

    public boolean succeeded() {
        return outcome == Outcome.SUCCEEDED;
    }
}
