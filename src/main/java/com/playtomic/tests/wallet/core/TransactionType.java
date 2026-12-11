package com.playtomic.tests.wallet.core;

public enum TransactionType {
    /** Money added with a credit card. */
    DEPOSIT,
    /** Money spent on the platform. */
    PURCHASE,
    /** Money of a purchase given back to the wallet. */
    REFUND
}
