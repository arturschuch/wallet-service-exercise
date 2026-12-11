package com.playtomic.tests.wallet.core;

import java.util.UUID;

public class PurchaseNotFoundException extends RuntimeException {

    public PurchaseNotFoundException(UUID walletId, UUID purchaseId) {
        super("Wallet " + walletId + " has no purchase " + purchaseId);
    }
}
