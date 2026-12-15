package com.playtomic.tests.wallet.core;

/** A key conflict or unresolved deposit prevents this request from proceeding. */
public class IdempotencyConflictException extends RuntimeException {

    public IdempotencyConflictException(String message) {
        super(message);
    }
}
