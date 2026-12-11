package com.playtomic.tests.wallet.stripe;

import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpResponse;

import java.io.IOException;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResponseErrorHandler;

@Component
class StripeRestTemplateResponseErrorHandler implements ResponseErrorHandler {

    @Override
    public boolean hasError(ClientHttpResponse response) throws IOException {
        return response.getStatusCode().is5xxServerError() || response.getStatusCode().is4xxClientError();
    }

    @Override
    public void handleError(ClientHttpResponse response) throws IOException {
        if (response.getStatusCode().isSameCodeAs(HttpStatus.UNPROCESSABLE_ENTITY)) {
            throw new StripeAmountTooSmallException();
        }
        // Without the rest, any other error fell through and was read as a successful response.
        if (response.getStatusCode().is4xxClientError()) {
            // Stripe understood the request and said no: it is certain that it did not carry it out.
            throw new StripeRequestRejectedException(response.getStatusCode().value());
        }
        // A 5xx says nothing about how far the request got.
        throw new StripeServiceException("Stripe responded with status " + response.getStatusCode().value());
    }
}
