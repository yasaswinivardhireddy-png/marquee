package io.github.yasaswinivardhireddy.marquee.payments;

/** A charge; the processor treats retries with the same idempotency key as the same charge. */
public record ChargeRequest(String idempotencyKey, String token, long amountMinor, String currency) {
}
