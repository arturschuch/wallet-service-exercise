package com.playtomic.tests.wallet.stripe;

/** Stripe refused the request with a 4xx: it did not carry it out, so nothing was charged. */
class StripeRequestRejectedException extends StripeServiceException {

    StripeRequestRejectedException(int status) {
        super("Stripe refused the request with status " + status);
    }
}
