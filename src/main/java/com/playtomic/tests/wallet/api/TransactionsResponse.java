package com.playtomic.tests.wallet.api;

import com.playtomic.tests.wallet.core.WalletTransaction;
import org.springframework.data.domain.Slice;

import java.util.List;

/** One page of the history of a wallet, newest first. */
record TransactionsResponse(List<TransactionResponse> items, int page, int size, boolean hasNext) {

    static TransactionsResponse from(Slice<WalletTransaction> slice) {
        return new TransactionsResponse(
                slice.map(TransactionResponse::from).getContent(),
                slice.getNumber(),
                slice.getSize(),
                slice.hasNext());
    }
}
