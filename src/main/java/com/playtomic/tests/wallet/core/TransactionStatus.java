package com.playtomic.tests.wallet.core;

public enum TransactionStatus {
    PENDING,
    COMPLETED,
    FAILED,
    /** The charge needs review before another deposit of this amount is safe. */
    RECONCILIATION,
    REFUND_PENDING,
    REFUNDED
}
