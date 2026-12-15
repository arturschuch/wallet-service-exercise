package com.playtomic.tests.wallet.stripe;

import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.boot.web.client.RestTemplateBuilder;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

/**
 * The service is tested against a real HTTP server (WireMock) standing in for Stripe,
 * so the request it sends, the response it reads and its error handling are all exercised.
 */
public class StripeServiceTest {

    @RegisterExtension
    static WireMockExtension stripe = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    StripeService s;

    @BeforeEach
    void setUp() {
        s = stripeService(stripe.baseUrl(), Duration.ofSeconds(10));
    }

    private static StripeService stripeService(String baseUrl, Duration readTimeout) {
        return new StripeService(
                URI.create(baseUrl + "/charges"),
                baseUrl + "/payments/{payment_id}/refunds",
                Duration.ofSeconds(2),
                readTimeout,
                new RestTemplateBuilder());
    }

    @Test
    public void test_exception() {
        stripe.stubFor(post("/charges").willReturn(aResponse().withStatus(422)));

        Assertions.assertThrows(StripeAmountTooSmallException.class, () -> {
            s.charge("4242 4242 4242 4242", new BigDecimal(5));
        });
    }

    @Test
    public void test_ok() throws StripeServiceException {
        stripe.stubFor(post("/charges").willReturn(okJson("{\"id\": \"payment-1\", \"amount\": 15}")));

        Payment payment = s.charge("4242 4242 4242 4242", new BigDecimal(15));

        Assertions.assertEquals("payment-1", payment.id());
        stripe.verify(postRequestedFor(urlEqualTo("/charges"))
                .withRequestBody(equalToJson("{\"credit_card\": \"4242 4242 4242 4242\", \"amount\": 15}")));
    }

    @Test
    public void test_a_response_without_a_payment_id_is_not_read_as_a_payment() {
        for (String body : new String[] {"{\"id\": null}", "{\"id\": \"\"}", "{\"id\": \"  \"}", "{}"}) {
            stripe.stubFor(post("/charges").willReturn(okJson(body)));

            // The platform said OK, so the card may have been charged: unknown outcome, not a rejection.
            StripeServiceException e = Assertions.assertThrows(StripeServiceException.class, () -> {
                s.charge("4242 4242 4242 4242", new BigDecimal(15));
            }, body);
            Assertions.assertFalse(e instanceof StripeAmountTooSmallException, body);
            Assertions.assertFalse(e instanceof StripeUnreachableException, body);
        }
    }

    @Test
    public void test_server_error_is_not_read_as_a_payment() {
        stripe.stubFor(post("/charges").willReturn(aResponse().withStatus(500)));

        StripeServiceException e = Assertions.assertThrows(StripeServiceException.class, () -> {
            s.charge("4242 4242 4242 4242", new BigDecimal(15));
        });
        Assertions.assertFalse(e instanceof StripeAmountTooSmallException);
        Assertions.assertFalse(e instanceof StripeRequestRejectedException);
        Assertions.assertFalse(e instanceof StripeUnreachableException);
    }

    @Test
    public void test_explicit_request_rejections() {
        for (int status : new int[] {400, 401, 404, 429}) {
            stripe.stubFor(post("/charges").willReturn(aResponse().withStatus(status)));

            // Stripe answered that it did not do it: nothing was charged, so this is not an unknown outcome.
            Assertions.assertThrows(StripeRequestRejectedException.class, () -> {
                s.charge("4242 4242 4242 4242", new BigDecimal(15));
            }, "status " + status);
        }
    }

    @Test
    public void test_a_charge_that_times_out_has_an_unknown_outcome() {
        stripe.stubFor(post("/charges").willReturn(okJson("{\"id\": \"payment-1\"}").withFixedDelay(2000)));
        StripeService impatient = stripeService(stripe.baseUrl(), Duration.ofMillis(200));

        // The request was sent and Stripe may well have charged: neither a rejection nor "nothing was charged".
        StripeServiceException e = Assertions.assertThrows(StripeServiceException.class, () -> {
            impatient.charge("4242 4242 4242 4242", new BigDecimal(15));
        });
        Assertions.assertFalse(e instanceof StripeRequestRejectedException);
        Assertions.assertFalse(e instanceof StripeAmountTooSmallException);
        Assertions.assertFalse(e instanceof StripeUnreachableException);
    }

    @Test
    public void test_connection_lost_after_sending_is_not_unreachable() {
        stripe.stubFor(post("/charges").willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

        // The request was sent, so the charge may have happened: this must not look like "nothing was charged".
        StripeServiceException e = Assertions.assertThrows(StripeServiceException.class, () -> {
            s.charge("4242 4242 4242 4242", new BigDecimal(15));
        });
        Assertions.assertFalse(e instanceof StripeUnreachableException);
    }

    @Test
    public void test_unreachable() {
        StripeService unreachable = stripeService("http://localhost:1", Duration.ofSeconds(10));

        // Nothing listens there, so the request never leaves: it is certain that nothing was charged.
        Assertions.assertThrows(StripeUnreachableException.class, () -> {
            unreachable.charge("4242 4242 4242 4242", new BigDecimal(15));
        });
    }

    @Test
    public void test_refund_calls_the_refunds_endpoint_of_the_payment() {
        stripe.stubFor(post("/payments/payment-1/refunds").willReturn(okJson("{\"id\": \"refund-1\", \"payment_id\": \"payment-1\", \"amount\": 15}")));

        s.refund("payment-1", new BigDecimal("15.00"));

        stripe.verify(postRequestedFor(urlEqualTo("/payments/payment-1/refunds")));
    }

    @Test
    void requiresTheConfirmedAmountAndFinalHttpStatus() {
        for (String body : new String[] {"{\"id\":\"p\"}", "{\"id\":\"p\",\"amount\":10}"}) {
            stripe.stubFor(post("/charges").willReturn(okJson(body)));
            var error = Assertions.assertThrows(StripeService.UnconfirmedPayment.class,
                    () -> s.charge("4242424242424242", new BigDecimal("15")));
            Assertions.assertEquals("p", error.paymentId);
        }
        stripe.stubFor(post("/charges").willReturn(okJson("{\"id\":\"p\",\"amount\":15}").withStatus(202)));
        Assertions.assertThrows(StripeService.UnconfirmedPayment.class,
                () -> s.charge("4242424242424242", new BigDecimal("15")));
    }

    @Test
    void anIncompleteOrMismatchedRefundIsUnconfirmed() {
        for (String body : new String[] {"{}", "{\"id\":\"\",\"payment_id\":\"p\",\"amount\":15}",
                "{\"id\":\"r\",\"payment_id\":\"other\",\"amount\":15}",
                "{\"id\":\"r\",\"payment_id\":\"p\",\"amount\":10}"}) {
            stripe.stubFor(post("/payments/p/refunds").willReturn(okJson(body)));
            Assertions.assertThrows(StripeServiceException.class, () -> s.refund("p", new BigDecimal("15")), body);
        }
        stripe.stubFor(post("/payments/p/refunds").willReturn(aResponse().withStatus(202)));
        Assertions.assertThrows(StripeServiceException.class, () -> s.refund("p", new BigDecimal("15")));
    }
}
