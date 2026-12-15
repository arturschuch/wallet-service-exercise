package com.playtomic.tests.wallet.core;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@RequiredArgsConstructor
class DepositMetrics implements MeterBinder {

    private final WalletTransactionRepository transactions;

    @Override
    public void bindTo(MeterRegistry registry) {
        for (TransactionStatus status : List.of(TransactionStatus.PENDING,
                TransactionStatus.RECONCILIATION, TransactionStatus.REFUND_PENDING)) {
            Gauge.builder("wallet.deposits", transactions, repository -> repository.countByStatus(status))
                    .tag("status", status.name())
                    .register(registry);
        }
    }
}
