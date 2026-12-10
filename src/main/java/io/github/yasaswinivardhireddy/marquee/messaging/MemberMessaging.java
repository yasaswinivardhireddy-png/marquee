package io.github.yasaswinivardhireddy.marquee.messaging;

import static io.github.yasaswinivardhireddy.marquee.common.Db.ts;
import static java.util.Map.entry;

import java.util.Map;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import io.github.yasaswinivardhireddy.marquee.events.MemberEvent;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Member messaging: turns membership events into notifications (welcome, receipts, "update your payment method").
 * Idempotent: a notification is keyed by its event id, so redelivered events never message a member twice.
 */
@Service
public class MemberMessaging {

    static final Map<String, String> TEMPLATES = Map.ofEntries(
            entry("MEMBER_SIGNED_UP", "welcome"),
            entry("PARTNER_ACTIVATED", "welcome-partner"),
            entry("RENEWED", "payment-receipt"),
            entry("PAYMENT_FAILED", "update-payment-method"),
            entry("MEMBERSHIP_ON_HOLD", "account-on-hold"),
            entry("MEMBERSHIP_CANCELLED", "membership-ended"),
            entry("PLAN_CHANGED", "plan-changed"),
            entry("PLAN_CHANGE_SCHEDULED", "plan-change-scheduled"),
            entry("CANCELLATION_SCHEDULED", "cancellation-confirmed"));

    private final JdbcClient jdbc;
    private final MeterRegistry meters;

    public MemberMessaging(JdbcClient jdbc, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.meters = meters;
    }

    @Transactional
    public boolean handle(MemberEvent event) {
        String template = TEMPLATES.get(event.type());
        if (template == null) {
            return false;
        }
        int inserted = jdbc.sql("""
                        insert into notifications (event_id, member_id, template, channel, created_at)
                        values (:event, :member, :template, 'email', :at)
                        on conflict (event_id) do nothing""")
                .param("event", event.eventId())
                .param("member", event.memberId())
                .param("template", template)
                .param("at", ts(event.occurredAt()))
                .update();
        meters.counter("marquee.notifications", "template", template, "result", inserted == 1 ? "sent" : "duplicate")
                .increment();
        return inserted == 1;
    }
}
