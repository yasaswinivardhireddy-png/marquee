package io.github.yasaswinivardhireddy.marquee;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

import io.github.yasaswinivardhireddy.marquee.common.Db;
import io.github.yasaswinivardhireddy.marquee.membership.Billing;

class BillingIT extends IntegrationTest {

    @Test
    void renewsOnTheBillingDateAndKeepsTheBillingDay() {
        UUID m = signupOk("gil@example.com", "STANDARD", "tok_visa");
        Instant end = Instant.parse((String) member(m).get("periodEnd"));
        assertThat(drain()).isZero();

        advanceDays(32);
        assertThat(drain()).isEqualTo(1);

        var after = member(m);
        assertThat(after).containsEntry("status", "ACTIVE");
        assertThat(Instant.parse((String) after.get("periodStart"))).isEqualTo(end);
        assertThat(Instant.parse((String) after.get("periodEnd"))).isEqualTo(Billing.plusMonth(end));
        assertThat(count("select count(*) from invoices where kind = 'RENEWAL' and status = 'PAID'")).isEqualTo(1);
        assertThat(templates(m)).containsExactly("welcome", "payment-receipt");
    }

    @Test
    void concurrentWorkersBillEverySubscriptionExactlyOnce() throws Exception {
        int members = 300;
        ExecutorService pool = Executors.newFixedThreadPool(16);
        List<Future<UUID>> signups = new ArrayList<>();
        for (int i = 0; i < members; i++) {
            int n = i;
            signups.add(pool.submit(() -> signupOk("member" + n + "@example.com", "STANDARD", "tok_visa")));
        }
        for (Future<UUID> f : signups) {
            f.get();
        }
        advanceDays(32);

        int workers = 4;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> runs = new ArrayList<>();
        for (int w = 0; w < workers; w++) {
            String worker = "worker-" + w;
            runs.add(pool.submit(() -> {
                start.await();
                return billing.drain(worker);
            }));
        }
        start.countDown();
        int claimed = 0;
        for (Future<Integer> f : runs) {
            claimed += f.get();
        }
        pool.shutdown();

        assertThat(claimed).isEqualTo(members);
        assertThat(count("select count(*) from invoices where kind = 'RENEWAL'")).isEqualTo(members);
        assertThat(count("select count(*) from invoices where kind = 'RENEWAL' and status = 'PAID'")).isEqualTo(members);
        assertThat(count("select count(*) from sim_charges where idempotency_key like 'renewal:%' and outcome = 'SUCCEEDED'"))
                .isEqualTo(members);
        assertThat(count("select count(*) from subscriptions where next_attempt_at <= ?", Db.ts(clock.instant()))).isZero();
    }

    @Test
    void aWorkerThatDiesAfterChargingIsTakenOverWithoutASecondCharge() {
        signupOk("hal@example.com", "PREMIUM", "tok_visa");
        advanceDays(32);

        failpoints.arm("after-charge");
        assertThat(billing.runOnce("worker-a")).isEqualTo(1);
        assertThat(count("select count(*) from invoices where kind = 'RENEWAL' and status = 'PAID'")).isZero();
        assertThat(billing.runOnce("worker-b")).as("worker-a still holds the lease").isZero();

        clock.advance(Duration.ofSeconds(31));
        assertThat(billing.runOnce("worker-b")).isEqualTo(1);
        assertThat(count("select count(*) from invoices where kind = 'RENEWAL' and status = 'PAID'")).isEqualTo(1);
        assertThat(count("select count(*) from sim_charges where idempotency_key like 'renewal:%'")).isEqualTo(1);
    }

    @Test
    void dunningRetriesThenHoldsTheAccountThenRecoversWithANewCard() {
        UUID m = signupOk("ivy@example.com", "STANDARD", "tok_visa");
        Instant dueAt = Instant.parse((String) member(m).get("periodEnd"));
        assertThat(paymentMethod(m, "tok_insufficient_funds")).isEqualTo(200);

        advanceDays(31);
        drain();
        assertThat(member(m)).containsEntry("status", "ACTIVE");
        advanceDays(1);
        drain();
        advanceDays(3);
        drain();
        advanceDays(4);
        assertThat(billing.sweepHolds()).isEqualTo(1);
        assertThat(member(m)).containsEntry("status", "ON_HOLD");

        assertThat(paymentMethod(m, "tok_visa")).isEqualTo(200);
        drain();
        var after = member(m);
        assertThat(after).containsEntry("status", "ACTIVE");
        assertThat(Instant.parse((String) after.get("periodStart"))).isAfter(dueAt.plus(Duration.ofDays(7)));
        assertThat(count("select count(*) from payments where outcome = 'SOFT_DECLINE'")).isEqualTo(3);
        assertThat(count("select count(*) from payments where outcome = 'SUCCEEDED'")).isEqualTo(2);
        assertThat(templates(m)).containsExactly("welcome", "update-payment-method", "update-payment-method",
                "update-payment-method", "account-on-hold", "payment-receipt");
    }

