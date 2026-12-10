package io.github.yasaswinivardhireddy.marquee.events;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import io.github.yasaswinivardhireddy.marquee.messaging.MemberMessaging;

/** Single-process transport: hands events straight to member messaging inside the relay's transaction. */
@Component
@ConditionalOnProperty(name = "marquee.messaging.transport", havingValue = "inprocess", matchIfMissing = true)
public class InProcessEventPublisher implements EventPublisher {

    private final MemberMessaging messaging;

    public InProcessEventPublisher(MemberMessaging messaging) {
        this.messaging = messaging;
    }

    @Override
    public void publish(MemberEvent event, String payload) {
        messaging.handle(event);
    }
}
