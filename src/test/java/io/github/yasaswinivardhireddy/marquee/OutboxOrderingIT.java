package io.github.yasaswinivardhireddy.marquee;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.yasaswinivardhireddy.marquee.events.EventPublisher;
import io.github.yasaswinivardhireddy.marquee.events.Outbox;

/**
 * Regression test for a race the chaos run found: outbox ids come from a sequence, so a transaction holding a lower
 * id can commit while the relay is publishing a higher one. The relay must not mark the late row as published.
 */
class OutboxOrderingIT extends IntegrationTest {

    @MockitoSpyBean
    EventPublisher publisher;
    @Autowired
    TransactionTemplate tx;
    @Autowired
    Outbox outbox;

    @Test
    void anEventCommittedOutOfIdOrderIsStillPublished() throws Exception {
        UUID early = UUID.randomUUID();
        UUID late = UUID.randomUUID();
        CountDownLatch appended = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        CompletableFuture<Void> slowTransaction = CompletableFuture.runAsync(() -> tx.executeWithoutResult(status -> {
            outbox.append(early, "MEMBER_SIGNED_UP", Map.of());
            appended.countDown();
            await(commit);
        }));
        assertThat(appended.await(10, TimeUnit.SECONDS)).isTrue();
        tx.executeWithoutResult(status -> outbox.append(late, "MEMBER_SIGNED_UP", Map.of()));

        // While the relay publishes the later event, the transaction with the lower id commits.
        doAnswer(invocation -> {
            commit.countDown();
            slowTransaction.get(10, TimeUnit.SECONDS);
            return invocation.callRealMethod();
        }).doCallRealMethod().when(publisher).publish(any(), any());

        assertThat(relay.relayBatch()).isEqualTo(1);
        assertThat(relay.relayAll()).isEqualTo(1);
        verify(publisher, times(2)).publish(any(), any());
        assertThat(count("select count(*) from outbox where published_at is null")).isZero();
        assertThat(count("select count(*) from notifications")).isEqualTo(2);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
