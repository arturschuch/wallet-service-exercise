package com.playtomic.tests.wallet.core;

import lombok.Getter;

/** The payments platform refused the charge. Nothing was charged. */
@Getter
public class PaymentRejectedException extends RuntimeException {

    /** Short stable code, stored with the failed transaction. */
    private final String reason;

    public PaymentRejectedException(String reason, String message) {
        super(message);
        this.reason = reason;
    }
}
