package io.github.yasaswinivardhireddy.marquee.partners;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import io.github.yasaswinivardhireddy.marquee.common.ApiException;
import io.github.yasaswinivardhireddy.marquee.common.MarqueeProperties;

/**
 * Partner request authentication: {@code X-Partner-Signature} is hex HMAC-SHA256 over {@code "<timestamp>.<body>"}
 * with the partner's secret. Requests more than 5 minutes from now are rejected so captured requests cannot be
 * replayed later; partner references make the requests themselves idempotent.
 */
@Component
public class PartnerSignature {

    static final Duration TOLERANCE = Duration.ofMinutes(5);

    private final MarqueeProperties props;

    public PartnerSignature(MarqueeProperties props) {
        this.props = props;
    }

    public static String sign(String secret, String timestamp, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException(e);
        }
    }

    public void verify(String partner, String timestamp, String signature, String body, Instant now) {
        MarqueeProperties.Partner config = props.partners() == null ? null : props.partners().get(partner);
        if (config == null || config.secret() == null || config.secret().isBlank()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "unknown-partner", "Unknown partner " + partner);
        }
        long seconds;
        try {
            seconds = Long.parseLong(timestamp);
        } catch (NumberFormatException | NullPointerException e) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "bad-timestamp", "X-Partner-Timestamp must be epoch seconds");
        }
        if (Duration.between(Instant.ofEpochSecond(seconds), now).abs().compareTo(TOLERANCE) > 0) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "stale-request", "Request timestamp is outside the allowed window");
        }
        byte[] expected = sign(config.secret(), timestamp, body).getBytes(StandardCharsets.UTF_8);
        byte[] actual = signature == null ? new byte[0] : signature.trim().toLowerCase().getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expected, actual)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "bad-signature", "Signature does not match");
        }
    }
}
