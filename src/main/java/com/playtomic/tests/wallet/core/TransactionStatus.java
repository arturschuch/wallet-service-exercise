package com.playtomic.tests.wallet.core;

public enum TransactionStatus {
    /** Recorded, but the wallet has not been credited: the charge is in flight or its outcome is unknown. */
    PENDING,
    /** The card was charged and the wallet credited. */
    COMPLETED,
    /** The wallet was not credited and never will be for this transaction. */
    FAILED
}
