package com.playtomic.tests.wallet.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.core.jackson.ModelResolver;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The parts of the API documentation that are not tied to one endpoint: the title and the
 * error responses, which the endpoints refer to by name. Everything else is generated from
 * the controller. Served at /swagger-ui.html and /v3/api-docs.
 */
@Configuration
class OpenApiConfig {

    static final String INVALID_REQUEST = "InvalidRequest";
    static final String WALLET_NOT_FOUND = "WalletNotFound";
    static final String PURCHASE_NOT_FOUND = "PurchaseNotFound";
    static final String IDEMPOTENCY_CONFLICT = "IdempotencyConflict";
    static final String CHARGE_REJECTED = "ChargeRejected";
    static final String INSUFFICIENT_FUNDS = "InsufficientFunds";
    static final String PAYMENTS_PLATFORM_FAILED = "PaymentsPlatformFailed";
    static final String PAYMENTS_PLATFORM_UNAVAILABLE = "PaymentsPlatformUnavailable";
    static final String DEPOSIT_NOT_CREDITED = "DepositNotCredited";

    static final String IDEMPOTENCY_KEY_DESCRIPTION = """
            Chosen by the client, unique per wallet. Repeating a request with the same key returns \
            the outcome of the first one instead of doing it again, so a request that timed out can be retried safely.""";

    /** Makes the documented field names follow the application's JSON settings (snake_case). */
    @Bean
    ModelResolver modelResolver(ObjectMapper objectMapper) {
        return new ModelResolver(objectMapper);
    }

    @Bean
    OpenAPI walletOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("Wallet service")
                        .version("v1")
                        .description("""
                                A wallet holds a balance. Money comes in with a deposit, charged to a credit card, \
                                goes out with a purchase, and comes back with the refund of a purchase.

                                Every movement is a transaction, and they all have the same shape. The amount is \
                                always positive: the type says whether money came in (`DEPOSIT`, `REFUND`) or went \
                                out (`PURCHASE`).

                                Errors are RFC 7807 problem documents."""))
                .components(new Components()
                        .addResponses(INVALID_REQUEST, problem(
                                "The request is not valid: a field, the paging, a missing Idempotency-Key, "
                                        + "or an id that is not a UUID. Field errors are listed under `errors`."))
                        .addResponses(WALLET_NOT_FOUND, problem("The wallet does not exist."))
                        .addResponses(PURCHASE_NOT_FOUND, problem("The wallet does not exist, or it has no such purchase."))
                        .addResponses(IDEMPOTENCY_CONFLICT, problem(
                                "The idempotency key is still being processed, or it was already used for a different request."))
                        .addResponses(CHARGE_REJECTED, problem(
                                "The payments platform rejected the charge. Nothing was charged and nothing was added."))
                        .addResponses(INSUFFICIENT_FUNDS, problem("The wallet does not have enough funds. Nothing was spent."))
                        .addResponses(PAYMENTS_PLATFORM_FAILED, problem(
                                "The payments platform failed or timed out, so it is not known whether the card was "
                                        + "charged. Nothing was added to the wallet and the deposit failed."))
                        .addResponses(PAYMENTS_PLATFORM_UNAVAILABLE, problem(
                                "The payments platform could not be reached, or did not take the request. Nothing "
                                        + "was charged and the deposit failed. It can be tried again later with a new key."))
                        .addResponses(DEPOSIT_NOT_CREDITED, problem(
                                "The card was charged but the wallet could not be credited. The deposit failed and "
                                        + "the charge is refunded, or recorded to be refunded.")));
    }

    private static ApiResponse problem(String description) {
        Schema<?> schema = new ObjectSchema()
                .description("RFC 7807 problem document")
                .addProperty("title", new StringSchema().description("Name of the HTTP status"))
                .addProperty("status", new IntegerSchema().description("HTTP status"))
                .addProperty("detail", new StringSchema().description("What went wrong, for a person to read"))
                .addProperty("instance", new StringSchema().description("Path of the request"));
        return new ApiResponse()
                .description(description)
                .content(new Content().addMediaType("application/problem+json", new MediaType().schema(schema)));
    }
}
