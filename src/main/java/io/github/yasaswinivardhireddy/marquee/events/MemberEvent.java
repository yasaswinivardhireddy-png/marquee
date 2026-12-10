package io.github.yasaswinivardhireddy.marquee.events;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** A change in a member's membership, published to member messaging and other consumers. */
public record MemberEvent(UUID eventId, UUID memberId, String type, Instant occurredAt, Map<String, Object> data) {
}
