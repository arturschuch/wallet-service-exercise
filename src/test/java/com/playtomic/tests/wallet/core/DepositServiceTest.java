package com.playtomic.tests.wallet.core;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Unit test of the deposit flow: every collaborator is a mock, only the decisions are tested. */
@ExtendWith(MockitoExtension.class)
class DepositServiceTest {

    static final UUID WALLET_ID = UUID.randomUUID();
    static final String KEY = "key-1";
    static final String CARD = "4242 4242 4242 4242";
    static final BigDecimal AMOUNT = new BigDecimal("25.00");

    @Mock WalletLedger ledger;
    @Mock WalletTransactionRepository transactions;
    @Mock PaymentGateway payments;
    @InjectMocks DepositService service;

    WalletTransaction pending;

    @BeforeEach
    void setUp() {
        pending = WalletTransaction.pendingDeposit(WALLET_ID, KEY, AMOUNT);
    }

    @Test
    void chargesTheCardAndThenCreditsTheWallet() {
        WalletTransaction completed = transactionWithStatus(TransactionStatus.COMPLETED, AMOUNT);
        when(ledger.openDeposit(WALLET_ID, KEY, AMOUNT)).thenReturn(Optional.of(pending));
        when(payments.charge(CARD, AMOUNT)).thenReturn("payment-1");
        when(ledger.completeDeposit(pending, "payment-1")).thenReturn(Optional.of(completed));

        assertThat(service.deposit(WALLET_ID, KEY, CARD, AMOUNT)).isSameAs(completed);

        InOrder order = inOrder(ledger, payments);
        order.verify(ledger).openDeposit(WALLET_ID, KEY, AMOUNT);
        order.verify(payments).charge(CARD, AMOUNT);
        order.verify(ledger).completeDeposit(pending, "payment-1");
        verify(payments, never()).refund(any());
    }

    @Test
    void doesNotChargeWhenTheWalletDoesNotExist() {
        when(ledger.openDeposit(WALLET_ID, KEY, AMOUNT)).thenThrow(new WalletNotFoundException(WALLET_ID));

        assertThatThrownBy(() -> service.deposit(WALLET_ID, KEY, CARD, AMOUNT))
                .isInstanceOf(WalletNotFoundException.class);

        verifyNoInteractions(payments);
    }

    // ---------------------------------------------------------------- the charge fails

    @Test
    void failsTheDepositWhenThePaymentsPlatformRejectsTheCharge() {
        when(ledger.openDeposit(WALLET_ID, KEY, AMOUNT)).thenReturn(Optional.of(pending));
        when(payments.charge(CARD, AMOUNT)).thenThrow(new PaymentRejectedException("amount_too_small", "the amount is too small"));
        when(ledger.failDeposit(pending, null, "amount_too_small")).thenReturn(true);

        assertThatThrownBy(() -> service.deposit(WALLET_ID, KEY, CARD, AMOUNT))
                .isInstanceOfSatisfying(DepositRejectedException.class,
                        e -> assertThat(e.getReason()).isEqualTo("amount_too_small"));

        verify(ledger, never()).changeFailureReason(any(), any(), any());
        verify(ledger, never()).completeDeposit(any(), any());
    }

    @Test
    void keepsWhatThePlatformSaidWhenTheDepositWasGivenUpMeanwhile() {
        when(ledger.openDeposit(WALLET_ID, KEY, AMOUNT)).thenReturn(Optional.of(pending));
        when(payments.charge(CARD, AMOUNT)).thenThrow(new PaymentRejectedException("amount_too_small", "the amount is too small"));
        // The platform took so long to say no that the deposit had already been failed as unconfirmed.
        when(ledger.failDeposit(pending, null, "amount_too_small")).thenReturn(false);

        assertThatThrownBy(() -> service.deposit(WALLET_ID, KEY, CARD, AMOUNT))
                .isInstanceOf(DepositRejectedException.class);

        // Now it is known that nothing was charged, so it must not stay marked as something to check.
        verify(ledger).changeFailureReason(pending, DepositService.CHARGE_UNCONFIRMED, "amount_too_small");
    }

    @Test
    void failsTheDepositWhenThePaymentsPlatformIsNotAvailable() {
        when(ledger.openDeposit(WALLET_ID, KEY, AMOUNT)).thenReturn(Optional.of(pending));
        when(payments.charge(CARD, AMOUNT)).thenThrow(new PaymentGatewayUnavailableException("connection refused", null));
        when(ledger.failDeposit(pending, null, DepositService.PLATFORM_UNAVAILABLE)).thenReturn(true);

        assertThatThrownBy(() -> service.deposit(WALLET_ID, KEY, CARD, AMOUNT))
                .isInstanceOf(PaymentGatewayUnavailableException.class);

        // Nothing was charged for sure, so there is nothing to check and nothing to refund.
        verify(ledger).failDeposit(pending, null, DepositService.PLATFORM_UNAVAILABLE);
        verify(ledger, never()).completeDeposit(any(), any());
        verify(payments, never()).refund(any());
    }

