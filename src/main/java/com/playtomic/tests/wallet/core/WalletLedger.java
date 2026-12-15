package com.playtomic.tests.wallet.core;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Every write to a wallet and its ledger. Each method is one short database transaction,
 * so the balance and the transaction that explains it always change together or not at all.
 *
 * The methods that record something new return it, or nothing when it was already recorded:
 * the idempotency key was used before, or the purchase was already refunded. That is an
 * ordinary outcome of a retry, so it is not an exception.
 */
@Component
@RequiredArgsConstructor
class WalletLedger {

    private final WalletRepository wallets;
    private final WalletTransactionRepository transactions;

    /**
     * Records the intent to deposit before any money moves. The unique constraint on
     * (wallet, idempotency key) lets only one request record a key, even if the other
     * request is running on another instance.
     */
    @Transactional
    public Optional<WalletTransaction> openDeposit(UUID walletId, String idempotencyKey, BigDecimal amount) {
        requireWallet(walletId);
        Optional<WalletTransaction> deposit = recorded(WalletTransaction.pendingDeposit(walletId, idempotencyKey, amount));
        // Existing keys still replay. Rolling back a blocked insert leaves the new key unused.
        if (deposit.isPresent() && transactions.hasUnresolvedDeposit(walletId, amount)) {
            throw new IdempotencyConflictException(
                    "A deposit of this amount is awaiting reconciliation. Check its status before trying again.");
        }
        return deposit;
    }

    /**
     * Marks the deposit as completed and credits the wallet, atomically. The credit only
     * happens when this call is the one that resolved the transaction, so running it twice
     * credits once.
     *
     * Returns the completed deposit, or nothing when it could not be completed because it
     * had already failed: the caller then holds a charge that was not credited.
     */
    @Transactional
    public Optional<WalletTransaction> completeDeposit(WalletTransaction deposit, String paymentId) {
        if (transactions.completeDeposit(deposit.getId(), paymentId, Instant.now()) == 1) {
            wallets.credit(deposit.getWalletId(), deposit.getAmount());
        }
        return transactions.findById(deposit.getId())
                .filter(found -> found.getStatus() == TransactionStatus.COMPLETED);
    }

    @Transactional
    public boolean failDeposit(WalletTransaction deposit, String reason) {
        return transactions.recordOutcome(deposit.getId(), TransactionStatus.FAILED, null, reason, Instant.now()) == 1;
    }

    @Transactional
    public void requestReconciliation(WalletTransaction deposit, String paymentId, String reason) {
        transactions.recordOutcome(deposit.getId(), TransactionStatus.RECONCILIATION, paymentId, reason, Instant.now());
    }

    @Transactional
    public boolean oweRefund(WalletTransaction deposit, String paymentId) {
        return transactions.recordOutcome(deposit.getId(), TransactionStatus.REFUND_PENDING,
                paymentId, DepositService.REFUND_PENDING, Instant.now()) == 1;
    }

    @Transactional
    public boolean confirmRefund(WalletTransaction deposit, String paymentId) {
        return transactions.confirmRefund(deposit.getId(), paymentId, DepositService.REFUNDED, Instant.now()) == 1;
    }

    @Transactional
    public int flagDepositsPendingSince(Instant before) {
        return transactions.flagPendingSince(before, DepositService.CHARGE_UNCONFIRMED, Instant.now());
    }

    /**
     * Records the purchase and takes its amount from the wallet, atomically. When the funds are
     * not enough the exception rolls the purchase back, so nothing is left behind and the same
     * idempotency key can be used again once there is money.
     */
    @Transactional
    public Optional<WalletTransaction> purchase(UUID walletId, String idempotencyKey, BigDecimal amount, String reference) {
        requireWallet(walletId);
        Optional<WalletTransaction> purchase =
                recorded(WalletTransaction.purchase(walletId, idempotencyKey, amount, reference));
        if (purchase.isPresent() && wallets.debit(walletId, amount) == 0) {
            throw new InsufficientFundsException(walletId);
        }
        return purchase;
    }

    /**
     * Records the refund of a purchase and gives its amount back to the wallet, atomically.
     * The unique constraint on the refunded purchase lets only one refund be recorded,
     * so the money is given back once.
     */
    @Transactional
    public Optional<WalletTransaction> refund(UUID walletId, UUID purchaseId) {
        WalletTransaction purchase = transactions.findById(purchaseId)
                .filter(found -> found.getWalletId().equals(walletId) && found.getType() == TransactionType.PURCHASE)
                .orElseThrow(() -> new PurchaseNotFoundException(walletId, purchaseId));
        Optional<WalletTransaction> refund = recorded(WalletTransaction.refundOf(purchase));
        if (refund.isPresent()) {
            wallets.credit(walletId, purchase.getAmount());
        }
        return refund;
    }

    private void requireWallet(UUID walletId) {
        if (!wallets.existsById(walletId)) {
            throw new WalletNotFoundException(walletId);
        }
    }

    private Optional<WalletTransaction> recorded(WalletTransaction transaction) {
        return transactions.insertUnlessItExists(transaction) ? Optional.of(transaction) : Optional.empty();
    }
}
