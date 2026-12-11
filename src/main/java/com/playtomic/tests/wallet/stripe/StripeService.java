package com.playtomic.tests.wallet.stripe;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.NonNull;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;

/**
 * Handles the communication with Stripe.
 *
 * A real implementation would call to String using their API/SDK.
 * This dummy implementation throws an error when trying to charge less than 10€.
 */
@Service
class StripeService {

    @NonNull
    private URI chargesUri;

    /** Kept as a template because it carries the {payment_id} placeholder, which is not a valid URI. */
    @NonNull
    private String refundsUriTemplate;

    @NonNull
    private RestTemplate restTemplate;

    public StripeService(@Value("${stripe.simulator.charges-uri}") @NonNull URI chargesUri,
                         @Value("${stripe.simulator.refunds-uri}") @NonNull String refundsUriTemplate,
                         @Value("${stripe.simulator.connect-timeout}") @NonNull Duration connectTimeout,
                         @Value("${stripe.simulator.read-timeout}") @NonNull Duration readTimeout,
                         @NonNull RestTemplateBuilder restTemplateBuilder) {
        this.chargesUri = chargesUri;
        this.refundsUriTemplate = refundsUriTemplate;
        this.restTemplate =
                restTemplateBuilder
                .errorHandler(new StripeRestTemplateResponseErrorHandler())
                .setConnectTimeout(connectTimeout)
                .setReadTimeout(readTimeout)
                .build();
    }

    /**
     * Charges money in the credit card.
     *
     * Ignore the fact that no CVC or expiration date are provided.
     *
     * @param creditCardNumber The number of the credit card
     * @param amount The amount that will be charged.
     *
     * @throws StripeAmountTooSmallException when Stripe rejected the charge: nothing was charged.
     * @throws StripeRequestRejectedException when Stripe refused the request with another 4xx: nothing was charged.
     * @throws StripeUnreachableException when the request never got to Stripe: nothing was charged.
     * @throws StripeServiceException for anything else (timeout, 5xx, unreadable response):
     *         the caller cannot know whether the card was charged.
     */
    public Payment charge(@NonNull String creditCardNumber, @NonNull BigDecimal amount) throws StripeServiceException {
        ChargeRequest body = new ChargeRequest(creditCardNumber, amount);
        try {
            Payment payment = restTemplate.postForObject(chargesUri, body, Payment.class);
            // Without a payment id the charge can be neither proved nor refunded, so it is not a confirmed charge.
            if (payment == null || payment.getId() == null || payment.getId().isBlank()) {
                throw new StripeServiceException("Stripe answered a charge without a payment id");
            }
            return payment;
        } catch (RestClientException e) {
            if (neverConnected(e)) {
                throw new StripeUnreachableException("Stripe could not be reached", e);
            }
            throw new StripeServiceException("The charge request to Stripe failed", e);
        }
    }

    /**
     * True only when it is certain that no request was sent: the connection was refused or the host
     * does not resolve. A timeout is not in this list on purpose: it can happen after the request left.
     */
    private static boolean neverConnected(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectException
                    || cause instanceof NoRouteToHostException
                    || cause instanceof UnknownHostException) {
                return true;
            }
        }
        return false;
    }

    /**
     * Refunds the specified payment.
     */
    public void refund(@NonNull String paymentId) throws StripeServiceException {
        try {
            // Object.class because we don't read the body here.
            restTemplate.postForEntity(refundsUriTemplate, null, Object.class, paymentId);
        } catch (RestClientException e) {
            throw new StripeServiceException("The refund request to Stripe failed", e);
        }
    }

    @AllArgsConstructor
    private static class ChargeRequest {

        @NonNull
        @JsonProperty("credit_card")
        String creditCardNumber;

        @NonNull
        @JsonProperty("amount")
        BigDecimal amount;
    }
}
