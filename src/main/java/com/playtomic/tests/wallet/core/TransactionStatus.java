package com.playtomic.tests.wallet.core;

public enum TransactionStatus {
    PENDING,
    COMPLETED,
    FAILED,
    /** The provider outcome needs review. Replaying the key must never send a second charge. */
    RECONCILIATION,
    REFUND_PENDING,
    REFUNDED
}
