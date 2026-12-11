package com.playtomic.tests.wallet.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** Unit test of how repeated purchases and refunds are answered, with the ledger mocked. */
@ExtendWith(MockitoExtension.class)
class PurchaseServiceTest {

    static final UUID WALLET_ID = UUID.randomUUID();
    static final UUID PURCHASE_ID = UUID.randomUUID();
    static final String KEY = "key-1";
    static final BigDecimal AMOUNT = new BigDecimal("12.50");

    @Mock WalletLedger ledger;
    @Mock WalletTransactionRepository transactions;
    @InjectMocks PurchaseService service;

    WalletTransaction purchase = WalletTransaction.purchase(WALLET_ID, KEY, AMOUNT, "booking-1");

    @Test
    void recordsThePurchase() {
        when(ledger.purchase(WALLET_ID, KEY, AMOUNT, "booking-1")).thenReturn(Optional.of(purchase));

        assertThat(service.purchase(WALLET_ID, KEY, AMOUNT, "booking-1")).isSameAs(purchase);
    }

    @Test
    void aPurchaseWithoutEnoughFundsIsNotHidden() {
        when(ledger.purchase(WALLET_ID, KEY, AMOUNT, "booking-1")).thenThrow(new InsufficientFundsException(WALLET_ID));

        assertThatThrownBy(() -> service.purchase(WALLET_ID, KEY, AMOUNT, "booking-1"))
                .isInstanceOf(InsufficientFundsException.class);
    }

    @Test
    void replaysAPurchaseWithTheSameKey() {
        keyAlreadyUsedBy(purchase);

        assertThat(service.purchase(WALLET_ID, KEY, AMOUNT, "booking-1")).isSameAs(purchase);
    }

    @Test
    void rejectsAKeyUsedForADifferentAmount() {
        keyAlreadyUsedBy(WalletTransaction.purchase(WALLET_ID, KEY, new BigDecimal("99.00"), "booking-1"));

        assertThatThrownBy(() -> service.purchase(WALLET_ID, KEY, AMOUNT, "booking-1"))
                .isInstanceOf(IdempotencyConflictException.class);
    }

    @Test
    void rejectsAKeyUsedForADifferentReference() {
        keyAlreadyUsedBy(purchase);

        // The same amount spent on something else is not the same purchase.
        assertThatThrownBy(() -> service.purchase(WALLET_ID, KEY, AMOUNT, "booking-2"))
                .isInstanceOf(IdempotencyConflictException.class);
        assertThatThrownBy(() -> service.purchase(WALLET_ID, KEY, AMOUNT, null))
                .isInstanceOf(IdempotencyConflictException.class);
    }

    @Test
    void rejectsAKeyUsedForADeposit() {
        keyAlreadyUsedBy(WalletTransaction.pendingDeposit(WALLET_ID, KEY, AMOUNT));

        assertThatThrownBy(() -> service.purchase(WALLET_ID, KEY, AMOUNT, "booking-1"))
                .isInstanceOf(IdempotencyConflictException.class);
    }

    @Test
    void refundsAPurchase() {
        WalletTransaction refund = WalletTransaction.refundOf(purchase);
        when(ledger.refund(WALLET_ID, PURCHASE_ID)).thenReturn(Optional.of(refund));

        assertThat(service.refund(WALLET_ID, PURCHASE_ID)).isSameAs(refund);
    }

    @Test
    void refundingAgainReturnsTheFirstRefund() {
        WalletTransaction refund = WalletTransaction.refundOf(purchase);
        when(ledger.refund(WALLET_ID, PURCHASE_ID)).thenReturn(Optional.empty());
        when(transactions.findByRefundedTransactionId(PURCHASE_ID)).thenReturn(Optional.of(refund));

        assertThat(service.refund(WALLET_ID, PURCHASE_ID)).isSameAs(refund);
    }

    private void keyAlreadyUsedBy(WalletTransaction first) {
        when(ledger.purchase(any(), any(), any(), any())).thenReturn(Optional.empty());
        when(transactions.findByWalletIdAndIdempotencyKey(WALLET_ID, KEY)).thenReturn(Optional.of(first));
    }
}
