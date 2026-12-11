package com.playtomic.tests.wallet.stripe;

import com.playtomic.tests.wallet.core.PaymentGateway;
import com.playtomic.tests.wallet.core.PaymentGatewayException;
import com.playtomic.tests.wallet.core.PaymentGatewayUnavailableException;
import com.playtomic.tests.wallet.core.PaymentRejectedException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/** Stripe as the wallet's payments platform: delegates to {@link StripeService} and translates its errors. */
@Component
@RequiredArgsConstructor
class StripePaymentGateway implements PaymentGateway {

    static final String AMOUNT_TOO_SMALL = "amount_too_small";

    private final StripeService stripe;

    @Override
    public String charge(String creditCardNumber, BigDecimal amount) {
        try {
            return stripe.charge(creditCardNumber, amount).getId();
        } catch (StripeAmountTooSmallException e) {
            throw new PaymentRejectedException(AMOUNT_TOO_SMALL, "the amount is too small");
        } catch (StripeRequestRejectedException e) {
            // A 401 or a 429 is about us, not about this card: the wallet can not use Stripe right now.
            throw new PaymentGatewayUnavailableException(e.getMessage(), e);
        } catch (StripeUnreachableException e) {
            throw new PaymentGatewayUnavailableException("Stripe could not be reached", e);
        } catch (StripeServiceException e) {
            throw new PaymentGatewayException("Stripe did not confirm the charge", e);
        }
    }

    @Override
    public void refund(String paymentId) {
        try {
            stripe.refund(paymentId);
        } catch (StripeServiceException e) {
            throw new PaymentGatewayException("Stripe did not confirm the refund", e);
        }
    }
}
