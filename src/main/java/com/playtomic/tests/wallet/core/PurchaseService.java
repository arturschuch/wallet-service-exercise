package com.playtomic.tests.wallet.core;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Spends money from a wallet and gives it back. Unlike a deposit there is no remote call,
 * so each operation is a single database transaction in the {@link WalletLedger}. What is
 * left for this class is answering repeated requests with the outcome of the first one.
 */
@Service
@RequiredArgsConstructor
public class PurchaseService {

    private final WalletLedger ledger;
    private final WalletTransactionRepository transactions;

    public WalletTransaction purchase(UUID walletId, String idempotencyKey, BigDecimal amount, String reference) {
        return ledger.purchase(walletId, idempotencyKey, amount, reference)
                .orElseGet(() -> replay(walletId, idempotencyKey, amount, reference));
    }

    /** A purchase is refunded in full and only once: asking again returns the same refund. */
    public WalletTransaction refund(UUID walletId, UUID purchaseId) {
        return ledger.refund(walletId, purchaseId)
                .orElseGet(() -> transactions.findByRefundedTransactionId(purchaseId).orElseThrow());
    }

    /** Answers a repeated request with the first purchase, only if it asks for the same thing. */
    private WalletTransaction replay(UUID walletId, String idempotencyKey, BigDecimal amount, String reference) {
        WalletTransaction first = transactions.findByWalletIdAndIdempotencyKey(walletId, idempotencyKey).orElseThrow();
        if (first.getType() != TransactionType.PURCHASE
                || first.getAmount().compareTo(amount) != 0
                || !Objects.equals(first.getReference(), reference)) {
            throw new IdempotencyConflictException("This idempotency key was already used for a different request");
        }
        return first;
    }
}
