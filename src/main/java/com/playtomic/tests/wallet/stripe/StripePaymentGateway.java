package com.playtomic.tests.wallet.stripe;

import com.playtomic.tests.wallet.core.PaymentGateway;
import com.playtomic.tests.wallet.core.PaymentGatewayException;
import com.playtomic.tests.wallet.core.PaymentGatewayUnavailableException;
import com.playtomic.tests.wallet.core.PaymentRejectedException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Stripe as the wallet's payments platform: delegates to {@link StripeService} and translates its errors. */
@Component
class StripePaymentGateway implements PaymentGateway {

    static final String AMOUNT_TOO_SMALL = "amount_too_small";

    private final StripeService stripe;
    private final Semaphore slots;
    private final long slotWaitNanos;
    private final CircuitBreaker charges = CircuitBreaker.of("stripe-charges", CircuitBreakerConfig.custom()
            .slidingWindowSize(20)
            .minimumNumberOfCalls(10)
            .failureRateThreshold(50)
            .waitDurationInOpenState(Duration.ofSeconds(30))
            .permittedNumberOfCallsInHalfOpenState(2)
            .ignoreExceptions(StripeAmountTooSmallException.class)
            .build());

    StripePaymentGateway(StripeService stripe,
                         @Value("${stripe.simulator.max-concurrent-calls}") int limit,
                         @Value("${stripe.simulator.slot-wait-timeout}") Duration slotWait) {
        if (limit < 1) {
            throw new IllegalArgumentException("Stripe concurrency must be positive");
        }
        if (slotWait.isNegative()) {
            throw new IllegalArgumentException("Stripe slot wait cannot be negative");
        }
        this.stripe = stripe;
        this.slots = new Semaphore(limit, true);
        this.slotWaitNanos = slotWait.toNanos();
    }

    // Wait outside the database transaction. A short burst can drain without overwhelming Stripe.
    private boolean acquireSlot() {
        try {
            return slots.tryAcquire(slotWaitNanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public String charge(String creditCardNumber, BigDecimal amount) {
        if (!acquireSlot()) {
            throw new PaymentGatewayUnavailableException("Stripe concurrency limit reached", null);
        }
        try {
            return charges.executeSupplier(() -> stripe.charge(creditCardNumber, amount)).id();
        } catch (CallNotPermittedException e) {
            throw new PaymentGatewayUnavailableException("Stripe circuit is open", e);
        } catch (StripeService.UnconfirmedPayment e) {
            throw new PaymentGatewayException(e.getMessage(), e, e.paymentId);
        } catch (StripeAmountTooSmallException e) {
            throw new PaymentRejectedException(AMOUNT_TOO_SMALL, "the amount is too small");
        } catch (StripeRequestRejectedException e) {
            // A 401 or a 429 is about us, not about this card: the wallet can not use Stripe right now.
            throw new PaymentGatewayUnavailableException(e.getMessage(), e);
        } catch (StripeUnreachableException e) {
            throw new PaymentGatewayUnavailableException("Stripe could not be reached", e);
        } catch (StripeServiceException e) {
            throw new PaymentGatewayException("Stripe did not confirm the charge", e);
        } finally {
            slots.release();
        }
    }

    @Override
    public void refund(String paymentId, BigDecimal amount) {
        // Refunds share the concurrency budget but remain possible while the charge circuit is open.
        if (!acquireSlot()) {
            throw new PaymentGatewayException("Stripe concurrency limit reached", null);
        }
        try {
            stripe.refund(paymentId, amount);
        } catch (StripeServiceException e) {
            throw new PaymentGatewayException("Stripe did not confirm the refund", e);
        } finally {
            slots.release();
        }
    }
}
