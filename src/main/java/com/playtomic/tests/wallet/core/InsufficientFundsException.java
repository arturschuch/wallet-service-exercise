package com.playtomic.tests.wallet.core;

import java.util.UUID;

public class InsufficientFundsException extends RuntimeException {

    public InsufficientFundsException(UUID walletId) {
        super("Wallet " + walletId + " does not have enough funds");
    }
}
