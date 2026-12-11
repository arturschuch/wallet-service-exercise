package com.playtomic.tests.wallet.core;

import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

interface WalletTransactionRepository extends JpaRepository<WalletTransaction, UUID> {

    Optional<WalletTransaction> findByWalletIdAndIdempotencyKey(UUID walletId, String idempotencyKey);

    Optional<WalletTransaction> findByRefundedTransactionId(UUID purchaseId);

    /**
     * Inserts the transaction unless one already exists with its idempotency key or, for a refund,
     * for the same purchase. Returns false when it already existed.
     *
     * "on conflict do nothing" waits for a concurrent insert of the same key to commit or roll back,
     * exactly as a plain insert would, but answers with zero rows instead of an error. A repeated
     * request is then an ordinary outcome, and neither the application nor the database logs an error.
     */
    default boolean insertUnlessItExists(WalletTransaction transaction) {
        return insert(
                transaction.getId(),
                transaction.getWalletId(),
                transaction.getType().name(),
                transaction.getStatus().name(),
                transaction.getAmount(),
                transaction.getIdempotencyKey(),
                transaction.getReference(),
                transaction.getRefundedTransactionId(),
                transaction.getCreatedAt()) == 1;
    }

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(nativeQuery = true, value = """
            insert into wallet_transaction
                   (id, wallet_id, type, status, amount, idempotency_key, reference,
                    refunded_transaction_id, created_at, updated_at)
            values (:id, :walletId, :type, :status, :amount, cast(:idempotencyKey as varchar), cast(:reference as varchar),
                    cast(:refundedTransactionId as uuid), :createdAt, :createdAt)
            on conflict do nothing
            """)
    int insert(@Param("id") UUID id,
               @Param("walletId") UUID walletId,
               @Param("type") String type,
               @Param("status") String status,
               @Param("amount") BigDecimal amount,
               @Param("idempotencyKey") String idempotencyKey,
               @Param("reference") String reference,
               @Param("refundedTransactionId") UUID refundedTransactionId,
               @Param("createdAt") Instant createdAt);

    /** Newest first. The id breaks ties so the order is stable from one page to the next. */
    Slice<WalletTransaction> findByWalletIdOrderByCreatedAtDescIdDesc(UUID walletId, Pageable pageable);

    /**
     * Moves a transaction from one status to another, only if it is still in the expected one.
     * Returns 1 when this call made the change and 0 when somebody else already resolved it.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update WalletTransaction t
               set t.status = :to, t.paymentId = :paymentId, t.failureReason = :failureReason, t.updatedAt = :now
             where t.id = :id and t.status = :from
            """)
    int transition(@Param("id") UUID id,
                   @Param("from") TransactionStatus from,
                   @Param("to") TransactionStatus to,
                   @Param("paymentId") String paymentId,
                   @Param("failureReason") String failureReason,
                   @Param("now") Instant now);

    /**
     * Fails a transaction that was charged and not credited, and keeps the payment that has to be
     * given back. It applies to a pending transaction and to one that failed without a payment,
     * never to a completed one.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update WalletTransaction t
               set t.status = com.playtomic.tests.wallet.core.TransactionStatus.FAILED,
                   t.paymentId = :paymentId, t.failureReason = :reason, t.updatedAt = :now
             where t.id = :id and t.paymentId is null
               and t.status <> com.playtomic.tests.wallet.core.TransactionStatus.COMPLETED
            """)
    int oweRefund(@Param("id") UUID id,
                  @Param("paymentId") String paymentId,
                  @Param("reason") String reason,
                  @Param("now") Instant now);

    /** Fails the transactions that have been pending since before the given moment. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update WalletTransaction t
               set t.status = com.playtomic.tests.wallet.core.TransactionStatus.FAILED,
                   t.failureReason = :reason, t.updatedAt = :now
             where t.status = com.playtomic.tests.wallet.core.TransactionStatus.PENDING
               and t.createdAt < :before
            """)
    int failPendingSince(@Param("before") Instant before,
                         @Param("reason") String reason,
                         @Param("now") Instant now);

    /** Replaces the reason of a failed transaction, only if it still has the expected one. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update WalletTransaction t
               set t.failureReason = :to, t.updatedAt = :now
             where t.id = :id and t.status = com.playtomic.tests.wallet.core.TransactionStatus.FAILED
               and t.failureReason = :from
            """)
    int changeFailureReason(@Param("id") UUID id,
                            @Param("from") String from,
                            @Param("to") String to,
                            @Param("now") Instant now);
}
