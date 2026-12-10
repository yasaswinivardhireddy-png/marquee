package io.github.yasaswinivardhireddy.marquee.partners;

import java.time.Instant;
import java.util.Set;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.yasaswinivardhireddy.marquee.common.ApiException;
import io.github.yasaswinivardhireddy.marquee.membership.Membership;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** Partner API. The body is read raw because the signature covers the exact bytes the partner sent. */
@RestController
@RequestMapping("/v1/partners/{partner}")
public class PartnerController {

    public record ActivationBody(@NotBlank @Size(max = 100) String partnerRef, @NotBlank @Email String email,
                                 @NotBlank @Pattern(regexp = "[A-Z]{2}") String country, @NotBlank String plan) {
    }

    public record DeactivationBody(@NotBlank String partnerRef) {
    }

    private final PartnerSignature signature;
    private final PartnerService partners;
    private final ObjectMapper json;
    private final Validator validator;

    public PartnerController(PartnerSignature signature, PartnerService partners, ObjectMapper json, Validator validator) {
        this.signature = signature;
        this.partners = partners;
        this.json = json;
        this.validator = validator;
    }

    @PostMapping("/activations")
    public ResponseEntity<Membership> activate(@PathVariable String partner,
                                               @RequestHeader(value = "X-Partner-Timestamp", required = false) String ts,
                                               @RequestHeader(value = "X-Partner-Signature", required = false) String sig,
                                               @RequestBody String body) {
        signature.verify(partner, ts, sig, body, Instant.now());
        ActivationBody req = parse(body, ActivationBody.class);
        PartnerService.Result result = partners.activate(partner,
                new PartnerService.Activation(req.partnerRef(), req.email(), req.country(), req.plan()));
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.membership());
    }

    @PostMapping("/deactivations")
    public Membership deactivate(@PathVariable String partner,
                                 @RequestHeader(value = "X-Partner-Timestamp", required = false) String ts,
                                 @RequestHeader(value = "X-Partner-Signature", required = false) String sig,
                                 @RequestBody String body) {
        signature.verify(partner, ts, sig, body, Instant.now());
        return partners.deactivate(partner, parse(body, DeactivationBody.class).partnerRef());
    }

    private <T> T parse(String body, Class<T> type) {
        T value;
        try {
            value = json.readValue(body, type);
        } catch (JsonProcessingException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "bad-json", "Request body is not valid JSON");
        }
        Set<ConstraintViolation<T>> violations = validator.validate(value);
        if (!violations.isEmpty()) {
            ConstraintViolation<T> v = violations.iterator().next();
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-request", v.getPropertyPath() + " " + v.getMessage());
        }
        return value;
    }
}
