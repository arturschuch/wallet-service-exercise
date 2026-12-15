package com.playtomic.tests.wallet.core;

/** The payments platform failed or did not answer, so the outcome of the request is unknown. */
public class PaymentGatewayException extends RuntimeException {

    private final String paymentId;

    public PaymentGatewayException(String message, Throwable cause) {
        this(message, cause, null);
    }

    public PaymentGatewayException(String message, Throwable cause, String paymentId) {
        super(message, cause);
        this.paymentId = paymentId;
    }

    public String getPaymentId() {
        return paymentId;
    }
}
