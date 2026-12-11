package com.playtomic.tests.wallet.core;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

/**
 * Deposits money into a wallet in three steps, each one its own database transaction:
 * record a pending deposit, charge the card, credit the wallet.
 *
 * The charge is a remote call, so it deliberately runs outside any database transaction:
 * no connection or row lock is held while we wait for the payments platform.
 *
 * A deposit always ends: completed, or failed with the reason. The reasons below are the ones
 * that say something about the charge. Any other reason is the code of a refusal by the platform.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DepositService {

    /** The platform could not be reached or did not take the request: nothing was charged. */
    static final String PLATFORM_UNAVAILABLE = "payments_platform_unavailable";
    /**
     * Nobody knows whether the card was charged: the platform timed out or failed, or the instance
     * died half way. The wallet is not credited, and the deposit has to be checked with the platform.
     */
    static final String CHARGE_UNCONFIRMED = "charge_unconfirmed";
    /** The card was charged, the wallet was not credited, and the charge has not been given back yet. */
    static final String REFUND_PENDING = "credit_failed_refund_pending";
    static final String REFUNDED = "credit_failed_refunded";

    private final WalletLedger ledger;
    private final WalletTransactionRepository transactions;
    private final PaymentGateway payments;

    public WalletTransaction deposit(UUID walletId, String idempotencyKey, String creditCardNumber, BigDecimal amount) {
        Optional<WalletTransaction> opened = ledger.openDeposit(walletId, idempotencyKey, amount);
        if (opened.isEmpty()) {
            return replay(transactions.findByWalletIdAndIdempotencyKey(walletId, idempotencyKey).orElseThrow(), amount);
        }
        WalletTransaction deposit = opened.get();
        // In production I would not charge from the request. An outbox row written together with the
        // pending deposit would be picked up by a worker, so the charge survives a crash and no request
        // waits for the platform. That needs an idempotency key on the charge, or a retry could charge
        // twice, and a card token to store instead of the number. The simulator has neither.
        String paymentId = charge(deposit, creditCardNumber);
        return credit(deposit, paymentId);
    }

    /**
     * Answers a repeated request with the outcome of the first one, without charging again.
     * The card is not compared, because it is never stored: a key identifies a deposit of an amount.
     */
    private WalletTransaction replay(WalletTransaction first, BigDecimal amount) {
        if (first.getType() != TransactionType.DEPOSIT || first.getAmount().compareTo(amount) != 0) {
            throw new IdempotencyConflictException("This idempotency key was already used for a different request");
        }
        return switch (first.getStatus()) {
            case COMPLETED -> first;
            case PENDING -> throw new IdempotencyConflictException(
                    "A deposit with this idempotency key is still being processed");
            case FAILED -> throw failure(first.getFailureReason());
        };
    }

    /** The exception a deposit that failed for this reason was answered with, so a replay is answered the same. */
    private static RuntimeException failure(String reason) {
        if (PLATFORM_UNAVAILABLE.equals(reason)) {
            return new PaymentGatewayUnavailableException("The payments platform was not available", null);
        }
        if (CHARGE_UNCONFIRMED.equals(reason)) {
            return new PaymentGatewayException("The payments platform did not confirm the charge", null);
        }
        if (REFUND_PENDING.equals(reason) || REFUNDED.equals(reason)) {
            return new DepositNotCreditedException();
        }
        return new DepositRejectedException(reason);
    }

    private String charge(WalletTransaction deposit, String creditCardNumber) {
        try {
            return payments.charge(creditCardNumber, deposit.getAmount());
        } catch (PaymentRejectedException rejected) {
            fail(deposit, rejected.getReason());
            throw new DepositRejectedException(rejected.getReason());
        } catch (PaymentGatewayUnavailableException unavailable) {
            // It is certain that nothing was charged.
            log.error("Deposit {} failed because the payments platform is not available", deposit.getId(), unavailable);
            fail(deposit, PLATFORM_UNAVAILABLE);
            throw unavailable;
        } catch (PaymentGatewayException unknown) {
            // The card may have been charged, and there is no payment id to credit or to refund.
            // The deposit ends here, failed, and its reason says that it has to be checked.
            log.error("Deposit {} failed because its charge was not confirmed", deposit.getId(), unknown);
            ledger.failDeposit(deposit, null, CHARGE_UNCONFIRMED);
            throw unknown;
        }
    }

    /**
     * Fails a deposit that was certainly not charged. If it was given up as unconfirmed while the
     * platform was answering, what the platform said replaces that: there is nothing to check.
     */
    private void fail(WalletTransaction deposit, String reason) {
        if (!ledger.failDeposit(deposit, null, reason)) {
            ledger.changeFailureReason(deposit, CHARGE_UNCONFIRMED, reason);
        }
    }

    private WalletTransaction credit(WalletTransaction deposit, String paymentId) {
        try {
            Optional<WalletTransaction> completed = ledger.completeDeposit(deposit, paymentId);
            if (completed.isPresent()) {
                return completed.get();
            }
            // Only possible when this request took so long that the deposit was given up meanwhile.
            log.error("Deposit {} was charged as payment {} after it had been failed", deposit.getId(), paymentId);
        } catch (RuntimeException creditFailure) {
            log.error("Deposit {} was charged as payment {} but the wallet could not be credited",
                    deposit.getId(), paymentId, creditFailure);
        }
        return giveBack(deposit, paymentId);
    }

    /** The card was charged and the wallet was not credited: the charge goes back. */
    private WalletTransaction giveBack(WalletTransaction deposit, String paymentId) {
        // Recorded as owed before the refund is asked for. A deposit is then never both credited and
        // refunded, and if the refund fails the ledger still knows which payment has to be given back.
        // If it can not even be recorded (the database is down), the refund is not sent: this throws,
        // the payment id is in the log line of the failed credit, and the deposit ends as unconfirmed.
        if (!ledger.oweRefund(deposit, paymentId, REFUND_PENDING)) {
            // Nothing is owed because it is completed: the credit went through and only its answer was lost.
            return transactions.findById(deposit.getId())
                    .filter(found -> found.getStatus() == TransactionStatus.COMPLETED)
                    .orElseThrow(DepositNotCreditedException::new);
        }
        try {
            payments.refund(paymentId);
        } catch (RuntimeException refundFailure) {
            log.error("Deposit {} (payment {}) could not be refunded and is still owed",
                    deposit.getId(), paymentId, refundFailure);
            throw new DepositNotCreditedException();
        }
        try {
            ledger.changeFailureReason(deposit, REFUND_PENDING, REFUNDED);
        } catch (RuntimeException markFailure) {
            log.error("Deposit {} (payment {}) was refunded but is still recorded as owed",
                    deposit.getId(), paymentId, markFailure);
        }
        throw new DepositNotCreditedException();
    }
}
