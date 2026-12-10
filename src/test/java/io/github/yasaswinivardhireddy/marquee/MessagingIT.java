package io.github.yasaswinivardhireddy.marquee;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

class MessagingIT extends IntegrationTest {

    @Autowired
    TransactionTemplate tx;

    @Test
    void redeliveredEventsDoNotMessageMembersTwice() {
        UUID m = signupOk("ola@example.com", "BASIC", "tok_visa");
        assertThat(templates(m)).containsExactly("welcome");

        jdbc.sql("update outbox set published_at = null").update();
        assertThat(relay.relayAll()).isEqualTo(1);
        assertThat(count("select count(*) from notifications where member_id = ?", m)).isEqualTo(1);
    }

    @Test
    void onlyOneInstanceRelaysAtATime() throws Exception {
        signupOk("pia@example.com", "BASIC", "tok_visa");
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> otherInstance = CompletableFuture.runAsync(() -> tx.executeWithoutResult(status -> {
            jdbc.sql("select count(*) from (select pg_advisory_xact_lock(?)) locked").param(0x4d41525155454531L)
                    .query(Long.class).single();
            locked.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(relay.relayBatch()).as("the lock is held elsewhere").isZero();
        release.countDown();
        otherInstance.get(10, TimeUnit.SECONDS);
        assertThat(relay.relayBatch()).isEqualTo(1);
    }
}
