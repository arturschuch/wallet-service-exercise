package com.playtomic.tests.wallet.core;

/** The key is still in progress or identifies a different operation. */
public class IdempotencyConflictException extends RuntimeException {

    public IdempotencyConflictException(String message) {
        super(message);
    }
}
