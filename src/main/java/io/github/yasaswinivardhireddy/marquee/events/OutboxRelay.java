package io.github.yasaswinivardhireddy.marquee.events;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.yasaswinivardhireddy.marquee.common.MarqueeProperties;

/**
 * Publishes outbox rows in commit order, at least once. Only one instance relays at a time: each batch runs in a
 * transaction that first takes a PostgreSQL advisory lock, so per-member ordering survives any number of instances.
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final long LOCK_KEY = 0x4d41525155454531L;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final Outbox outbox;
    private final EventPublisher publisher;
    private final MarqueeProperties props;

    public OutboxRelay(JdbcClient jdbc, TransactionTemplate tx, Outbox outbox, EventPublisher publisher,
                       MarqueeProperties props) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.outbox = outbox;
        this.publisher = publisher;
        this.props = props;
    }

    @Scheduled(fixedDelayString = "${marquee.messaging.relay-interval:200ms}")
    public void poll() {
        if (props.background().enabled()) {
            relayAll();
        }
    }

    public int relayAll() {
        int total = 0;
        int n;
        while ((n = relayBatch()) > 0) {
            total += n;
        }
        return total;
    }

    /** Returns how many events were published, 0 when there is nothing to do or another instance holds the lock. */
    public int relayBatch() {
        Integer published = tx.execute(status -> {
            boolean leader = Boolean.TRUE.equals(
                    jdbc.sql("select pg_try_advisory_xact_lock(:k)").param("k", LOCK_KEY).query(Boolean.class).single());
            if (!leader) {
                return 0;
            }
            int count = 0;
            long last = -1;
            for (Outbox.Row row : outbox.unpublished(props.messaging().relayBatchSize())) {
                try {
                    publisher.publish(outbox.read(row.payload()), row.payload());
                } catch (RuntimeException e) {
                    log.warn("relay stopped at outbox row {}: {}", row.id(), e.getMessage());
                    break;
                }
                last = row.id();
                count++;
            }
            if (last >= 0) {
                outbox.markPublishedUpTo(last);
            }
            return count;
        });
        return published == null ? 0 : published;
    }
}
