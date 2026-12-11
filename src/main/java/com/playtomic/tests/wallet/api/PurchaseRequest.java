package com.playtomic.tests.wallet.api;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

record PurchaseRequest(
        @Schema(description = "At most two decimals", example = "12.50")
        @NotNull @Positive @Digits(integer = 12, fraction = 2) BigDecimal amount,
        @Schema(description = "Optional. What the money is spent on, in the caller's words", example = "booking-77")
        @Size(max = 255) String reference) {
}
