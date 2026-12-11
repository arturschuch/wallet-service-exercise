package com.playtomic.tests.wallet.core;

import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.stereotype.Service;

import java.util.UUID;

@Service
@RequiredArgsConstructor
public class WalletService {

    private final WalletRepository wallets;
    private final WalletTransactionRepository transactions;

    public Wallet create() {
        return wallets.save(Wallet.empty());
    }

    public Wallet get(UUID walletId) {
        return wallets.findById(walletId).orElseThrow(() -> new WalletNotFoundException(walletId));
    }

    /** The history of a wallet, newest first, one page at a time. */
    public Slice<WalletTransaction> transactions(UUID walletId, int page, int size) {
        if (!wallets.existsById(walletId)) {
            throw new WalletNotFoundException(walletId);
        }
        return transactions.findByWalletIdOrderByCreatedAtDescIdDesc(walletId, PageRequest.of(page, size));
    }
}
