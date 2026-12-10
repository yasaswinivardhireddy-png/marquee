package io.github.yasaswinivardhireddy.marquee.membership;

import static io.github.yasaswinivardhireddy.marquee.common.Db.instant;
import static io.github.yasaswinivardhireddy.marquee.common.Db.ts;
import static io.github.yasaswinivardhireddy.marquee.common.Db.uuid;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import io.github.yasaswinivardhireddy.marquee.payments.ChargeResult;

/** Invoices, the payment attempts against them, and the plan-change adjustments they absorb. */
@Repository
public class Invoices {

    public record Invoice(UUID id, UUID subscriptionId, String kind, Instant dueAt, String planCode, long amountMinor,
                          String currency, String status, int attempts, Instant paidAt) {

        public boolean paid() {
            return "PAID".equals(status);
        }
    }

    private static final String COLUMNS =
            "id, subscription_id, kind, due_at, plan_code, amount_minor, currency, status, attempts, paid_at";

    private final JdbcClient jdbc;

    public Invoices(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static Invoice map(ResultSet rs, int row) throws SQLException {
        return new Invoice(uuid(rs, "id"), uuid(rs, "subscription_id"), rs.getString("kind"), instant(rs, "due_at"),
                rs.getString("plan_code"), rs.getLong("amount_minor"), rs.getString("currency"), rs.getString("status"),
                rs.getInt("attempts"), instant(rs, "paid_at"));
    }

    public Invoice createSignup(UUID subscriptionId, Instant dueAt, String plan, long amount, String currency, Instant now) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        insert into invoices (id, subscription_id, kind, due_at, plan_code, amount_minor, currency, status,
                            created_at)
                        values (:id, :sub, 'SIGNUP', :due, :plan, :amount, :currency, 'OPEN', :now)""")
                .param("id", id).param("sub", subscriptionId).param("due", ts(dueAt)).param("plan", plan)
                .param("amount", amount).param("currency", currency).param("now", ts(now)).update();
        return new Invoice(id, subscriptionId, "SIGNUP", dueAt, plan, amount, currency, "OPEN", 0, null);
    }

    /**
     * Returns the renewal invoice for this billing date, creating it if needed. The unique key on
     * (subscription, kind, due date) makes concurrent creators converge on one invoice. Unbilled adjustments are
     * attached only by the transaction that creates the invoice.
     */
    public Invoice renewalFor(Subscription sub, long basePrice, Instant now) {
        UUID id = UUID.randomUUID();
        int created = jdbc.sql("""
                        insert into invoices (id, subscription_id, kind, due_at, plan_code, amount_minor, currency, status,
                            created_at)
                        values (:id, :sub, 'RENEWAL', :due, :plan, :amount, :currency, 'OPEN', :now)
                        on conflict (subscription_id, kind, due_at) do nothing""")
                .param("id", id).param("sub", sub.id()).param("due", ts(sub.periodEnd())).param("plan", sub.nextPlanCode())
                .param("amount", basePrice).param("currency", sub.currency()).param("now", ts(now)).update();
        if (created == 1) {
            long adjustments = jdbc.sql("""
                            with claimed as (
                                update adjustments set invoice_id = :inv
                                where subscription_id = :sub and invoice_id is null
                                returning amount_minor)
                            select coalesce(sum(amount_minor), 0) from claimed""")
                    .param("inv", id).param("sub", sub.id()).query(Long.class).single();
            if (adjustments != 0) {
                jdbc.sql("update invoices set amount_minor = amount_minor + :a where id = :id")
                        .param("a", adjustments).param("id", id).update();
            }
        }
        return jdbc.sql("select " + COLUMNS + " from invoices where subscription_id = :sub and kind = 'RENEWAL' and due_at = :due")
                .param("sub", sub.id()).param("due", ts(sub.periodEnd())).query(Invoices::map).single();
    }

    public Optional<Invoice> signupInvoice(UUID subscriptionId) {
        return jdbc.sql("select " + COLUMNS + " from invoices where subscription_id = :sub and kind = 'SIGNUP'")
                .param("sub", subscriptionId).query(Invoices::map).optional();
    }

    public Invoice lock(UUID id) {
        return jdbc.sql("select " + COLUMNS + " from invoices where id = :id for update")
                .param("id", id).query(Invoices::map).single();
    }

    public boolean hasOpenRenewalInDunning(UUID subscriptionId) {
        return jdbc.sql("select exists (select 1 from invoices where subscription_id = :sub and kind = 'RENEWAL' and status = 'OPEN' and attempts > 0)")
                .param("sub", subscriptionId).query(Boolean.class).single();
    }

    public void markPaid(UUID id, Instant at) {
        jdbc.sql("update invoices set status = 'PAID', paid_at = :at where id = :id").param("id", id).param("at", ts(at)).update();
    }

    public void markFailed(UUID id) {
        jdbc.sql("update invoices set status = 'FAILED' where id = :id").param("id", id).update();
    }

    public int recordDecline(UUID id) {
        return jdbc.sql("update invoices set attempts = attempts + 1 where id = :id returning attempts")
                .param("id", id).query(Integer.class).single();
    }

    /** Records a definitive processor answer once per attempt, however many workers report it. */
    public void recordPayment(UUID invoiceId, int attempt, String key, ChargeResult result, Instant now) {
        jdbc.sql("""
                        insert into payments (id, invoice_id, attempt, idempotency_key, outcome, processor_ref, decline_code,
                            created_at)
                        values (:id, :inv, :attempt, :key, :outcome, :ref, :decline, :now)
                        on conflict (invoice_id, attempt) do nothing""")
                .param("id", UUID.randomUUID()).param("inv", invoiceId).param("attempt", attempt).param("key", key)
                .param("outcome", result.outcome().name()).param("ref", result.processorRef())
                .param("decline", result.declineCode()).param("now", ts(now)).update();
    }

    public void addAdjustment(UUID subscriptionId, long amount, String reason, Instant now) {
        jdbc.sql("insert into adjustments (id, subscription_id, amount_minor, reason, created_at) values (:id, :sub, :a, :r, :now)")
                .param("id", UUID.randomUUID()).param("sub", subscriptionId).param("a", amount).param("r", reason)
                .param("now", ts(now)).update();
    }
}