    @Test
    void failsTheDepositAsUnconfirmedWhenTheOutcomeOfTheChargeIsUnknown() {
        when(ledger.openDeposit(WALLET_ID, KEY, AMOUNT)).thenReturn(Optional.of(pending));
        when(payments.charge(CARD, AMOUNT)).thenThrow(new PaymentGatewayException("timeout", null));

        assertThatThrownBy(() -> service.deposit(WALLET_ID, KEY, CARD, AMOUNT))
                .isInstanceOf(PaymentGatewayException.class);

        // Not credited, and not left pending either: it ends as failed, with the reason that says "check it".
        verify(ledger).failDeposit(pending, null, DepositService.CHARGE_UNCONFIRMED);
        verify(ledger, never()).completeDeposit(any(), any());
        verify(payments, never()).refund(any());
    }

    // ---------------------------------------------------------------- charged, but not credited

    @Test
    void refundsTheChargeWhenTheWalletCannotBeCredited() {
        when(ledger.openDeposit(WALLET_ID, KEY, AMOUNT)).thenReturn(Optional.of(pending));
        when(payments.charge(CARD, AMOUNT)).thenReturn("payment-1");
        when(ledger.completeDeposit(pending, "payment-1")).thenThrow(new IllegalStateException("database down"));
        when(ledger.oweRefund(pending, "payment-1", DepositService.REFUND_PENDING)).thenReturn(true);

        assertThatThrownBy(() -> service.deposit(WALLET_ID, KEY, CARD, AMOUNT))
                .isInstanceOf(DepositNotCreditedException.class);

        // Owed first; only once the platform gave the money back it stops being owed.
        InOrder order = inOrder(ledger, payments);
        order.verify(ledger).oweRefund(pending, "payment-1", DepositService.REFUND_PENDING);
        order.verify(payments).refund("payment-1");
        order.verify(ledger).changeFailureReason(pending, DepositService.REFUND_PENDING, DepositService.REFUNDED);
    }

    @Test
    void refundsTheChargeWhenTheDepositWasFailedWhileItWasBeingCharged() {
        when(ledger.openDeposit(WALLET_ID, KEY, AMOUNT)).thenReturn(Optional.of(pending));
        when(payments.charge(CARD, AMOUNT)).thenReturn("payment-1");
        // Somebody gave the deposit up first, so it can not be completed any more.
        when(ledger.completeDeposit(pending, "payment-1")).thenReturn(Optional.empty());
        when(ledger.oweRefund(pending, "payment-1", DepositService.REFUND_PENDING)).thenReturn(true);

        assertThatThrownBy(() -> service.deposit(WALLET_ID, KEY, CARD, AMOUNT))
                .isInstanceOf(DepositNotCreditedException.class);

        verify(payments).refund("payment-1");
        verify(ledger).changeFailureReason(pending, DepositService.REFUND_PENDING, DepositService.REFUNDED);
    }

    @Test
    void doesNotRefundAChargeItCouldNotRecordAsOwed() {
        when(ledger.openDeposit(WALLET_ID, KEY, AMOUNT)).thenReturn(Optional.of(pending));
        when(payments.charge(CARD, AMOUNT)).thenReturn("payment-1");
        // The database is down for the credit, and still down when the refund is to be recorded.
        when(ledger.completeDeposit(pending, "payment-1")).thenThrow(new IllegalStateException("database down"));
        when(ledger.oweRefund(pending, "payment-1", DepositService.REFUND_PENDING))
                .thenThrow(new IllegalStateException("database still down"));

        assertThatThrownBy(() -> service.deposit(WALLET_ID, KEY, CARD, AMOUNT))
                .isInstanceOf(IllegalStateException.class);

        // A refund nobody recorded could later meet a credit that did go through. The deposit stays
        // pending, is failed as unconfirmed by the job, and the payment id is in the log.
        verify(payments, never()).refund(any());
    }

    @Test
    void keepsTheRefundOwedWhenThePaymentsPlatformDoesNotConfirmIt() {
        when(ledger.openDeposit(WALLET_ID, KEY, AMOUNT)).thenReturn(Optional.of(pending));
        when(payments.charge(CARD, AMOUNT)).thenReturn("payment-1");
        when(ledger.completeDeposit(pending, "payment-1")).thenThrow(new IllegalStateException("database down"));
        when(ledger.oweRefund(pending, "payment-1", DepositService.REFUND_PENDING)).thenReturn(true);
        doThrow(new PaymentGatewayException("timeout", null)).when(payments).refund("payment-1");

        // The caller is told about the deposit, not about the refund.
        assertThatThrownBy(() -> service.deposit(WALLET_ID, KEY, CARD, AMOUNT))
                .isInstanceOf(DepositNotCreditedException.class);

        // The charge is still out there, and the ledger keeps saying so.
        verify(ledger, never()).changeFailureReason(any(), any(), any());
    }

