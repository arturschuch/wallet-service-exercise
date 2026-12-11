package com.playtomic.tests.wallet.core;

import lombok.Getter;

/** The payments platform refused the charge, so nothing was charged and nothing was credited. */
@Getter
public class DepositRejectedException extends RuntimeException {

    /** The short code the payments platform's refusal was stored with. */
    private final String reason;

    public DepositRejectedException(String reason) {
        super("The payments platform rejected the charge: " + reason);
        this.reason = reason;
    }
}
