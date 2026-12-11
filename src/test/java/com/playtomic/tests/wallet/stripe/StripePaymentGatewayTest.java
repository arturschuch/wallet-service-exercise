package com.playtomic.tests.wallet.stripe;

import com.playtomic.tests.wallet.core.PaymentGatewayException;
import com.playtomic.tests.wallet.core.PaymentGatewayUnavailableException;
import com.playtomic.tests.wallet.core.PaymentRejectedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The adapter only translates: Stripe's answers and errors into the ones the wallet understands. */
@ExtendWith(MockitoExtension.class)
class StripePaymentGatewayTest {

    static final String CARD = "4242 4242 4242 4242";
    static final BigDecimal AMOUNT = new BigDecimal("25.00");

    @Mock StripeService stripe;
    @InjectMocks StripePaymentGateway gateway;

    @Test
    void returnsTheIdOfThePayment() {
        when(stripe.charge(CARD, AMOUNT)).thenReturn(new Payment("payment-1"));

        assertThat(gateway.charge(CARD, AMOUNT)).isEqualTo("payment-1");
    }

    @Test
    void anAmountThatIsTooSmallIsARejectedPayment() {
        when(stripe.charge(CARD, AMOUNT)).thenThrow(new StripeAmountTooSmallException());

        assertThatThrownBy(() -> gateway.charge(CARD, AMOUNT))
                .isInstanceOfSatisfying(PaymentRejectedException.class,
                        e -> assertThat(e.getReason()).isEqualTo(StripePaymentGateway.AMOUNT_TOO_SMALL));
    }

    @Test
    void aRequestThatStripeRefusedMeansStripeIsNotAvailable() {
        StripeRequestRejectedException unauthorized = new StripeRequestRejectedException(401);
        when(stripe.charge(CARD, AMOUNT)).thenThrow(unauthorized);

        // Not a rejected payment: it says nothing about the card or the amount. The status stays in the cause.
        assertThatThrownBy(() -> gateway.charge(CARD, AMOUNT))
                .isInstanceOf(PaymentGatewayUnavailableException.class)
                .hasMessageContaining("401")
                .hasCause(unauthorized);
    }

    @Test
    void anUnreachableStripeMeansNothingWasCharged() {
        StripeUnreachableException refused = new StripeUnreachableException("connection refused", null);
        when(stripe.charge(CARD, AMOUNT)).thenThrow(refused);

        assertThatThrownBy(() -> gateway.charge(CARD, AMOUNT))
                .isInstanceOf(PaymentGatewayUnavailableException.class)
                .hasCause(refused);
    }

    @Test
    void anyOtherChargeErrorHasAnUnknownOutcome() {
        StripeServiceException timeout = new StripeServiceException("timeout");
        when(stripe.charge(CARD, AMOUNT)).thenThrow(timeout);

        assertThatThrownBy(() -> gateway.charge(CARD, AMOUNT))
                .isInstanceOf(PaymentGatewayException.class)
                .hasCause(timeout);
    }

    @Test
    void refundsThePayment() {
        gateway.refund("payment-1");

        verify(stripe).refund("payment-1");
    }

    @Test
    void aRefundErrorHasAnUnknownOutcome() {
        doThrow(new StripeServiceException("timeout")).when(stripe).refund("payment-1");

        assertThatThrownBy(() -> gateway.refund("payment-1")).isInstanceOf(PaymentGatewayException.class);
    }
}
