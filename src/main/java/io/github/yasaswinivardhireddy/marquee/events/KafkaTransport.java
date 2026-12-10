package io.github.yasaswinivardhireddy.marquee.events;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import io.github.yasaswinivardhireddy.marquee.common.MarqueeProperties;
import io.github.yasaswinivardhireddy.marquee.messaging.MemberMessaging;

/** Kafka transport: the relay publishes keyed by member id, so each member's events stay in order. */
@Configuration
@ConditionalOnProperty(name = "marquee.messaging.transport", havingValue = "kafka")
public class KafkaTransport {

    @Bean
    public NewTopic memberEventsTopic(MarqueeProperties props) {
        return TopicBuilder.name(props.messaging().topic()).partitions(6).replicas(1).build();
    }

    @Component
    @ConditionalOnProperty(name = "marquee.messaging.transport", havingValue = "kafka")
    public static class KafkaEventPublisher implements EventPublisher {

        private final KafkaTemplate<String, String> kafka;
        private final String topic;

        public KafkaEventPublisher(KafkaTemplate<String, String> kafka, MarqueeProperties props) {
            this.kafka = kafka;
            this.topic = props.messaging().topic();
        }

        @Override
        public void publish(MemberEvent event, String payload) {
            try {
                kafka.send(topic, event.memberId().toString(), payload).get(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while publishing", e);
            } catch (ExecutionException | TimeoutException e) {
                throw new IllegalStateException("Kafka did not acknowledge event " + event.eventId(), e);
            }
        }
    }

    /** Member messaging as a Kafka consumer group; duplicates from redelivery are dropped by event id. */
    @Component
    @ConditionalOnProperty(name = "marquee.messaging.transport", havingValue = "kafka")
    public static class MemberEventsListener {

        private final MemberMessaging messaging;
        private final Outbox outbox;

        public MemberEventsListener(MemberMessaging messaging, Outbox outbox) {
            this.messaging = messaging;
            this.outbox = outbox;
        }

        @KafkaListener(topics = "${marquee.messaging.topic}", groupId = "member-messaging")
        public void onMessage(String payload) {
            messaging.handle(outbox.read(payload));
        }
    }
}
