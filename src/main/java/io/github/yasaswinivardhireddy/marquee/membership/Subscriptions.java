package io.github.yasaswinivardhireddy.marquee.membership;

import static io.github.yasaswinivardhireddy.marquee.common.Db.instant;
import static io.github.yasaswinivardhireddy.marquee.common.Db.ts;
import static io.github.yasaswinivardhireddy.marquee.common.Db.uuid;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Subscription persistence. Every write bumps {@code version}, which the API exposes as an ETag. */
@Repository
public class Subscriptions {

    public record Held(UUID id, UUID memberId) {
    }

    private static final String COLUMNS = """
            id, member_id, plan_code, pending_plan_code, status, billing_source, partner_code, partner_ref,
            payment_token, country, currency, period_start, period_end, cancel_at_period_end, grace_until,
            next_attempt_at, lease_owner, lease_until, version""";

    static final RowMapper<Subscription> MAPPER = Subscriptions::map;

    private final JdbcClient jdbc;

    public Subscriptions(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static Subscription map(ResultSet rs, int row) throws SQLException {
        return new Subscription(uuid(rs, "id"), uuid(rs, "member_id"), rs.getString("plan_code"),
                rs.getString("pending_plan_code"), rs.getString("status"), rs.getString("billing_source"),
                rs.getString("partner_code"), rs.getString("partner_ref"), rs.getString("payment_token"),
                rs.getString("country"), rs.getString("currency"), instant(rs, "period_start"),
                instant(rs, "period_end"), rs.getBoolean("cancel_at_period_end"), instant(rs, "grace_until"),
                instant(rs, "next_attempt_at"), rs.getString("lease_owner"), instant(rs, "lease_until"),
                rs.getLong("version"));
    }

    public void insert(UUID id, UUID memberId, String plan, String status, String billingSource, String partnerCode,
                       String partnerRef, String paymentToken, String country, String currency, Instant periodStart,
                       Instant periodEnd, Instant nextAttemptAt) {
        jdbc.sql("""
                        insert into subscriptions (id, member_id, plan_code, status, billing_source, partner_code,
                            partner_ref, payment_token, country, currency, period_start, period_end, next_attempt_at)
                        values (:id, :member, :plan, :status, :source, :partner, :ref, :token, :country, :currency,
                            :start, :end, :next)""")
                .param("id", id).param("member", memberId).param("plan", plan).param("status", status)
                .param("source", billingSource).param("partner", partnerCode).param("ref", partnerRef)
                .param("token", paymentToken).param("country", country).param("currency", currency)
                .param("start", ts(periodStart)).param("end", ts(periodEnd))
                .param("next", ts(nextAttemptAt), Types.TIMESTAMP_WITH_TIMEZONE)
                .update();
    }

    public Optional<Subscription> findByMember(UUID memberId) {
        return jdbc.sql("select " + COLUMNS + " from subscriptions where member_id = :m")
                .param("m", memberId).query(MAPPER).optional();
    }

    public Optional<Subscription> lockByMember(UUID memberId) {
        return jdbc.sql("select " + COLUMNS + " from subscriptions where member_id = :m for update")
                .param("m", memberId).query(MAPPER).optional();
    }

    public Optional<Subscription> lockByPartnerRef(String partner, String ref) {
        return jdbc.sql("select " + COLUMNS + " from subscriptions where partner_code = :p and partner_ref = :r for update")
                .param("p", partner).param("r", ref).query(MAPPER).optional();
    }

    public Optional<Subscription> findByPartnerRef(String partner, String ref) {
        return jdbc.sql("select " + COLUMNS + " from subscriptions where partner_code = :p and partner_ref = :r")
                .param("p", partner).param("r", ref).query(MAPPER).optional();
    }

    /** Locks a subscription only while this worker still owns its billing lease. */
    public Optional<Subscription> lockOwned(UUID id, String worker) {
        return jdbc.sql("select " + COLUMNS + " from subscriptions where id = :id and lease_owner = :w for update")
                .param("id", id).param("w", worker).query(MAPPER).optional();
    }

    /**
     * Claims up to {@code limit} subscriptions that are due, skipping rows other workers have locked or leased.
     * The lease lets another instance take over if this one dies mid-renewal.
     */
    public List<UUID> claimDue(String worker, Instant now, int limit, Instant leaseUntil) {
        return jdbc.sql("""
                        update subscriptions set lease_owner = :w, lease_until = :until
                        where id in (
                            select id from subscriptions
                            where next_attempt_at <= :now and status in ('ACTIVE', 'ON_HOLD')
                              and (lease_until is null or lease_until < :now)
                            order by next_attempt_at
                            limit :n
                            for update skip locked)
                        returning id""")
                .param("w", worker).param("until", ts(leaseUntil)).param("now", ts(now)).param("n", limit)
                .query(UUID.class).list();
    }

    public void activate(UUID id, Instant nextAttemptAt) {
        jdbc.sql("update subscriptions set status = 'ACTIVE', next_attempt_at = :next, version = version + 1 where id = :id")
                .param("id", id).param("next", ts(nextAttemptAt)).update();
    }

    public void markDeclined(UUID id) {
        jdbc.sql("update subscriptions set status = 'DECLINED', next_attempt_at = null, version = version + 1 where id = :id")
                .param("id", id).update();
    }

    public void renewed(UUID id, String plan, Instant start, Instant end) {
        jdbc.sql("""
                        update subscriptions set plan_code = :plan, pending_plan_code = null, status = 'ACTIVE',
                            period_start = :start, period_end = :end, grace_until = null, next_attempt_at = :end,
                            lease_owner = null, lease_until = null, version = version + 1
                        where id = :id""")
                .param("id", id).param("plan", plan).param("start", ts(start)).param("end", ts(end)).update();
    }

    public void scheduleRetry(UUID id, Instant next, Instant graceUntil) {
        jdbc.sql("""
                        update subscriptions set next_attempt_at = :next, grace_until = coalesce(grace_until, :grace),
                            lease_owner = null, lease_until = null, version = version + 1
                        where id = :id""")
                .param("id", id).param("next", ts(next))
                .param("grace", ts(graceUntil), Types.TIMESTAMP_WITH_TIMEZONE).update();
    }

    public void hold(UUID id) {
        jdbc.sql("""
                        update subscriptions set status = 'ON_HOLD', next_attempt_at = null, grace_until = null,
                            lease_owner = null, lease_until = null, version = version + 1
                        where id = :id""")
                .param("id", id).update();
    }

    public void cancel(UUID id) {
        jdbc.sql("""
                        update subscriptions set status = 'CANCELLED', next_attempt_at = null, grace_until = null,
                            cancel_at_period_end = false, lease_owner = null, lease_until = null,
                            version = version + 1
                        where id = :id""")
                .param("id", id).update();
    }

    public void release(UUID id, Instant next) {
        jdbc.sql("""
                        update subscriptions set next_attempt_at = :next, lease_owner = null, lease_until = null,
                            version = version + 1
                        where id = :id""")
                .param("id", id).param("next", ts(next), Types.TIMESTAMP_WITH_TIMEZONE).update();
    }

    public void partnerRollover(UUID id, Instant start, Instant end) {
        jdbc.sql("""
                        update subscriptions set period_start = :start, period_end = :end, next_attempt_at = :end,
                            lease_owner = null, lease_until = null, version = version + 1
                        where id = :id""")
                .param("id", id).param("start", ts(start)).param("end", ts(end)).update();
    }

    public void changePlanNow(UUID id, String plan) {
        jdbc.sql("update subscriptions set plan_code = :p, pending_plan_code = null, version = version + 1 where id = :id")
                .param("id", id).param("p", plan).update();
    }

    public void schedulePlan(UUID id, String pendingPlan) {
        jdbc.sql("update subscriptions set pending_plan_code = :p, version = version + 1 where id = :id")
                .param("id", id).param("p", pendingPlan).update();
    }

    public void setCancelAtPeriodEnd(UUID id, boolean cancel) {
        jdbc.sql("update subscriptions set cancel_at_period_end = :c, version = version + 1 where id = :id")
                .param("id", id).param("c", cancel).update();
    }

    public void updatePaymentToken(UUID id, String token, Instant retryAt) {
        jdbc.sql("""
                        update subscriptions set payment_token = :t,
                            next_attempt_at = coalesce(:retry, next_attempt_at), version = version + 1
                        where id = :id""")
                .param("id", id).param("t", token).param("retry", ts(retryAt), Types.TIMESTAMP_WITH_TIMEZONE).update();
    }

    /** Puts members whose grace period ran out on hold; returns them so the caller can emit events. */
    public List<Held> sweepHolds(Instant now) {
        return jdbc.sql("""
                        update subscriptions set status = 'ON_HOLD', grace_until = null, version = version + 1
                        where status = 'ACTIVE' and grace_until <= :now
                        returning id, member_id""")
                .param("now", ts(now)).query(Held.class).list();
    }
}
