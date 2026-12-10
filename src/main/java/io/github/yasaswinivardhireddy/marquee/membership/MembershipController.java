package io.github.yasaswinivardhireddy.marquee.membership;

import java.util.List;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.github.yasaswinivardhireddy.marquee.catalog.Catalog;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@RestController
@RequestMapping("/v1")
public class MembershipController {

    public record PlanChange(@NotBlank String plan) {
    }

    public record PaymentMethod(@NotBlank @Size(max = 100) String paymentToken) {
    }

    private final SignupService signups;
    private final MembershipService memberships;
    private final Catalog catalog;

    public MembershipController(SignupService signups, MembershipService memberships, Catalog catalog) {
        this.signups = signups;
        this.memberships = memberships;
        this.catalog = catalog;
    }

    @GetMapping("/plans")
    public List<Catalog.Offer> plans(@RequestParam String country) {
        return catalog.offers(country);
    }

    @PostMapping("/signups")
    public ResponseEntity<String> signup(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                         @Valid @RequestBody SignupService.SignupRequest request) {
        SignupService.Result result = signups.signup(key, request);
        return ResponseEntity.status(result.status())
                .contentType(result.contentType())
                .header("Idempotent-Replayed", String.valueOf(result.replayed()))
                .body(result.body());
    }

    @GetMapping("/members/{id}")
    public ResponseEntity<Membership> get(@PathVariable UUID id) {
        return withEtag(memberships.view(id));
    }

    @PostMapping("/members/{id}/plan")
    public ResponseEntity<Membership> changePlan(@PathVariable UUID id, @Valid @RequestBody PlanChange body,
                                                 @RequestHeader(value = "If-Match", required = false) String ifMatch) {
        return withEtag(memberships.changePlan(id, body.plan(), version(ifMatch)));
    }

    @PostMapping("/members/{id}/cancel")
    public ResponseEntity<Membership> cancel(@PathVariable UUID id,
                                             @RequestHeader(value = "If-Match", required = false) String ifMatch) {
        return withEtag(memberships.cancel(id, version(ifMatch)));
    }

    @PostMapping("/members/{id}/resume")
    public ResponseEntity<Membership> resume(@PathVariable UUID id,
                                             @RequestHeader(value = "If-Match", required = false) String ifMatch) {
        return withEtag(memberships.resume(id, version(ifMatch)));
    }

    @PutMapping("/members/{id}/payment-method")
    public ResponseEntity<Membership> paymentMethod(@PathVariable UUID id, @Valid @RequestBody PaymentMethod body,
                                                    @RequestHeader(value = "If-Match", required = false) String ifMatch) {
        return withEtag(memberships.updatePaymentMethod(id, body.paymentToken(), version(ifMatch)));
    }

    private static ResponseEntity<Membership> withEtag(Membership m) {
        return ResponseEntity.ok().eTag("\"" + m.version() + "\"").body(m);
    }

    private static Long version(String ifMatch) {
        if (ifMatch == null || ifMatch.isBlank()) {
            return null;
        }
        String v = ifMatch.trim();
        if (v.startsWith("W/")) {
            v = v.substring(2);
        }
        v = v.replace("\"", "");
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }
}
