package com.playtomic.tests.wallet.stripe;

import com.playtomic.tests.wallet.core.PaymentGatewayException;
import com.playtomic.tests.wallet.core.PaymentGatewayUnavailableException;
import com.playtomic.tests.wallet.core.PaymentRejectedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The adapter only translates: Stripe's answers and errors into the ones the wallet understands. */
@ExtendWith(MockitoExtension.class)
class StripePaymentGatewayTest {

    static final String CARD = "4242 4242 4242 4242";
    static final BigDecimal AMOUNT = new BigDecimal("25.00");

    @Mock StripeService stripe;
    StripePaymentGateway gateway;

    @BeforeEach
    void setUp() {
        gateway = new StripePaymentGateway(stripe, 1, Duration.ZERO);
    }

    @Test
    void returnsTheIdOfThePayment() {
        when(stripe.charge(CARD, AMOUNT)).thenReturn(new Payment("payment-1", AMOUNT));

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
        gateway.refund("payment-1", AMOUNT);

        verify(stripe).refund("payment-1", AMOUNT);
    }

    @Test
    void aRefundErrorHasAnUnknownOutcome() {
        doThrow(new StripeServiceException("timeout")).when(stripe).refund("payment-1", AMOUNT);

        assertThatThrownBy(() -> gateway.refund("payment-1", AMOUNT)).isInstanceOf(PaymentGatewayException.class);
    }

    @Test
    void anOpenCircuitRejectsChargesBeforeCallingStripe() {
        when(stripe.charge(CARD, AMOUNT)).thenThrow(new StripeServiceException("timeout"));
        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(() -> gateway.charge(CARD, AMOUNT)).isInstanceOf(PaymentGatewayException.class);
        }
        assertThatThrownBy(() -> gateway.charge(CARD, AMOUNT)).isInstanceOf(PaymentGatewayUnavailableException.class);
        verify(stripe, times(10)).charge(CARD, AMOUNT);
        gateway.refund("payment-1", AMOUNT);
        verify(stripe).refund("payment-1", AMOUNT);
    }

    @Test
    void zeroWaitRejectsImmediatelyAndReleasesCapacity() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(stripe.charge(CARD, AMOUNT)).thenAnswer(invocation -> {
            started.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return new Payment("payment-1", AMOUNT);
        });
        var charge = CompletableFuture.supplyAsync(() -> gateway.charge(CARD, AMOUNT));
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> gateway.charge(CARD, AMOUNT)).isInstanceOf(PaymentGatewayUnavailableException.class);
            assertThatThrownBy(() -> gateway.refund("other", AMOUNT)).isInstanceOf(PaymentGatewayException.class);
        } finally {
            release.countDown();
        }
        assertThat(charge.get(5, TimeUnit.SECONDS)).isEqualTo("payment-1");
        gateway.refund("other", AMOUNT);
        verify(stripe).refund("other", AMOUNT);
    }
}
