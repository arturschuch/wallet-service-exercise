package com.playtomic.tests.wallet.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import com.playtomic.tests.wallet.core.TransactionStatus;
import com.playtomic.tests.wallet.core.TransactionType;
import com.playtomic.tests.wallet.core.WalletTransaction;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * A deposit, a purchase or a refund. The amount is always positive: the type says
 * whether it added money to the wallet or took it out.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
record TransactionResponse(UUID id,
                           UUID walletId,
                           TransactionType type,
                           TransactionStatus status,
                           BigDecimal amount,
                           @Schema(description = "Only in purchases that gave one, and in their refunds")
                           String reference,
                           @Schema(description = "Only in refunds: the purchase that was refunded")
                           UUID refundedTransactionId,
                           Instant createdAt) {

    static TransactionResponse from(WalletTransaction transaction) {
        return new TransactionResponse(
                transaction.getId(),
                transaction.getWalletId(),
                transaction.getType(),
                transaction.getStatus(),
                transaction.getAmount(),
                transaction.getReference(),
                transaction.getRefundedTransactionId(),
                transaction.getCreatedAt());
    }
}
