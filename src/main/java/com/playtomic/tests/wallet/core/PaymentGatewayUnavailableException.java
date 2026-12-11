package com.playtomic.tests.wallet.core;

/**
 * The payments platform did not take the request: it could not be reached, or it refused the
 * request for a reason that is not about the payment (credentials, rate limit). Nothing was
 * charged. Not to be confused with {@link PaymentGatewayException}, where the request was
 * sent and the outcome is unknown.
 */
public class PaymentGatewayUnavailableException extends RuntimeException {

    public PaymentGatewayUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
