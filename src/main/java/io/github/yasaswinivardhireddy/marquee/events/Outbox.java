package io.github.yasaswinivardhireddy.marquee.events;

import static io.github.yasaswinivardhireddy.marquee.common.Db.ts;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.yasaswinivardhireddy.marquee.common.MarqueeClock;

/** Transactional outbox: call {@link #append} inside the transaction that makes the change. */
@Repository
public class Outbox {

    public record Row(long id, String payload) {
    }

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final MarqueeClock clock;

    public Outbox(JdbcClient jdbc, ObjectMapper json, MarqueeClock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    public MemberEvent append(UUID memberId, String type, Map<String, Object> data) {
        MemberEvent event = new MemberEvent(UUID.randomUUID(), memberId, type, clock.instant(), data);
        jdbc.sql("""
                        insert into outbox (event_id, member_id, type, payload, created_at)
                        values (:event, :member, :type, :payload, :at)""")
                .param("event", event.eventId())
                .param("member", memberId)
                .param("type", type)
                .param("payload", write(event))
                .param("at", ts(event.occurredAt()))
                .update();
        return event;
    }

    public List<Row> unpublished(int limit) {
        return jdbc.sql("select id, payload from outbox where published_at is null order by id limit :n")
                .param("n", limit).query(Row.class).list();
    }

    /**
     * Marks exactly the rows that were published. Marking by id range would be wrong: ids come from a sequence, so
     * a transaction holding a lower id can commit after this relay's SELECT, and a range update would then mark an
     * event as published that was never sent.
     */
    public void markPublished(List<Long> ids) {
        if (ids.isEmpty()) {
            return;
        }
        jdbc.sql("update outbox set published_at = :at where id in (:ids)")
                .param("at", ts(clock.instant())).param("ids", ids).update();
    }

    public MemberEvent read(String payload) {
        try {
            return json.readValue(payload, MemberEvent.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("bad event payload", e);
        }
    }

    private String write(MemberEvent event) {
        try {
            return json.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
