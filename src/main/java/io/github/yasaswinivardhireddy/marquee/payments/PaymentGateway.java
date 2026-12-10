package io.github.yasaswinivardhireddy.marquee.payments;

public interface PaymentGateway {

    ChargeResult charge(ChargeRequest request);
}
