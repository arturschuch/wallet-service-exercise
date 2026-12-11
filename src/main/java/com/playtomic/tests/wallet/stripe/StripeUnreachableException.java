package com.playtomic.tests.wallet.stripe;

/** The request never got to Stripe (connection refused, unknown host), so nothing can have been charged. */
class StripeUnreachableException extends StripeServiceException {

    StripeUnreachableException(String message, Throwable cause) {
        super(message, cause);
    }
}
