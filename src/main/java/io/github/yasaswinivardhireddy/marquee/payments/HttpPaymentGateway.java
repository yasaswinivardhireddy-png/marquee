package io.github.yasaswinivardhireddy.marquee.payments;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.yasaswinivardhireddy.marquee.common.MarqueeProperties;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * HTTP client for the payment processor. Timeouts, connection failures, 429 and 5xx responses are retried with
 * exponential backoff and jitter, always with the same idempotency key, so a retry can never become a second charge.
 */
@Component
public class HttpPaymentGateway implements PaymentGateway {

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(1))
            .build();
    private final ObjectMapper json;
    private final MarqueeProperties.Payments config;
    private final Environment env;
    private final MeterRegistry meters;

    public HttpPaymentGateway(ObjectMapper json, MarqueeProperties props, Environment env, MeterRegistry meters) {
        this.json = json;
        this.config = props.payments();
        this.env = env;
        this.meters = meters;
    }

    @Override
    public ChargeResult charge(ChargeRequest request) {
        ChargeResult result = attempt(request);
        meters.counter("marquee.charges", "outcome", result.outcome().name()).increment();
        return result;
    }

    private ChargeResult attempt(ChargeRequest request) {
        String body;
        try {
            body = json.writeValueAsString(Map.of(
                    "token", request.token(), "amountMinor", request.amountMinor(), "currency", request.currency()));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        for (int attempt = 0; attempt <= config.maxRetries(); attempt++) {
            if (attempt > 0 && !sleep(backoff(attempt))) {
                return ChargeResult.error("interrupted");
            }
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl() + "/sim/processor/charges"))
                    .timeout(config.timeout())
                    .header("Content-Type", "application/json")
                    .header("Idempotency-Key", request.idempotencyKey())
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            try {
                HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                int status = resp.statusCode();
                if (status == 200 || status == 402) {
                    JsonNode node = json.readTree(resp.body());
                    return new ChargeResult(ChargeResult.Outcome.valueOf(node.path("outcome").asText()),
                            text(node, "processorRef"), text(node, "declineCode"));
                }
                if (status != 429 && status < 500) {
                    return ChargeResult.error("http-" + status);
                }
                meters.counter("marquee.processor.retries", "reason", "http-" + status).increment();
            } catch (IOException e) {
                meters.counter("marquee.processor.retries", "reason", e.getClass().getSimpleName()).increment();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return ChargeResult.error("interrupted");
            }
        }
        return ChargeResult.error("processor-unavailable");
    }

    private String baseUrl() {
        String configured = config.baseUrl();
        if (configured != null && !configured.isBlank()) {
            return configured;
        }
        return "http://localhost:" + env.getRequiredProperty("local.server.port");
    }

    private static Duration backoff(int attempt) {
        long base = 50L << (attempt - 1);
        return Duration.ofMillis(base + ThreadLocalRandom.current().nextLong(base));
    }

    private static boolean sleep(Duration d) {
        try {
            Thread.sleep(d);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }
}
