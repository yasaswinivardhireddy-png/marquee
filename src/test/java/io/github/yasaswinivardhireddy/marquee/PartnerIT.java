package io.github.yasaswinivardhireddy.marquee;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import io.github.yasaswinivardhireddy.marquee.partners.PartnerSignature;

@SuppressWarnings({"rawtypes"})
class PartnerIT extends IntegrationTest {

    private static final String SECRET = "dev-only-telco1-secret";

    @Test
    void signedActivationsAreIdempotentAndNeverCharged() {
        String body = "{\"partnerRef\":\"T-1001\",\"email\":\"jo@example.com\",\"country\":\"IN\",\"plan\":\"PREMIUM\"}";
        var first = partner("TELCO1", "activations", body, SECRET, Instant.now().getEpochSecond());
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        assertThat(first.getBody()).containsEntry("billingSource", "PARTNER").containsEntry("status", "ACTIVE")
                .containsEntry("currency", "INR");

        var again = partner("TELCO1", "activations", body, SECRET, Instant.now().getEpochSecond());
        assertThat(again.getStatusCode().value()).isEqualTo(200);
        assertThat(again.getBody().get("memberId")).isEqualTo(first.getBody().get("memberId"));

        Instant firstEnd = Instant.parse((String) first.getBody().get("periodEnd"));
        advanceDays(32);
        drain();
        var renewed = member(java.util.UUID.fromString((String) first.getBody().get("memberId")));
        assertThat(renewed).containsEntry("status", "ACTIVE");
        assertThat(Instant.parse((String) renewed.get("periodStart"))).isEqualTo(firstEnd);
        assertThat(count("select count(*) from sim_charges")).isZero();

        var deactivated = partner("TELCO1", "deactivations", "{\"partnerRef\":\"T-1001\"}", SECRET,
                Instant.now().getEpochSecond());
        assertThat(deactivated.getBody()).containsEntry("cancelAtPeriodEnd", true);
        advanceDays(32);
        drain();
        assertThat(member(java.util.UUID.fromString((String) first.getBody().get("memberId"))))
                .containsEntry("status", "CANCELLED");
    }

    @Test
    void unsignedTamperedOrReplayedRequestsAreRejected() {
        String body = "{\"partnerRef\":\"T-2002\",\"email\":\"kim@example.com\",\"country\":\"US\",\"plan\":\"BASIC\"}";
        long now = Instant.now().getEpochSecond();

        var wrongSecret = partner("TELCO1", "activations", body, "not-the-secret", now);
        assertThat(wrongSecret.getStatusCode().value()).isEqualTo(401);
        assertThat(wrongSecret.getBody()).containsEntry("code", "bad-signature");

        String signature = PartnerSignature.sign(SECRET, String.valueOf(now), body);
        var tampered = post("TELCO1", "activations", body.replace("BASIC", "PREMIUM"), String.valueOf(now), signature);
        assertThat(tampered.getStatusCode().value()).isEqualTo(401);

        var replayed = partner("TELCO1", "activations", body, SECRET, now - 600);
        assertThat(replayed.getStatusCode().value()).isEqualTo(401);
        assertThat(replayed.getBody()).containsEntry("code", "stale-request");

        assertThat(partner("NOPE", "activations", body, SECRET, now).getStatusCode().value()).isEqualTo(404);
        assertThat(count("select count(*) from members")).isZero();
    }

    private ResponseEntity<Map> partner(String partner, String action, String body, String secret, long timestamp) {
        String ts = String.valueOf(timestamp);
        return post(partner, action, body, ts, PartnerSignature.sign(secret, ts, body));
    }

    private ResponseEntity<Map> post(String partner, String action, String body, String ts, String signature) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Partner-Timestamp", ts);
        headers.set("X-Partner-Signature", signature);
        return http.exchange("/v1/partners/" + partner + "/" + action, HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }
}
