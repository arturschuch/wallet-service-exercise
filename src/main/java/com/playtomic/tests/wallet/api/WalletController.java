package com.playtomic.tests.wallet.api;

import com.playtomic.tests.wallet.core.DepositService;
import com.playtomic.tests.wallet.core.PurchaseService;
import com.playtomic.tests.wallet.core.WalletService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.util.UUID;

@RestController
@RequestMapping("/wallets")
@Tag(name = "Wallets")
@RequiredArgsConstructor
class WalletController {

    static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    private final WalletService walletService;
    private final DepositService depositService;
    private final PurchaseService purchaseService;

    @Operation(summary = "Create a wallet")
    @ApiResponse(responseCode = "201", description = "The new wallet, with a balance of zero")
    @PostMapping
    ResponseEntity<WalletResponse> create() {
        WalletResponse wallet = WalletResponse.from(walletService.create());
        return ResponseEntity.created(URI.create("/wallets/" + wallet.id())).body(wallet);
    }

    @Operation(summary = "Get a wallet and its balance")
    @ApiResponse(responseCode = "200", description = "The wallet")
    @ApiResponse(responseCode = "400", ref = OpenApiConfig.INVALID_REQUEST)
    @ApiResponse(responseCode = "404", ref = OpenApiConfig.WALLET_NOT_FOUND)
    @GetMapping("/{walletId}")
    WalletResponse get(@PathVariable UUID walletId) {
        return WalletResponse.from(walletService.get(walletId));
    }

    @Operation(summary = "List the transactions of the wallet, newest first",
            description = "Includes pending deposits, reconciliation cases, failures and refund outcomes.")
    @ApiResponse(responseCode = "200", description = "One page of transactions")
    @ApiResponse(responseCode = "400", ref = OpenApiConfig.INVALID_REQUEST)
    @ApiResponse(responseCode = "404", ref = OpenApiConfig.WALLET_NOT_FOUND)
    @GetMapping("/{walletId}/transactions")
    TransactionsResponse transactions(@PathVariable UUID walletId,
                                      @Parameter(description = "Page to read, starting at 0")
                                      @RequestParam(defaultValue = "0") @Min(0) int page,
                                      @Parameter(description = "Transactions per page")
                                      @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return TransactionsResponse.from(walletService.transactions(walletId, page, size));
    }

    @Operation(summary = "Add money to the wallet, charged to a credit card",
            description = """
                    The exercise calls this a top-up. The card is charged through the payments platform and, \
                    once the charge is confirmed, the amount is added to the balance. \
                    Retry with the original key. A new key can charge the card again, even for the same amount.""")
    @ApiResponse(responseCode = "201", description = "The deposit, completed")
    @ApiResponse(responseCode = "400", ref = OpenApiConfig.INVALID_REQUEST)
    @ApiResponse(responseCode = "404", ref = OpenApiConfig.WALLET_NOT_FOUND)
    @ApiResponse(responseCode = "409", ref = OpenApiConfig.IDEMPOTENCY_CONFLICT)
    @ApiResponse(responseCode = "422", ref = OpenApiConfig.CHARGE_REJECTED)
    @ApiResponse(responseCode = "500", ref = OpenApiConfig.DEPOSIT_NOT_CREDITED)
    @ApiResponse(responseCode = "502", ref = OpenApiConfig.PAYMENTS_PLATFORM_FAILED)
    @ApiResponse(responseCode = "503", ref = OpenApiConfig.PAYMENTS_PLATFORM_UNAVAILABLE)
    @PostMapping("/{walletId}/deposits")
    @ResponseStatus(HttpStatus.CREATED)
    TransactionResponse deposit(@PathVariable UUID walletId,
                                @Parameter(description = OpenApiConfig.IDEMPOTENCY_KEY_DESCRIPTION)
                                @RequestHeader(IDEMPOTENCY_KEY) @NotBlank @Size(max = 255) String idempotencyKey,
                                @Valid @RequestBody DepositRequest request) {
        return TransactionResponse.from(depositService.deposit(
                walletId, idempotencyKey, request.creditCard(), twoDecimals(request.amount())));
    }

    @Operation(summary = "Spend money from the wallet",
            description = "The amount is taken from the balance only if there is enough.")
    @ApiResponse(responseCode = "201", description = "The purchase")
    @ApiResponse(responseCode = "400", ref = OpenApiConfig.INVALID_REQUEST)
    @ApiResponse(responseCode = "404", ref = OpenApiConfig.WALLET_NOT_FOUND)
    @ApiResponse(responseCode = "409", ref = OpenApiConfig.IDEMPOTENCY_CONFLICT)
    @ApiResponse(responseCode = "422", ref = OpenApiConfig.INSUFFICIENT_FUNDS)
    @PostMapping("/{walletId}/purchases")
    @ResponseStatus(HttpStatus.CREATED)
    TransactionResponse purchase(@PathVariable UUID walletId,
                                 @Parameter(description = OpenApiConfig.IDEMPOTENCY_KEY_DESCRIPTION)
                                 @RequestHeader(IDEMPOTENCY_KEY) @NotBlank @Size(max = 255) String idempotencyKey,
                                 @Valid @RequestBody PurchaseRequest request) {
        return TransactionResponse.from(purchaseService.purchase(
                walletId, idempotencyKey, twoDecimals(request.amount()), request.reference()));
    }

    @Operation(summary = "Refund a purchase",
            description = """
                    The whole amount of the purchase goes back to the wallet. A purchase is refunded once: \
                    asking again returns the same refund, so no idempotency key is needed.""")
    @ApiResponse(responseCode = "201", description = "The refund")
    @ApiResponse(responseCode = "400", ref = OpenApiConfig.INVALID_REQUEST)
    @ApiResponse(responseCode = "404", ref = OpenApiConfig.PURCHASE_NOT_FOUND)
    @PostMapping("/{walletId}/purchases/{purchaseId}/refunds")
    @ResponseStatus(HttpStatus.CREATED)
    TransactionResponse refund(@PathVariable UUID walletId, @PathVariable UUID purchaseId) {
        return TransactionResponse.from(purchaseService.refund(walletId, purchaseId));
    }

    /** Validation guarantees at most two decimals, so this never rounds. */
    private static BigDecimal twoDecimals(BigDecimal amount) {
        return amount.setScale(2, RoundingMode.UNNECESSARY);
    }
}
