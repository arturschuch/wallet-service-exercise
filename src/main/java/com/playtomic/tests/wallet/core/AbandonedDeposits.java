package com.playtomic.tests.wallet.core;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/** An interrupted charge needs reconciliation even if its instance never comes back. */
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
    void flagAbandonedDeposits() {
        int flagged = ledger.flagDepositsPendingSince(Instant.now().minus(pendingTimeout));
        if (flagged > 0) {
            log.error("{} deposits pending for more than {} need reconciliation", flagged, pendingTimeout);
        }
    }
}
