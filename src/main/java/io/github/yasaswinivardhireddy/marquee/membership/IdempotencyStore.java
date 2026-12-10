package io.github.yasaswinivardhireddy.marquee.membership;

import static io.github.yasaswinivardhireddy.marquee.common.Db.instant;
import static io.github.yasaswinivardhireddy.marquee.common.Db.ts;
import static io.github.yasaswinivardhireddy.marquee.common.Db.uuid;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Idempotency keys for client requests: the first request does the work, retries get the stored response. */
@Repository
public class IdempotencyStore {

    public record Entry(String scope, String key, String requestHash, UUID resourceId, String state, Integer responseStatus,
                        String responseBody, Instant createdAt, Instant updatedAt) {

        public boolean completed() {
            return "COMPLETED".equals(state);
        }
    }

    private final JdbcClient jdbc;

    public IdempotencyStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts the key as STARTED. Returns false if it already exists; a concurrent insert of the same key waits for
     * the first transaction to finish, so callers then see the winner's row.
     */
    public boolean tryStart(String scope, String key, String hash, UUID resourceId, Instant now) {
        return jdbc.sql("""
                        insert into idempotency_keys (scope, key, request_hash, resource_id, state, created_at, updated_at)
                        values (:scope, :key, :hash, :resource, 'STARTED', :now, :now)
                        on conflict (scope, key) do nothing""")
                .param("scope", scope).param("key", key).param("hash", hash).param("resource", resourceId)
                .param("now", ts(now)).update() == 1;
    }

    public Optional<Entry> find(String scope, String key) {
        return jdbc.sql("""
                        select scope, key, request_hash, resource_id, state, response_status, response_body, created_at, updated_at
                        from idempotency_keys where scope = :scope and key = :key""")
                .param("scope", scope).param("key", key)
                .query((rs, n) -> new Entry(rs.getString("scope"), rs.getString("key"), rs.getString("request_hash"),
                        uuid(rs, "resource_id"), rs.getString("state"), (Integer) rs.getObject("response_status"),
                        rs.getString("response_body"), instant(rs, "created_at"), instant(rs, "updated_at")))
                .optional();
    }

    public void complete(String scope, String key, int status, String body, Instant now) {
        jdbc.sql("""
                        update idempotency_keys set state = 'COMPLETED', response_status = :status, response_body = :body,
                            updated_at = :now
                        where scope = :scope and key = :key""")
                .param("scope", scope).param("key", key).param("status", status).param("body", body)
                .param("now", ts(now)).update();
    }

    public List<Entry> stale(String scope, Instant olderThan, int limit) {
        return jdbc.sql("""
                        select scope, key, request_hash, resource_id, state, response_status, response_body, created_at, updated_at
                        from idempotency_keys where scope = :scope and state = 'STARTED' and updated_at < :before
                        order by updated_at limit :n""")
                .param("scope", scope).param("before", ts(olderThan)).param("n", limit)
                .query((rs, n) -> new Entry(rs.getString("scope"), rs.getString("key"), rs.getString("request_hash"),
                        uuid(rs, "resource_id"), rs.getString("state"), (Integer) rs.getObject("response_status"),
                        rs.getString("response_body"), instant(rs, "created_at"), instant(rs, "updated_at")))
                .list();
    }
}
