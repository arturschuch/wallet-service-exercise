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
        return !response.getStatusCode().is2xxSuccessful();
    }

    @Override
    public void handleError(ClientHttpResponse response) throws IOException {
        if (response.getStatusCode().isSameCodeAs(HttpStatus.UNPROCESSABLE_ENTITY)) {
            throw new StripeAmountTooSmallException();
        }
        int status = response.getStatusCode().value();
        switch (status) {
            case 400, 401, 403, 404, 429 -> throw new StripeRequestRejectedException(status);
            default -> throw new StripeServiceException("Stripe responded with status " + status);
        }
    }
}
