package com.playtomic.tests.wallet.core;

/**
 * The card was charged but the wallet could not be credited. The deposit failed and the
 * charge is given back: refunded already, or recorded as owing a refund.
 */
public class DepositNotCreditedException extends RuntimeException {

    public DepositNotCreditedException() {
        super("The card was charged but the wallet could not be credited");
    }
}
