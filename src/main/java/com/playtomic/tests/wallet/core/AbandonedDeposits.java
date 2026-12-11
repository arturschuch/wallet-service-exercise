package com.playtomic.tests.wallet.core;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * Ends the deposits that nobody is going to end. A request resolves its own deposit, whatever
 * happens with the charge. The only deposit that stays pending is the one whose instance died
 * between recording it and resolving it, and then nobody knows whether the card was charged.
 *
 * The timeout is much longer than a request can take, so a deposit this old has no request
 * behind it. If one were still running after all, it would find the deposit failed, would not
 * credit it, and would refund its own charge.
 */
@Component
@Slf4j
class AbandonedDeposits {

    private final WalletLedger ledger;
    private final Duration pendingTimeout;

    AbandonedDeposits(WalletLedger ledger, @Value("${wallet.deposit.pending-timeout}") Duration pendingTimeout) {
        this.ledger = ledger;
        this.pendingTimeout = pendingTimeout;
    }

    @Scheduled(fixedDelayString = "${wallet.deposit.abandoned-check-interval}")
    void failThem() {
        int failed = ledger.failDepositsPendingSince(
                Instant.now().minus(pendingTimeout), DepositService.CHARGE_UNCONFIRMED);
        if (failed > 0) {
            log.error("{} deposits were pending for more than {} and were failed as {}: "
                    + "they have to be checked with the payments platform", failed, pendingTimeout,
                    DepositService.CHARGE_UNCONFIRMED);
        }
    }
}
