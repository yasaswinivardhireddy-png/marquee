package io.github.yasaswinivardhireddy.marquee;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.context.TestPropertySource;

/** Runs when a broker is available (CI starts one): outbox relay to Kafka to the member-messaging consumer group. */
@EnabledIfEnvironmentVariable(named = "KAFKA_BOOTSTRAP", matches = ".+")
@TestPropertySource(properties = "marquee.messaging.transport=kafka")
class KafkaIT extends IntegrationTest {

    @Test
    void memberEventsFlowThroughKafkaAndAreHandledOnce() throws Exception {
        UUID m = signupOk("quinn@example.com", "STANDARD", "tok_visa");
        assertThat(relay.relayAll()).isEqualTo(1);
        assertThat(waitForNotifications(m, 1)).containsExactly("welcome");

        jdbc.sql("update outbox set published_at = null").update();
        assertThat(relay.relayAll()).isEqualTo(1);
        Thread.sleep(3000);
        assertThat(count("select count(*) from notifications where member_id = ?", m)).isEqualTo(1);
    }

    private List<String> waitForNotifications(UUID member, int expected) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(60));
        List<String> templates = List.of();
        while (Instant.now().isBefore(deadline)) {
            templates = jdbc.sql("select template from notifications where member_id = ?").param(member)
                    .query(String.class).list();
            if (templates.size() >= expected) {
                break;
            }
            Thread.sleep(250);
        }
        return templates;
    }
}
