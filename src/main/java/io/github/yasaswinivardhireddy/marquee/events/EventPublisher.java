package io.github.yasaswinivardhireddy.marquee.events;

/** Delivers one event and returns only once the destination has accepted it. */
public interface EventPublisher {

    void publish(MemberEvent event, String payload);
}
