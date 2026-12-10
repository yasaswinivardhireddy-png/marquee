package io.github.yasaswinivardhireddy.marquee.membership;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.yasaswinivardhireddy.marquee.catalog.Catalog;
import io.github.yasaswinivardhireddy.marquee.common.ApiException;
import io.github.yasaswinivardhireddy.marquee.common.Failpoints;
import io.github.yasaswinivardhireddy.marquee.common.MarqueeClock;
import io.github.yasaswinivardhireddy.marquee.common.MarqueeProperties;
import io.github.yasaswinivardhireddy.marquee.events.Outbox;
import io.github.yasaswinivardhireddy.marquee.payments.ChargeRequest;
import io.github.yasaswinivardhireddy.marquee.payments.ChargeResult;
import io.github.yasaswinivardhireddy.marquee.payments.PaymentGateway;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Sign-up in two transactions around the first charge, so no database transaction waits on the processor:
 * <ol>
 *   <li>record the idempotency key (STARTED) with a pending member, subscription and invoice;</li>
 *   <li>charge with the processor idempotency key {@code signup:<invoice>};</li>
 *   <li>activate (or decline) and store the response under the client's idempotency key.</li>
 * </ol>
 * A retry with the same key replays the stored response. If a crash leaves a sign-up STARTED, the client's retry
 * or {@link SignupRecovery} resumes it with the same processor key, so the card is charged at most once.
 */
@Service
public class SignupService {

    public static final String SCOPE = "signup";

    public record SignupRequest(
            @NotBlank @Email @Size(max = 254) String email,
            @NotBlank @Pattern(regexp = "[A-Z]{2}") String country,
            @NotBlank String plan,
            @NotBlank @Size(max = 100) String paymentToken) {
    }

    public record Result(int status, String body, boolean replayed) {

        public MediaType contentType() {
            return status < 400 ? MediaType.APPLICATION_JSON : MediaType.APPLICATION_PROBLEM_JSON;
        }
    }

    private record Started(UUID memberId, IdempotencyStore.Entry existing) {
    }

    private final TransactionTemplate tx;
    private final Catalog catalog;
    private final Members members;
    private final Subscriptions subscriptions;
    private final Invoices invoices;
    private final IdempotencyStore idempotency;
    private final Outbox outbox;
    private final PaymentGateway gateway;
    private final MembershipService memberships;
    private final MarqueeClock clock;
    private final ObjectMapper json;
    private final MeterRegistry meters;
    private final Failpoints failpoints;
    private final Duration staleAfter;

    public SignupService(TransactionTemplate tx, Catalog catalog, Members members, Subscriptions subscriptions,
                         Invoices invoices, IdempotencyStore idempotency, Outbox outbox, PaymentGateway gateway,
                         MembershipService memberships, MarqueeClock clock, ObjectMapper json, MeterRegistry meters,
                         Failpoints failpoints,
                         MarqueeProperties props) {
        this.tx = tx;
        this.catalog = catalog;
        this.members = members;
        this.subscriptions = subscriptions;
        this.invoices = invoices;
        this.idempotency = idempotency;
        this.outbox = outbox;
        this.gateway = gateway;
        this.memberships = memberships;
        this.clock = clock;
        this.json = json;
        this.meters = meters;
        this.failpoints = failpoints;
        this.staleAfter = props.signup().staleAfter();
    }