    @Test
    void exhaustedRetriesEndTheMembership() {
        UUID m = signupOk("jay@example.com", "BASIC", "tok_visa");
        paymentMethod(m, "tok_insufficient_funds");
        advanceDays(31);
        drain();
        for (int days : new int[] {1, 3, 7, 14}) {
            advanceDays(days);
            billing.sweepHolds();
            drain();
        }
        assertThat(member(m)).containsEntry("status", "CANCELLED");
        assertThat(count("select count(*) from payments where outcome = 'SOFT_DECLINE'")).isEqualTo(5);
        assertThat(templates(m)).contains("account-on-hold").endsWith("membership-ended");
    }

    @Test
    void aHardDeclinePutsTheAccountOnHoldWithoutRetrying() {
        UUID m = signupOk("kai@example.com", "BASIC", "tok_visa");
        paymentMethod(m, "tok_expired");
        advanceDays(31);
        drain();
        assertThat(member(m)).containsEntry("status", "ON_HOLD");
        advanceDays(30);
        assertThat(drain()).isZero();
    }

    @Test
    void upgradesAreProratedOnTheNextInvoiceAndDowngradesWaitForIt() {
        UUID up = signupOk("lee@example.com", "STANDARD", "tok_visa");
        UUID down = signupOk("mo@example.com", "PREMIUM", "tok_visa");
        var before = member(up);
        Instant start = Instant.parse((String) before.get("periodStart"));
        Instant end = Instant.parse((String) before.get("periodEnd"));

        advanceDays(10);
        var stale = send(HttpMethod.POST, "/v1/members/" + up + "/plan", Map.of("plan", "PREMIUM"), "\"999\"");
        assertThat(stale.getStatusCode().value()).isEqualTo(412);

        long latest = Billing.prorate(1599, 2299, start, end, clock.instant());
        var upgraded = send(HttpMethod.POST, "/v1/members/" + up + "/plan", Map.of("plan", "PREMIUM"),
                "\"" + before.get("version") + "\"");
        long earliest = Billing.prorate(1599, 2299, start, end, clock.instant());
        assertThat(upgraded.getStatusCode().value()).isEqualTo(200);
        assertThat(upgraded.getBody()).containsEntry("plan", "PREMIUM");
        long adjustment = count("select amount_minor from adjustments");
        assertThat(adjustment).isBetween(earliest, latest).isPositive();

        var downgraded = send(HttpMethod.POST, "/v1/members/" + down + "/plan", Map.of("plan", "BASIC"), null);
        assertThat(downgraded.getBody()).containsEntry("plan", "PREMIUM").containsEntry("pendingPlan", "BASIC");

        advanceDays(22);
        drain();
        assertThat(count("""
                select i.amount_minor from invoices i join subscriptions s on s.id = i.subscription_id
                where s.member_id = ? and i.kind = 'RENEWAL'""", up)).isEqualTo(2299 + adjustment);
        assertThat(count("""
                select i.amount_minor from invoices i join subscriptions s on s.id = i.subscription_id
                where s.member_id = ? and i.kind = 'RENEWAL'""", down)).isEqualTo(999);
        assertThat(member(down)).containsEntry("plan", "BASIC");
        assertThat(member(down).get("pendingPlan")).isNull();
    }

    @Test
    void cancellationTakesEffectAtTheEndOfThePaidPeriod() {
        UUID m = signupOk("ned@example.com", "BASIC", "tok_visa");
        var cancelled = send(HttpMethod.POST, "/v1/members/" + m + "/cancel", null, null);
        assertThat(cancelled.getBody()).containsEntry("status", "ACTIVE").containsEntry("cancelAtPeriodEnd", true);

        advanceDays(32);
        drain();
        assertThat(member(m)).containsEntry("status", "CANCELLED");
        assertThat(count("select count(*) from invoices where kind = 'RENEWAL'")).isZero();
        assertThat(templates(m)).containsExactly("welcome", "cancellation-confirmed", "membership-ended");
    }

    private int paymentMethod(UUID member, String token) {
        return send(HttpMethod.PUT, "/v1/members/" + member + "/payment-method", Map.of("paymentToken", token), null)
                .getStatusCode().value();
    }
}
