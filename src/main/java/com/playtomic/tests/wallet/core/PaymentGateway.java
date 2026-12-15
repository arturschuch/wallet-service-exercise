package com.playtomic.tests.wallet.core;

import java.math.BigDecimal;

/**
 * What the wallet needs from a payments platform (Stripe, PayPal, Redsys, ...).
 * The wallet owns this interface and each platform implements it, so the wallet
 * code does not know which platform is behind it.
 */
public interface PaymentGateway {

    /**
     * Charges the amount to the credit card.
     *
     * @return the identifier of the payment in the platform, needed to refund it.
     * @throws PaymentRejectedException when the platform refused this charge (the card, the amount):
     *         nothing was charged, and asking again would get the same answer.
     * @throws PaymentGatewayUnavailableException when the platform could not be reached or did not take
     *         the request: nothing was charged, and it can be tried again later.
     * @throws PaymentGatewayException when the platform failed or did not answer:
     *         the card may or may not have been charged.
     */
    String charge(String creditCardNumber, BigDecimal amount);

    /**
     * Gives back the whole amount of a payment.
     *
     * @throws PaymentGatewayException when the platform failed or did not answer.
     */
    void refund(String paymentId, BigDecimal amount);
}