    public Result signup(String key, SignupRequest req) {
        if (key == null || key.isBlank() || key.length() > 200) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "idempotency-key-required",
                    "Send a unique Idempotency-Key header (at most 200 characters) with every sign-up");
        }
        Catalog.Price price = catalog.price(req.plan(), req.country()).orElseThrow(() -> new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "plan-unavailable", "Plan " + req.plan() + " is not offered in " + req.country()));
        String hash = hash(req);
        Started started = tx.execute(status -> start(key, hash, req, price));
        if (started.existing() != null) {
            IdempotencyStore.Entry entry = started.existing();
            if (!entry.requestHash().equals(hash)) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "idempotency-key-reused",
                        "This Idempotency-Key was used for a different request");
            }
            if (entry.completed()) {
                return replay(entry);
            }
            if (Duration.between(entry.updatedAt(), clock.instant()).compareTo(staleAfter) < 0) {
                throw new ApiException(HttpStatus.CONFLICT, "request-in-progress",
                        "A request with this Idempotency-Key is still being processed; retry shortly");
            }
            return finish(key, entry.resourceId());
        }
        failpoints.hit("signup-after-start");
        return finish(key, started.memberId());
    }

    private Started start(String key, String hash, SignupRequest req, Catalog.Price price) {
        Instant now = clock.instant();
        UUID memberId = UUID.randomUUID();
        if (!idempotency.tryStart(SCOPE, key, hash, memberId, now)) {
            return new Started(null, idempotency.find(SCOPE, key).orElseThrow());
        }
        try {
            members.insert(memberId, req.email(), req.country(), "PENDING", now);
        } catch (DuplicateKeyException e) {
            meters.counter("marquee.signups", "result", "email_taken").increment();
            throw new ApiException(HttpStatus.CONFLICT, "email-taken", "A membership already exists for this email");
        }
        UUID subscriptionId = UUID.randomUUID();
        subscriptions.insert(subscriptionId, memberId, req.plan(), Subscription.PENDING, "DIRECT", null, null,
                req.paymentToken(), req.country(), price.currency(), now, Billing.plusMonth(now), null);
        invoices.createSignup(subscriptionId, now, req.plan(), price.amountMinor(), price.currency(), now);
        return new Started(memberId, null);
    }

    /** Charges and finalizes a STARTED sign-up. Safe to run more than once, from any instance. */
    public Result finish(String key, UUID memberId) {
        Subscription sub = subscriptions.findByMember(memberId).orElseThrow();
        Invoices.Invoice invoice = invoices.signupInvoice(sub.id()).orElseThrow();
        String chargeKey = "signup:" + invoice.id();
        ChargeResult result = invoice.paid() ? null
                : gateway.charge(new ChargeRequest(chargeKey, sub.paymentToken(), invoice.amountMinor(), invoice.currency()));
        if (result != null && result.outcome() == ChargeResult.Outcome.ERROR) {
            meters.counter("marquee.signups", "result", "processor_unavailable").increment();
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "processor-unavailable",
                    "The payment processor is unavailable; retry with the same Idempotency-Key");
        }
        failpoints.hit("signup-after-charge");
        return tx.execute(status -> {
            subscriptions.lockByMember(memberId).orElseThrow();
            IdempotencyStore.Entry entry = idempotency.find(SCOPE, key).orElseThrow();
            if (entry.completed()) {
                return replay(entry);
            }
            Instant now = clock.instant();
            Result response;
            if (result == null || result.succeeded()) {
                if (result != null) {
                    invoices.recordPayment(invoice.id(), 1, chargeKey, result, now);
                    invoices.markPaid(invoice.id(), now);
                }
                members.setStatus(memberId, "ACTIVE");
                subscriptions.activate(sub.id(), sub.periodEnd());
                outbox.append(memberId, "MEMBER_SIGNED_UP", Map.of(
                        "plan", sub.planCode(), "amountMinor", invoice.amountMinor(), "currency", invoice.currency()));
                response = new Result(201, write(memberships.view(memberId)), false);
                meters.counter("marquee.signups", "result", "created").increment();
            } else {
                invoices.recordPayment(invoice.id(), 1, chargeKey, result, now);
                invoices.markFailed(invoice.id());
                members.setStatus(memberId, "SIGNUP_DECLINED");
                subscriptions.markDeclined(sub.id());
                var problem = ApiException.problem(HttpStatus.PAYMENT_REQUIRED, "payment-declined",
                        "The payment method was declined");
                problem.setProperty("declineCode", result.declineCode());
                response = new Result(402, write(problem), false);
                meters.counter("marquee.signups", "result", "declined").increment();
            }
            idempotency.complete(SCOPE, key, response.status(), response.body(), now);
            return response;
        });
    }

    private static Result replay(IdempotencyStore.Entry entry) {
        return new Result(entry.responseStatus(), entry.responseBody(), true);
    }

    private String hash(SignupRequest req) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(write(req).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
