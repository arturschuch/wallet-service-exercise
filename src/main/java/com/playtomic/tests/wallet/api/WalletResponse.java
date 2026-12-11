package com.playtomic.tests.wallet.api;

import com.playtomic.tests.wallet.core.Wallet;
import java.math.BigDecimal;
import java.util.UUID;

record WalletResponse(UUID id, BigDecimal balance, String currency) {

    static WalletResponse from(Wallet wallet) {
        return new WalletResponse(wallet.getId(), wallet.getBalance(), wallet.getCurrency());
    }
}
