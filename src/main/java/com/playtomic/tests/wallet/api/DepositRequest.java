package com.playtomic.tests.wallet.api;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.math.BigDecimal;

record DepositRequest(
        @Schema(description = "Number of the card to charge", example = "4242 4242 4242 4242")
        @NotBlank String creditCard,
        @Schema(description = "At most two decimals", example = "25.50")
        @NotNull @Positive @Digits(integer = 12, fraction = 2) BigDecimal amount) {

    /** The card number must never reach a log line. */
    @Override
    public String toString() {
        return "DepositRequest[creditCard=****, amount=" + amount + "]";
    }
}