    @Test
    void returnsTheDepositWhenItWasCreditedAfterAll() {
        WalletTransaction completed = transactionWithStatus(TransactionStatus.COMPLETED, AMOUNT);
        when(ledger.openDeposit(WALLET_ID, KEY, AMOUNT)).thenReturn(Optional.of(pending));
        when(payments.charge(CARD, AMOUNT)).thenReturn("payment-1");
        // The credit was committed and only its answer was lost.
        when(ledger.completeDeposit(pending, "payment-1")).thenThrow(new IllegalStateException("lost the commit ack"));
        when(ledger.oweRefund(pending, "payment-1", DepositService.REFUND_PENDING)).thenReturn(false);
        when(transactions.findById(pending.getId())).thenReturn(Optional.of(completed));

        assertThat(service.deposit(WALLET_ID, KEY, CARD, AMOUNT)).isSameAs(completed);

        verify(payments, never()).refund(any());
    }

    // ---------------------------------------------------------------- the key was already used

    @Test
    void replaysACompletedDepositWithoutChargingAgain() {
        WalletTransaction completed = transactionWithStatus(TransactionStatus.COMPLETED, AMOUNT);
        keyAlreadyUsedBy(completed);

        assertThat(service.deposit(WALLET_ID, KEY, CARD, AMOUNT)).isSameAs(completed);

        verifyNoInteractions(payments);
    }

    @Test
    void rejectsARepeatedKeyWhileTheFirstRequestIsStillRunning() {
        keyAlreadyUsedBy(transactionWithStatus(TransactionStatus.PENDING, AMOUNT));

        assertThatThrownBy(() -> service.deposit(WALLET_ID, KEY, CARD, AMOUNT))
                .isInstanceOf(IdempotencyConflictException.class);

        verifyNoInteractions(payments);
    }

    @Test
    void rejectsARepeatedKeyUsedForADifferentAmount() {
        keyAlreadyUsedBy(transactionWithStatus(TransactionStatus.COMPLETED, new BigDecimal("99.00")));

        assertThatThrownBy(() -> service.deposit(WALLET_ID, KEY, CARD, AMOUNT))
                .isInstanceOf(IdempotencyConflictException.class);

        verifyNoInteractions(payments);
    }

    @Test
    void rejectsARepeatedKeyUsedForAPurchase() {
        keyAlreadyUsedBy(WalletTransaction.purchase(WALLET_ID, KEY, AMOUNT, "booking-1"));

        assertThatThrownBy(() -> service.deposit(WALLET_ID, KEY, CARD, AMOUNT))
                .isInstanceOf(IdempotencyConflictException.class);

        verifyNoInteractions(payments);
    }

    /** A replay gets the exception the first request got, so the client reads the same answer twice. */
    @Test
    void replaysAFailedDepositAsTheFailureItEndedWith() {
        Map<String, Class<? extends RuntimeException>> answers = Map.of(
                "amount_too_small", DepositRejectedException.class,
                DepositService.PLATFORM_UNAVAILABLE, PaymentGatewayUnavailableException.class,
                DepositService.CHARGE_UNCONFIRMED, PaymentGatewayException.class,
                DepositService.REFUND_PENDING, DepositNotCreditedException.class,
                DepositService.REFUNDED, DepositNotCreditedException.class);

        answers.forEach((reason, answer) -> {
            keyAlreadyUsedBy(failedWith(reason));

            assertThatThrownBy(() -> service.deposit(WALLET_ID, KEY, CARD, AMOUNT))
                    .as(reason).isExactlyInstanceOf(answer);
        });

        verifyNoInteractions(payments);
    }

    @Test
    void replaysARejectedDepositWithTheSameReason() {
        keyAlreadyUsedBy(failedWith("amount_too_small"));

        assertThatThrownBy(() -> service.deposit(WALLET_ID, KEY, CARD, AMOUNT))
                .isInstanceOfSatisfying(DepositRejectedException.class,
                        e -> assertThat(e.getReason()).isEqualTo("amount_too_small"));
    }

    private void keyAlreadyUsedBy(WalletTransaction first) {
        when(ledger.openDeposit(WALLET_ID, KEY, AMOUNT)).thenReturn(Optional.empty());
        when(transactions.findByWalletIdAndIdempotencyKey(WALLET_ID, KEY)).thenReturn(Optional.of(first));
    }

    private static WalletTransaction failedWith(String reason) {
        WalletTransaction transaction = transactionWithStatus(TransactionStatus.FAILED, AMOUNT);
        ReflectionTestUtils.setField(transaction, "failureReason", reason);
        return transaction;
    }

    private static WalletTransaction transactionWithStatus(TransactionStatus status, BigDecimal amount) {
        WalletTransaction transaction = WalletTransaction.pendingDeposit(WALLET_ID, KEY, amount);
        ReflectionTestUtils.setField(transaction, "status", status);
        return transaction;
    }
}
