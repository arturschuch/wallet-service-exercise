package com.playtomic.tests.wallet.stripe;

class StripeServiceException extends RuntimeException {

    public StripeServiceException() {
    }

    public StripeServiceException(String message) {
        super(message);
    }

    public StripeServiceException(String message, Throwable cause) {
        super(message, cause);
    }
}
