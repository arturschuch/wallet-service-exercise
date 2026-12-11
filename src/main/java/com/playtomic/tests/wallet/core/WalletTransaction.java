package com.playtomic.tests.wallet.core;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Entity
@Table(name = "wallet_transaction")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class WalletTransaction {

    /** Chosen here and not by the database, so the row can be written with a plain insert. */
    @Id
    private UUID id;

    @Column(name = "wallet_id", nullable = false, updatable = false)
    private UUID walletId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 20)
    private TransactionType type;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private TransactionStatus status;

    @Column(nullable = false, updatable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    /** Chosen by the client to make a deposit or a purchase safe to retry. Refunds do not need one. */
    @Column(name = "idempotency_key", updatable = false)
    private String idempotencyKey;

    /** What the money was spent on, in the caller's words: a booking, a racket rental. */
    @Column(updatable = false)
    private String reference;

    /** In a refund, the purchase it gives back. */
    @Column(name = "refunded_transaction_id", updatable = false)
    private UUID refundedTransactionId;

    /** Identifier of the charge in the payments platform, once there is one. */
    @Column(name = "payment_id")
    private String paymentId;

    @Column(name = "failure_reason")
    private String failureReason;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    static WalletTransaction pendingDeposit(UUID walletId, String idempotencyKey, BigDecimal amount) {
        WalletTransaction deposit = create(walletId, TransactionType.DEPOSIT, TransactionStatus.PENDING, amount);
        deposit.idempotencyKey = idempotencyKey;
        return deposit;
    }

    static WalletTransaction purchase(UUID walletId, String idempotencyKey, BigDecimal amount, String reference) {
        WalletTransaction purchase = create(walletId, TransactionType.PURCHASE, TransactionStatus.COMPLETED, amount);
        purchase.idempotencyKey = idempotencyKey;
        purchase.reference = reference;
        return purchase;
    }

    static WalletTransaction refundOf(WalletTransaction purchase) {
        WalletTransaction refund = create(
                purchase.walletId, TransactionType.REFUND, TransactionStatus.COMPLETED, purchase.amount);
        refund.reference = purchase.reference;
        refund.refundedTransactionId = purchase.id;
        return refund;
    }

    private static WalletTransaction create(UUID walletId, TransactionType type, TransactionStatus status, BigDecimal amount) {
        WalletTransaction transaction = new WalletTransaction();
        transaction.id = UUID.randomUUID();
        transaction.walletId = walletId;
        transaction.type = type;
        transaction.status = status;
        transaction.amount = amount;
        // Microseconds, which is what the database keeps: the row reads back exactly as it was written.
        transaction.createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        transaction.updatedAt = transaction.createdAt;
        return transaction;
    }
}
