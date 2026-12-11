package com.playtomic.tests.wallet.core;

/** The idempotency key cannot be served: its first request is still running, or it was for something else. */
public class IdempotencyConflictException extends RuntimeException {

    public IdempotencyConflictException(String message) {
        super(message);
    }
}
