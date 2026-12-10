package io.github.yasaswinivardhireddy.marquee.membership;

import static io.github.yasaswinivardhireddy.marquee.common.Db.instant;
import static io.github.yasaswinivardhireddy.marquee.common.Db.ts;
import static io.github.yasaswinivardhireddy.marquee.common.Db.uuid;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class Members {

    public record Member(UUID id, String email, String country, String status, Instant createdAt) {
    }

    private final JdbcClient jdbc;

    public Members(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Throws {@link org.springframework.dao.DuplicateKeyException} when the email belongs to a live member. */
    public void insert(UUID id, String email, String country, String status, Instant now) {
        jdbc.sql("insert into members (id, email, country, status, created_at) values (:id, :email, :country, :status, :at)")
                .param("id", id).param("email", email).param("country", country).param("status", status)
                .param("at", ts(now)).update();
    }

    public Optional<Member> find(UUID id) {
        return jdbc.sql("select id, email, country, status, created_at from members where id = :id")
                .param("id", id)
                .query((rs, n) -> new Member(uuid(rs, "id"), rs.getString("email"), rs.getString("country"),
                        rs.getString("status"), instant(rs, "created_at")))
                .optional();
    }

    public void setStatus(UUID id, String status) {
        jdbc.sql("update members set status = :s where id = :id").param("id", id).param("s", status).update();
    }
}
