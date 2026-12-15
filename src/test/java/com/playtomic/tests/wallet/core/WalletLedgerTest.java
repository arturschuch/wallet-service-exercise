package com.playtomic.tests.wallet.core;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Persistence test: the ledger against a real PostgreSQL with the Flyway schema, started by Testcontainers.
 *
 * The test itself runs without a transaction, so each call to the ledger opens and commits or
 * rolls back its own, as it does in the application. Every test works on a wallet of its own.
 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(WalletLedger.class)
@ActiveProfiles(profiles = "test")
@Testcontainers
class WalletLedgerTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static final BigDecimal AMOUNT = new BigDecimal("25.00");

    @Autowired WalletLedger ledger;
    @Autowired WalletRepository wallets;
    @Autowired WalletTransactionRepository transactions;

    final String paymentId = UUID.randomUUID().toString();
    UUID walletId;

    @BeforeEach
    void setUp() {
        walletId = wallets.saveAndFlush(Wallet.empty()).getId();
    }

    @Test
    void anOpenDepositIsPendingAndDoesNotTouchTheBalance() {
        WalletTransaction deposit = ledger.openDeposit(walletId, "key-1", AMOUNT).orElseThrow();

        assertThat(deposit.getStatus()).isEqualTo(TransactionStatus.PENDING);
        assertThat(balance()).isEqualByComparingTo("0.00");
    }

    @Test
    void whatIsRecordedReadsBackAsItWasWritten() {
        fund("100.00");
        WalletTransaction purchase = ledger.purchase(walletId, "key-1", new BigDecimal("30.00"), "booking-1").orElseThrow();
        WalletTransaction refund = ledger.refund(walletId, purchase.getId()).orElseThrow();

        assertThat(transactions.findById(purchase.getId()).orElseThrow())
                .usingRecursiveComparison().isEqualTo(purchase);
        assertThat(transactions.findById(refund.getId()).orElseThrow())
                .usingRecursiveComparison().isEqualTo(refund);
    }

    @Test
    void completingADepositCreditsTheWallet() {
        WalletTransaction deposit = ledger.openDeposit(walletId, "key-1", AMOUNT).orElseThrow();

        WalletTransaction completed = ledger.completeDeposit(deposit, paymentId).orElseThrow();

        assertThat(completed.getStatus()).isEqualTo(TransactionStatus.COMPLETED);
        assertThat(completed.getPaymentId()).isEqualTo(paymentId);
        assertThat(balance()).isEqualByComparingTo("25.00");
    }

    @Test
    void completingTheSameDepositTwiceCreditsOnce() {
        WalletTransaction deposit = ledger.openDeposit(walletId, "key-1", AMOUNT).orElseThrow();

        assertThat(ledger.completeDeposit(deposit, paymentId)).isPresent();
        assertThat(ledger.completeDeposit(deposit, paymentId)).isPresent();

        assertThat(balance()).isEqualByComparingTo("25.00");
    }

    @Test
    void aFailedDepositCanNotBeCompletedLater() {
        WalletTransaction deposit = ledger.openDeposit(walletId, "key-1", AMOUNT).orElseThrow();

        assertThat(ledger.failDeposit(deposit, "amount_too_small")).isTrue();

        // The caller is told that it was not completed, so it knows it holds a charge that was not credited.
        assertThat(ledger.completeDeposit(deposit, paymentId)).isEmpty();
        assertThat(statusOf(deposit)).isEqualTo(TransactionStatus.FAILED);
        assertThat(balance()).isEqualByComparingTo("0.00");
    }

    @Test
    void aChargeThatWasNotCreditedIsOwedOnAPendingDeposit() {
        WalletTransaction deposit = ledger.openDeposit(walletId, "key-1", AMOUNT).orElseThrow();

        assertThat(ledger.oweRefund(deposit, paymentId)).isTrue();

        WalletTransaction after = transactions.findById(deposit.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(TransactionStatus.REFUND_PENDING);
        assertThat(after.getFailureReason()).isEqualTo(DepositService.REFUND_PENDING);
        assertThat(after.getPaymentId()).isEqualTo(paymentId);
    }

    @Test
    void aChargeThatArrivesAfterTheDepositWasGivenUpIsOwedToo() {
        WalletTransaction deposit = ledger.openDeposit(walletId, "key-1", AMOUNT).orElseThrow();
        ledger.requestReconciliation(deposit, null, "charge_unconfirmed");

        assertThat(ledger.completeDeposit(deposit, paymentId)).isEmpty();
        assertThat(ledger.oweRefund(deposit, paymentId)).isTrue();

        WalletTransaction after = transactions.findById(deposit.getId()).orElseThrow();
        assertThat(after.getFailureReason()).isEqualTo(DepositService.REFUND_PENDING);
        assertThat(after.getPaymentId()).isEqualTo(paymentId);
        assertThat(balance()).isEqualByComparingTo("0.00");
    }

    @Test
    void nothingIsOwedOnACompletedDeposit() {
        WalletTransaction deposit = ledger.openDeposit(walletId, "key-1", AMOUNT).orElseThrow();
        ledger.completeDeposit(deposit, paymentId);

        assertThat(ledger.oweRefund(deposit, paymentId)).isFalse();
        assertThat(statusOf(deposit)).isEqualTo(TransactionStatus.COMPLETED);
        assertThat(balance()).isEqualByComparingTo("25.00");
    }

    @Test
    void onlyOverdueDepositsAreFlaggedForReconciliation() {
        WalletTransaction abandoned = ledger.openDeposit(walletId, "key-1", AMOUNT).orElseThrow();
        WalletTransaction completed = ledger.openDeposit(walletId, "key-2", AMOUNT).orElseThrow();
        ledger.completeDeposit(completed, "payment-2");

        // Nothing is that old yet.
        ledger.flagDepositsPendingSince(Instant.now().minus(Duration.ofMinutes(2)));
        assertThat(statusOf(abandoned)).isEqualTo(TransactionStatus.PENDING);

        assertThat(ledger.flagDepositsPendingSince(Instant.now().plusSeconds(1))).isPositive();

        WalletTransaction after = transactions.findById(abandoned.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(TransactionStatus.RECONCILIATION);
        assertThat(after.getFailureReason()).isEqualTo("charge_unconfirmed");
        assertThat(statusOf(completed)).isEqualTo(TransactionStatus.COMPLETED);
        assertThat(balance()).isEqualByComparingTo("25.00");
    }

    @Test
    void aCompletedDepositCanNotBeFailedLater() {
        WalletTransaction deposit = ledger.openDeposit(walletId, "key-1", AMOUNT).orElseThrow();
        ledger.completeDeposit(deposit, paymentId);

        assertThat(ledger.failDeposit(deposit, "amount_too_small")).isFalse();
        assertThat(balance()).isEqualByComparingTo("25.00");
    }

    @Test
    void onlyAnOutstandingRefundCanBeConfirmed() {
        WalletTransaction deposit = ledger.openDeposit(walletId, "key-1", AMOUNT).orElseThrow();
        assertThat(ledger.confirmRefund(deposit, paymentId)).isFalse();
        assertThat(ledger.oweRefund(deposit, paymentId)).isTrue();
        assertThatThrownBy(() -> ledger.openDeposit(walletId, "key-2", AMOUNT))
                .isInstanceOf(IdempotencyConflictException.class);
        assertThat(ledger.confirmRefund(deposit, "another-payment")).isFalse();
        assertThat(ledger.confirmRefund(deposit, paymentId)).isTrue();
        assertThat(ledger.confirmRefund(deposit, paymentId)).isFalse();
        assertThat(statusOf(deposit)).isEqualTo(TransactionStatus.REFUNDED);
        assertThat(ledger.openDeposit(walletId, "key-2", AMOUNT)).isPresent();
    }

    @Test
    void aLateRejectionClearsTheReconciliationHold() {
        WalletTransaction deposit = ledger.openDeposit(walletId, "key-1", AMOUNT).orElseThrow();
        ledger.requestReconciliation(deposit, null, DepositService.CHARGE_UNCONFIRMED);
        assertThat(ledger.failDeposit(deposit, "amount_too_small")).isTrue();
        assertThat(statusOf(deposit)).isEqualTo(TransactionStatus.FAILED);
        assertThat(ledger.openDeposit(walletId, "key-2", AMOUNT)).isPresent();
    }

    @Test
    void theSameIdempotencyKeyIsRecordedOnceOnAWallet() {
        assertThat(ledger.openDeposit(walletId, "key-1", AMOUNT)).isPresent();

        // Not an error: the caller is told that the key was already used, and answers from the first one.
        assertThat(ledger.openDeposit(walletId, "key-1", AMOUNT)).isEmpty();
        assertThat(ledger.purchase(walletId, "key-1", AMOUNT, null)).isEmpty();
    }

    @Test
    void theSameIdempotencyKeyCanBeUsedOnAnotherWallet() {
        UUID otherWalletId = wallets.saveAndFlush(Wallet.empty()).getId();
        ledger.openDeposit(walletId, "key-1", AMOUNT);

        assertThat(ledger.openDeposit(otherWalletId, "key-1", AMOUNT)).isPresent();
    }

    @Test
    void aDepositNeedsAnExistingWallet() {
        assertThatThrownBy(() -> ledger.openDeposit(UUID.randomUUID(), "key-1", AMOUNT))
                .isInstanceOf(WalletNotFoundException.class);
    }

    @Test
    void aPurchaseTakesItsAmountFromTheWallet() {
        fund("100.00");

        WalletTransaction purchase = ledger.purchase(walletId, "key-1", new BigDecimal("30.00"), "booking-1").orElseThrow();

        assertThat(purchase.getType()).isEqualTo(TransactionType.PURCHASE);
        assertThat(purchase.getStatus()).isEqualTo(TransactionStatus.COMPLETED);
        assertThat(purchase.getReference()).isEqualTo("booking-1");
        assertThat(balance()).isEqualByComparingTo("70.00");
    }

    @Test
    void aPurchaseCanSpendTheWholeBalance() {
        fund("100.00");

        ledger.purchase(walletId, "key-1", new BigDecimal("100.00"), null);

        assertThat(balance()).isEqualByComparingTo("0.00");
    }

    @Test
    void aPurchaseCanNotSpendMoreThanTheBalance() {
        fund("10.00");

        assertThatThrownBy(() -> ledger.purchase(walletId, "key-1", new BigDecimal("10.01"), null))
                .isInstanceOf(InsufficientFundsException.class);

        assertThat(balance()).isEqualByComparingTo("10.00");
    }

    @Test
    void aPurchaseThatCanNotBePaidLeavesNothingBehind() {
        fund("10.00");

        assertThatThrownBy(() -> ledger.purchase(walletId, "key-1", new BigDecimal("10.01"), null))
                .isInstanceOf(InsufficientFundsException.class);

        // The purchase was inserted before the funds were checked: the rollback took it away again,
        // so its key is free and works once there is money.
        assertThat(transactions.findByWalletIdAndIdempotencyKey(walletId, "key-1")).isEmpty();
        assertThat(ledger.purchase(walletId, "key-1", new BigDecimal("10.00"), null)).isPresent();
        assertThat(balance()).isEqualByComparingTo("0.00");
    }

    @Test
    void aRepeatedPurchaseKeyDoesNotSpendAgain() {
        fund("100.00");
        assertThat(ledger.purchase(walletId, "key-1", new BigDecimal("30.00"), null)).isPresent();

        assertThat(ledger.purchase(walletId, "key-1", new BigDecimal("30.00"), null)).isEmpty();
        assertThat(balance()).isEqualByComparingTo("70.00");
    }

    @Test
    void aPurchaseNeedsAnExistingWallet() {
        assertThatThrownBy(() -> ledger.purchase(UUID.randomUUID(), "key-1", AMOUNT, null))
                .isInstanceOf(WalletNotFoundException.class);
    }

    @Test
    void aRefundGivesTheAmountOfThePurchaseBack() {
        fund("100.00");
        WalletTransaction purchase = ledger.purchase(walletId, "key-1", new BigDecimal("30.00"), "booking-1").orElseThrow();

        WalletTransaction refund = ledger.refund(walletId, purchase.getId()).orElseThrow();

        assertThat(refund.getType()).isEqualTo(TransactionType.REFUND);
        assertThat(refund.getAmount()).isEqualByComparingTo("30.00");
        assertThat(refund.getRefundedTransactionId()).isEqualTo(purchase.getId());
        assertThat(balance()).isEqualByComparingTo("100.00");
    }

    @Test
    void aPurchaseIsRefundedOnce() {
        fund("100.00");
        WalletTransaction purchase = ledger.purchase(walletId, "key-1", new BigDecimal("30.00"), null).orElseThrow();
        assertThat(ledger.refund(walletId, purchase.getId())).isPresent();

        assertThat(ledger.refund(walletId, purchase.getId())).isEmpty();
        assertThat(balance()).isEqualByComparingTo("100.00");
    }

    @Test
    void aDepositCanNotBeRefundedAsAPurchase() {
        WalletTransaction deposit = fund("100.00");

        assertThatThrownBy(() -> ledger.refund(walletId, deposit.getId()))
                .isInstanceOf(PurchaseNotFoundException.class);
    }

    @Test
    void aPurchaseCanNotBeRefundedThroughAnotherWallet() {
        fund("100.00");
        WalletTransaction purchase = ledger.purchase(walletId, "key-1", new BigDecimal("30.00"), null).orElseThrow();
        UUID otherWalletId = wallets.saveAndFlush(Wallet.empty()).getId();

        assertThatThrownBy(() -> ledger.refund(otherWalletId, purchase.getId()))
                .isInstanceOf(PurchaseNotFoundException.class);
    }

    private WalletTransaction fund(String amount) {
        WalletTransaction deposit = ledger.openDeposit(walletId, "funding", new BigDecimal(amount)).orElseThrow();
        return ledger.completeDeposit(deposit, paymentId).orElseThrow();
    }

    private TransactionStatus statusOf(WalletTransaction transaction) {
        return transactions.findById(transaction.getId()).orElseThrow().getStatus();
    }

    private BigDecimal balance() {
        return wallets.findById(walletId).orElseThrow().getBalance();
    }
}
