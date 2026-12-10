package io.github.yasaswinivardhireddy.marquee;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import io.github.yasaswinivardhireddy.marquee.membership.SignupRecovery;

class SignupIT extends IntegrationTest {

    @Autowired
    SignupRecovery recovery;

    @Test
    void signupActivatesTheMembershipAndRetriesReplayTheResponse() {
        String key = "k-" + UUID.randomUUID();
        var first = signup(key, "ana@example.com", "STANDARD", "tok_visa");
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        assertThat(first.getBody()).containsEntry("status", "ACTIVE").containsEntry("plan", "STANDARD")
                .containsEntry("priceMinor", 1599).containsEntry("currency", "USD");

        var replay = signup(key, "ana@example.com", "STANDARD", "tok_visa");
        assertThat(replay.getStatusCode().value()).isEqualTo(201);
        assertThat(replay.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        assertThat(count("select count(*) from sim_charges")).isEqualTo(1);

        var reused = signup(key, "someone-else@example.com", "STANDARD", "tok_visa");
        assertThat(reused.getStatusCode().value()).isEqualTo(422);
        assertThat(reused.getBody()).containsEntry("code", "idempotency-key-reused");
    }

    @Test
    void concurrentRetriesWithOneKeyCreateOneMemberAndOneCharge() throws Exception {
        String key = "k-" + UUID.randomUUID();
        int clients = 20;
        ExecutorService pool = Executors.newFixedThreadPool(clients);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        for (int i = 0; i < clients; i++) {
            results.add(pool.submit(() -> {
                start.await();
                return signup(key, "bo@example.com", "PREMIUM", "tok_visa").getStatusCode().value();
            }));
        }
        start.countDown();
        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> f : results) {
            statuses.add(f.get());
        }
        pool.shutdown();

        assertThat(statuses).allMatch(s -> s == 201 || s == 409).contains(201);
        assertThat(count("select count(*) from members where email = 'bo@example.com'")).isEqualTo(1);
        assertThat(count("select count(*) from sim_charges")).isEqualTo(1);
    }

    @Test
    void oneMembershipPerEmailAddress() {
        signupOk("cy@example.com", "BASIC", "tok_visa");
        var duplicate = signup("k-" + UUID.randomUUID(), "CY@example.com", "BASIC", "tok_visa");
        assertThat(duplicate.getStatusCode().value()).isEqualTo(409);
        assertThat(duplicate.getBody()).containsEntry("code", "email-taken");
    }

    @Test
    void aDeclinedCardCreatesNoMembershipAndFreesTheEmail() {
        var declined = signup("k-" + UUID.randomUUID(), "di@example.com", "BASIC", "tok_insufficient_funds");
        assertThat(declined.getStatusCode().value()).isEqualTo(402);
        assertThat(declined.getBody()).containsEntry("code", "payment-declined").containsEntry("declineCode", "insufficient_funds");
        assertThat(signup("k-" + UUID.randomUUID(), "di@example.com", "BASIC", "tok_visa").getStatusCode().value()).isEqualTo(201);
    }

    @Test
    void processorOutagesAndTimeoutsAreRetriedWithTheSameKey() throws InterruptedException {
        assertThat(signup("k-" + UUID.randomUUID(), "ed@example.com", "BASIC", "tok_flaky").getStatusCode().value()).isEqualTo(201);
        assertThat(signup("k-" + UUID.randomUUID(), "fay@example.com", "BASIC", "tok_slow").getStatusCode().value()).isEqualTo(201);
        // one processor charge per sign-up despite the 503 and the client timeout
        assertThat(count("select count(*) from sim_charges")).isEqualTo(2);
        // let the slow requests the client gave up on finish, so they cannot leak into the next test
        Thread.sleep(1200);
        assertThat(count("select count(*) from sim_charges")).isEqualTo(2);
    }

    @Test
    void aSignupInterruptedAfterTheChargeIsFinishedWithoutChargingAgain() {
        String key = "k-" + UUID.randomUUID();
        failpoints.arm("signup-after-charge");
        assertThat(signup(key, "gus@example.com", "BASIC", "tok_visa").getStatusCode().value()).isEqualTo(500);
        assertThat(signup(key, "gus@example.com", "BASIC", "tok_visa").getStatusCode().value()).isEqualTo(409);

        clock.advance(Duration.ofSeconds(3));
        assertThat(recovery.recover()).isEqualTo(1);

        var replay = signup(key, "gus@example.com", "BASIC", "tok_visa");
        assertThat(replay.getStatusCode().value()).isEqualTo(201);
        assertThat(replay.getBody()).containsEntry("status", "ACTIVE");
        assertThat(count("select count(*) from sim_charges")).isEqualTo(1);
    }

    @Test
    void aClientRetryResumesASignupThatStoppedBeforeTheCharge() {
        String key = "k-" + UUID.randomUUID();
        failpoints.arm("signup-after-start");
        assertThat(signup(key, "hu@example.com", "PREMIUM", "tok_visa").getStatusCode().value()).isEqualTo(500);
        clock.advance(Duration.ofSeconds(3));
        var resumed = signup(key, "hu@example.com", "PREMIUM", "tok_visa");
        assertThat(resumed.getStatusCode().value()).isEqualTo(201);
        assertThat(resumed.getBody()).containsEntry("status", "ACTIVE");
        assertThat(count("select count(*) from sim_charges")).isEqualTo(1);
        assertThat(templates(java.util.UUID.fromString((String) resumed.getBody().get("memberId")))).containsExactly("welcome");
    }

    @Test
    void requestsAreValidated() {
        assertThat(signup(null, "ivy@example.com", "BASIC", "tok_visa").getStatusCode().value()).isEqualTo(400);
        assertThat(signup("k-" + UUID.randomUUID(), "not-an-email", "BASIC", "tok_visa").getStatusCode().value()).isEqualTo(400);
        var unavailable = signup("k-" + UUID.randomUUID(), "jo@example.com", "FR", "BASIC", "tok_visa");
        assertThat(unavailable.getStatusCode().value()).isEqualTo(422);
        assertThat(unavailable.getBody()).containsEntry("code", "plan-unavailable");
        assertThat(Instant.now()).isNotNull();
    }
}
