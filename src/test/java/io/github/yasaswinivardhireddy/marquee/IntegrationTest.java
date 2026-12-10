package io.github.yasaswinivardhireddy.marquee;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import io.github.yasaswinivardhireddy.marquee.billing.BillingEngine;
import io.github.yasaswinivardhireddy.marquee.common.Failpoints;
import io.github.yasaswinivardhireddy.marquee.common.MarqueeClock;
import io.github.yasaswinivardhireddy.marquee.events.OutboxRelay;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;

/** Runs the whole service over HTTP against a real PostgreSQL (embedded binaries, no Docker needed). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "marquee.clock=manual",
        "marquee.background.enabled=false",
        "marquee.sim.enabled=true",
        "marquee.payments.timeout=600ms",
        "marquee.sim.slow-delay=1000ms",
        "marquee.signup.stale-after=2s",
        "marquee.billing.batch-size=50",
        "marquee.instance-id=test"})
@SuppressWarnings({"rawtypes", "unchecked"})
public abstract class IntegrationTest {

    static final EmbeddedPostgres POSTGRES = startPostgres();

    private static EmbeddedPostgres startPostgres() {
        try {
            return EmbeddedPostgres.builder().start();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "");
    }

    @Autowired
    protected TestRestTemplate http;
    @Autowired
    protected JdbcClient jdbc;
    @Autowired
    protected MarqueeClock clock;
    @Autowired
    protected BillingEngine billing;
    @Autowired
    protected OutboxRelay relay;
    @Autowired
    protected Failpoints failpoints;

    @BeforeEach
    void cleanDatabase() {
        jdbc.sql("""
                truncate notifications, outbox, payments, adjustments, invoices, idempotency_keys, sim_charges,
                    subscriptions, members""").update();
        clock.setOffsetSeconds(0);
    }

    protected ResponseEntity<Map> signup(String key, String email, String plan, String token) {
        return signup(key, email, "US", plan, token);
    }

    protected ResponseEntity<Map> signup(String key, String email, String country, String plan, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (key != null) {
            headers.set("Idempotency-Key", key);
        }
        Map<String, Object> body = Map.of("email", email, "country", country, "plan", plan, "paymentToken", token);
        return http.exchange("/v1/signups", HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    protected UUID signupOk(String email, String plan, String token) {
        ResponseEntity<Map> response = signup(UUID.randomUUID().toString(), email, plan, token);
        assertThat(response.getStatusCode().value()).as("sign-up of %s", email).isEqualTo(201);
        return UUID.fromString((String) response.getBody().get("memberId"));
    }

    protected Map<String, Object> member(UUID id) {
        return http.getForObject("/v1/members/" + id, Map.class);
    }

    protected ResponseEntity<Map> send(HttpMethod method, String path, Object body, String ifMatch) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (ifMatch != null) {
            headers.setIfMatch(ifMatch);
        }
        return http.exchange(path, method, new HttpEntity<>(body, headers), Map.class);
    }

    protected void advanceDays(long days) {
        clock.advance(Duration.ofDays(days));
    }

    protected int drain() {
        return billing.drain("worker-1");
    }

    protected long count(String sql, Object... params) {
        return jdbc.sql(sql).params(params).query(Long.class).single();
    }

    /** Relays pending events, then returns the member's notification templates in the order they were sent. */
    protected List<String> templates(UUID memberId) {
        relay.relayAll();
        return jdbc.sql("select template from notifications where member_id = ? order by created_at, template")
                .param(memberId).query(String.class).list();
    }
}
