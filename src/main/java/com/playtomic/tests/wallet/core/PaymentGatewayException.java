package com.playtomic.tests.wallet.core;

/** The payments platform failed or did not answer, so the outcome of the request is unknown. */
public class PaymentGatewayException extends RuntimeException {

    public PaymentGatewayException(String message, Throwable cause) {
        super(message, cause);
    }
}
