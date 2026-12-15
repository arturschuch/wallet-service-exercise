package com.playtomic.tests.wallet;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.ResourceAccessException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.net.SocketTimeoutException;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * Everything a wallet goes through, tested end to end, as close to production as a test gets:
 *
 * - two instances of the application, as there would be for high availability;
 * - one real PostgreSQL shared by both, started with Docker by Testcontainers;
 * - WireMock standing in for the payments platform.
 *
 * Requests alternate between the two instances. Failure tests also use PostgreSQL to pause or
 * reject a write at a specific point after Stripe receives the charge.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles(profiles = "test")
@Testcontainers
@DirtiesContext
public class WalletApplicationIT {

    static final String RECEIPT = """
            {"id":"{{randomValue type='UUID'}}","amount":{{jsonPath request.body '$.amount'}} }
            """;
    static final String CARD = "4242 4242 4242 4242";

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @RegisterExtension
    static WireMockExtension stripe = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    /**
     * Here a pending deposit is given up after 5 seconds instead of 2 minutes, so one scenario can
     * outlast it. No other scenario has a request that takes anywhere near that long.
     */
    static final String PENDING_TIMEOUT = "PT5S";
    static final String ABANDONED_CHECK_INTERVAL = "PT1S";

    @DynamicPropertySource
    static void stripeProperties(DynamicPropertyRegistry registry) {
        registry.add("stripe.simulator.charges-uri", () -> stripe.baseUrl() + "/charges");
        registry.add("stripe.simulator.refunds-uri", () -> stripe.baseUrl() + "/payments/{payment_id}/refunds");
        registry.add("wallet.deposit.pending-timeout", () -> PENDING_TIMEOUT);
        registry.add("wallet.deposit.abandoned-check-interval", () -> ABANDONED_CHECK_INTERVAL);
    }

    /** The second instance. The first one is the application that {@code @SpringBootTest} starts. */
    static ConfigurableApplicationContext secondInstance;

    @BeforeAll
    static void startTheSecondInstance() {
        secondInstance = startInstance();
    }

    private static ConfigurableApplicationContext startInstance(String... settings) {
        List<String> arguments = new ArrayList<>(List.of(
                "--server.port=0",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--stripe.simulator.charges-uri=" + stripe.baseUrl() + "/charges",
                "--stripe.simulator.refunds-uri=" + stripe.baseUrl() + "/payments/{payment_id}/refunds",
                "--wallet.deposit.pending-timeout=" + PENDING_TIMEOUT,
                "--wallet.deposit.abandoned-check-interval=" + ABANDONED_CHECK_INTERVAL));
        arguments.addAll(List.of(settings));
        return new SpringApplicationBuilder(WalletApplication.class).profiles("test").run(arguments.toArray(String[]::new));
    }

    @AfterAll
    static void stopTheSecondInstance() {
        secondInstance.close();
    }

    @Autowired
    JdbcTemplate database;

    @LocalServerPort
    int firstInstancePort;

    List<TestRestTemplate> instances;

    final AtomicInteger requests = new AtomicInteger();

    @BeforeEach
    void connectToBothInstances() {
        int secondInstancePort = secondInstance.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
        instances = List.of(clientOf(firstInstancePort), clientOf(secondInstancePort));
    }

    private static TestRestTemplate clientOf(int port) {
        return new TestRestTemplate(new RestTemplateBuilder().rootUri("http://localhost:" + port));
    }

    /** The client of the next request: one instance, then the other. */
    private TestRestTemplate rest() {
        return instances.get(requests.getAndIncrement() % instances.size());
    }

    /** Unless a scenario says otherwise, the payments platform behaves like the simulator of the exercise. */
    @BeforeEach
    void thePaymentsPlatformBehavesLikeTheSimulator() {
        // Low priority, so the stub of a scenario wins over these.
        stripe.stubFor(post("/charges").atPriority(10).willReturn(
                okJson(RECEIPT).withTransformers("response-template")));
        stripe.stubFor(post("/charges").atPriority(9)
                .withRequestBody(matchingJsonPath("$[?(@.amount < 10)]"))
                .willReturn(aResponse().withStatus(422)));
    }

    // ---------------------------------------------------------------- two instances, one database

    @Test
    void whatOneInstanceWritesTheOtherSees() {
        TestRestTemplate first = instances.get(0);
        TestRestTemplate second = instances.get(1);

        String walletId = first.postForEntity("/wallets", null, JsonNode.class).getBody().get("id").asText();
        ResponseEntity<JsonNode> deposit = second.postForEntity("/wallets/" + walletId + "/deposits",
                json(Map.of("credit_card", CARD, "amount", new BigDecimal("40.00")), "key-1"), JsonNode.class);

        assertThat(deposit.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(first.getForObject("/wallets/" + walletId, JsonNode.class).get("balance").decimalValue())
                .isEqualByComparingTo("40.00");
        // The same key on the other instance is still the same deposit.
        ResponseEntity<JsonNode> repeated = first.postForEntity("/wallets/" + walletId + "/deposits",
                json(Map.of("credit_card", CARD, "amount", new BigDecimal("40.00")), "key-1"), JsonNode.class);
        assertThat(idOf(repeated)).isEqualTo(idOf(deposit));
        stripe.verify(1, postRequestedFor(urlEqualTo("/charges")));
    }

    // ---------------------------------------------------------------- the whole story

    @Test
    void theLifeOfAWallet() {
        ResponseEntity<JsonNode> created = rest().postForEntity("/wallets", null, JsonNode.class);
        String walletId = created.getBody().get("id").asText();
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getHeaders().getLocation()).hasPath("/wallets/" + walletId);
        assertThat(created.getBody().get("currency").asText()).isEqualTo("EUR");
        assertThat(balanceOf(walletId)).isEqualByComparingTo("0.00");

        // Money comes in with a deposit. One that the card refuses adds nothing.
        assertThat(deposit(walletId, "deposit-1", "100.00").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(deposit(walletId, "deposit-2", "5.00").getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(balanceOf(walletId)).isEqualByComparingTo("100.00");

        // It is spent on purchases, as long as there is enough.
        String booking = idOf(purchase(walletId, "purchase-1", "30.00", "booking"));
        String rental = idOf(purchase(walletId, "purchase-2", "45.00", "racket rental"));
        assertThat(balanceOf(walletId)).isEqualByComparingTo("25.00");
        assertThat(purchase(walletId, "purchase-3", "40.00", "lesson").getStatusCode())
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(balanceOf(walletId)).isEqualByComparingTo("25.00");

        // Returning a purchase gives its money back, and it can be spent again, down to the last cent.
        assertThat(refund(walletId, booking).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(balanceOf(walletId)).isEqualByComparingTo("55.00");
        assertThat(purchase(walletId, "purchase-4", "55.00", "tournament").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(balanceOf(walletId)).isEqualByComparingTo("0.00");
        assertThat(refund(walletId, rental).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(balanceOf(walletId)).isEqualByComparingTo("45.00");

        // The history tells all of it, newest first. The purchase without funds never happened.
        assertThat(history(walletId, "").get("items"))
                .extracting(item -> item.get("type").asText() + " " + amountOf(item) + " " + item.get("status").asText())
                .containsExactly(
                        "REFUND 45.00 COMPLETED",
                        "PURCHASE 55.00 COMPLETED",
                        "REFUND 30.00 COMPLETED",
                        "PURCHASE 45.00 COMPLETED",
                        "PURCHASE 30.00 COMPLETED",
                        "DEPOSIT 5.00 FAILED",
                        "DEPOSIT 100.00 COMPLETED");
        assertTheBalanceMatchesTheLedger(walletId);
        stripe.verify(2, postRequestedFor(urlEqualTo("/charges")));
    }

    // ---------------------------------------------------------------- deposits

    @Test
    void aDepositChargesTheCardAndCreditsTheWallet() {
        String walletId = createWallet();

        ResponseEntity<JsonNode> deposit = deposit(walletId, "key-1", "25.50");

        assertThat(deposit.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(deposit.getBody().get("type").asText()).isEqualTo("DEPOSIT");
        assertThat(deposit.getBody().get("status").asText()).isEqualTo("COMPLETED");
        assertThat(balanceOf(walletId)).isEqualByComparingTo("25.50");
        stripe.verify(postRequestedFor(urlEqualTo("/charges"))
                .withRequestBody(equalToJson("{\"credit_card\": \"" + CARD + "\", \"amount\": 25.50}")));
    }

    @Test
    void aRepeatedDepositIsAnsweredWithoutChargingAgain() {
        String walletId = createWallet();

        ResponseEntity<JsonNode> first = deposit(walletId, "key-1", "25.50");
        ResponseEntity<JsonNode> second = deposit(walletId, "key-1", "25.50");

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(idOf(second)).isEqualTo(idOf(first));
        assertThat(balanceOf(walletId)).isEqualByComparingTo("25.50");
        stripe.verify(1, postRequestedFor(urlEqualTo("/charges")));
    }

    @Test
    void aDepositKeyCanNotBeReusedForSomethingElse() {
        String walletId = createWallet();
        deposit(walletId, "key-1", "25.50");

        assertThat(deposit(walletId, "key-1", "99.00").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(purchase(walletId, "key-1", "25.50", "booking").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        assertThat(balanceOf(walletId)).isEqualByComparingTo("25.50");
        stripe.verify(1, postRequestedFor(urlEqualTo("/charges")));
    }

    @Test
    void theSameKeyCanBeUsedOnAnotherWallet() {
        String one = createWallet();
        String other = createWallet();

        assertThat(deposit(one, "key-1", "20.00").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(deposit(other, "key-1", "30.00").getStatusCode()).isEqualTo(HttpStatus.CREATED);

        assertThat(balanceOf(one)).isEqualByComparingTo("20.00");
        assertThat(balanceOf(other)).isEqualByComparingTo("30.00");
    }

    @Test
    void aRejectedChargeDoesNotCreditTheWallet() {
        String walletId = createWallet();

        assertThat(deposit(walletId, "key-1", "5.00").getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        // The same key replays the failure instead of trying the card again.
        assertThat(deposit(walletId, "key-1", "5.00").getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(balanceOf(walletId)).isEqualByComparingTo("0.00");
        stripe.verify(1, postRequestedFor(urlEqualTo("/charges")));
    }

    @Test
    void aRequestThatThePaymentsPlatformDoesNotTakeFailsTheDeposit() {
        stripe.stubFor(post("/charges").willReturn(aResponse().withStatus(401)));
        String walletId = createWallet();

        // Nothing was charged, and it is not the client's fault: the platform is not available to us.
        ResponseEntity<JsonNode> refused = deposit(walletId, "key-1", "25.00");
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        ResponseEntity<JsonNode> replayed = deposit(walletId, "key-1", "25.00");
        assertThat(replayed.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(replayed.getBody()).isEqualTo(refused.getBody());

        assertThat(balanceOf(walletId)).isEqualByComparingTo("0.00");
        assertThat(history(walletId, "").get("items").get(0).get("status").asText()).isEqualTo("FAILED");
        stripe.verify(1, postRequestedFor(urlEqualTo("/charges")));
    }

    @Test
    void anUnconfirmedChargeReplaysAcrossInstancesAndAllowsANewDepositOfTheSameAmount() {
        stripe.stubFor(post("/charges").willReturn(aResponse().withStatus(500)));
        String walletId = createWallet();

        // The card may have been charged. Only the original key can replay the outcome.
        ResponseEntity<JsonNode> unconfirmed = deposit(walletId, "key-1", "25.00");
        assertThat(unconfirmed.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        ResponseEntity<JsonNode> replayed = deposit(walletId, "key-1", "25.00");
        assertThat(replayed.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(replayed.getBody()).isEqualTo(unconfirmed.getBody());

        assertThat(balanceOf(walletId)).isEqualByComparingTo("0.00");
        assertThat(history(walletId, "").get("items").get(0).get("status").asText()).isEqualTo("RECONCILIATION");
        stripe.verify(1, postRequestedFor(urlEqualTo("/charges")));

        stripe.stubFor(post("/charges").willReturn(okJson(RECEIPT).withTransformers("response-template")));
        assertThat(deposit(walletId, "new-key", "25.00").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(deposit(walletId, "key-1", "25.00").getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(balanceOf(walletId)).isEqualByComparingTo("25.00");
        assertThat(history(walletId, "").get("items")).extracting(item -> item.get("status").asText())
                .containsExactlyInAnyOrder("RECONCILIATION", "COMPLETED");
        stripe.verify(2, postRequestedFor(urlEqualTo("/charges")));
    }

    @Test
    void aDifferentAmountIsHeldForReviewAndItsPaymentIdCannotBeReused() {
        stripe.stubFor(post("/charges").willReturn(okJson("{\"id\":\"mismatch\",\"amount\":10}")));
        String wallet = createWallet();
        assertThat(deposit(wallet, "first", "25.00").getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(deposit(wallet, "first", "25.00").getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(history(wallet, "").at("/items/0/status").asText()).isEqualTo("RECONCILIATION");
        assertThat(deposit(wallet, "other", "10.00").getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(balanceOf(wallet)).isEqualByComparingTo("0.00");
        stripe.verify(2, postRequestedFor(urlEqualTo("/charges")));
        stripe.verify(0, postRequestedFor(urlEqualTo("/payments/mismatch/refunds")));
    }

    @Test
    void twoWalletsCannotBothCreditOrRefundOnePayment() throws Exception {
        stripe.stubFor(post("/charges").willReturn(okJson("{\"id\":\"shared\",\"amount\":25}")));
        List<String> wallets = List.of(createWallet(), createWallet());
        var results = inParallel(2, i -> deposit(wallets.get(i), "key", "25.00").getStatusCode());
        assertThat(results).containsExactlyInAnyOrder(HttpStatus.CREATED, HttpStatus.BAD_GATEWAY);
        assertThat(balanceOf(wallets.get(0)).add(balanceOf(wallets.get(1)))).isEqualByComparingTo("25.00");
        String losingWallet = wallets.get(results.indexOf(HttpStatus.BAD_GATEWAY));
        assertThat(history(losingWallet, "").at("/items/0/status").asText()).isEqualTo("RECONCILIATION");
        stripe.verify(0, postRequestedFor(urlEqualTo("/payments/shared/refunds")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aLateChargeNeedsAConfirmedRefund(boolean confirmed) {
        String paymentId = UUID.randomUUID().toString();
        String path = "/payments/" + paymentId + "/refunds";
        stripe.stubFor(post("/charges").willReturn(
                okJson("{\"id\":\"" + paymentId + "\",\"amount\":25}").withFixedDelay(8_000)));
        stripe.stubFor(post(path).willReturn(confirmed
                ? okJson("{\"id\":\"refund-1\",\"payment_id\":\"" + paymentId + "\",\"amount\":25}")
                : aResponse().withStatus(202)));
        String walletId = createWallet();

        // The scheduler flagged the deposit while the charge was in flight.
        ResponseEntity<JsonNode> late = deposit(walletId, "key-1", "25.00");
        assertThat(late.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(late.getBody().get("detail").asText()).contains("The card was charged but the wallet could not be credited");
        stripe.verify(1, postRequestedFor(urlEqualTo(path)));

        assertThat(balanceOf(walletId)).isEqualByComparingTo("0.00");
        assertThat(history(walletId, "").at("/items/0/status").asText())
                .isEqualTo(confirmed ? "REFUNDED" : "REFUND_PENDING");
        // And the key answers the same, without charging again.
        assertThat(deposit(walletId, "key-1", "25.00").getBody()).isEqualTo(late.getBody());
        stripe.verify(1, postRequestedFor(urlEqualTo("/charges")));
    }

    @Test
    void aChargeConfirmedWithoutAPaymentIdIsNotCredited() {
        stripe.stubFor(post("/charges").willReturn(okJson("{\"id\": null}")));
        String walletId = createWallet();

        // Nothing proves the charge and nothing could refund it, so it is an unknown outcome like a 5xx.
        assertThat(deposit(walletId, "key-1", "25.00").getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);

        assertThat(balanceOf(walletId)).isEqualByComparingTo("0.00");
        assertThat(history(walletId, "").get("items").get(0).get("status").asText()).isEqualTo("RECONCILIATION");
    }

    @Test
    void aBrokenConnectionToThePaymentsPlatformIsNotCredited() {
        stripe.stubFor(post("/charges").willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
        String walletId = createWallet();

        assertThat(deposit(walletId, "key-1", "25.00").getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);

        assertThat(balanceOf(walletId)).isEqualByComparingTo("0.00");
    }

    @Test
    void aClientTimeoutDuringCreditIsSafeToReplayOnTheOtherInstance() throws Exception {
        String walletId = createWallet();
        TestRestTemplate impatient = new TestRestTemplate(new RestTemplateBuilder()
                .rootUri("http://localhost:" + firstInstancePort)
                .setReadTimeout(Duration.ofSeconds(1)));
        var request = json(Map.of("credit_card", CARD, "amount", 25), "slow-credit");

        // This lock permits the foreign key check when opening the deposit, but blocks the balance update.
        try (Connection blocker = postgres.createConnection("")) {
            blocker.setAutoCommit(false);
            try (var lock = blocker.prepareStatement("select id from wallet where id = ? for no key update")) {
                lock.setObject(1, UUID.fromString(walletId));
                lock.execute();
                assertThatThrownBy(() -> impatient.postForEntity("/wallets/" + walletId + "/deposits", request, JsonNode.class))
                        .isInstanceOf(ResourceAccessException.class).hasRootCauseInstanceOf(SocketTimeoutException.class);
                stripe.verify(1, postRequestedFor(urlEqualTo("/charges")));
                assertThat(balanceOf(walletId)).isEqualByComparingTo("0.00");
                assertThat(history(walletId, "").at("/items/0/status").asText()).isEqualTo("PENDING");
            } finally {
                blocker.rollback();
            }
        }

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(balanceOf(walletId)).isEqualByComparingTo("25"));
        var replay = instances.get(1).postForEntity("/wallets/" + walletId + "/deposits", request, JsonNode.class);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(history(walletId, "").get("items")).hasSize(1);
        assertTheBalanceMatchesTheLedger(walletId);
        stripe.verify(1, postRequestedFor(urlEqualTo("/charges")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"confirmed", "connection-reset", "provider-error", "wrong-payment"})
    void aRolledBackCreditReservesOneRefundAndRetainsThePaymentId(String outcome) {
        String walletId = createWallet();
        String paymentId = UUID.randomUUID().toString();
        String path = "/payments/" + paymentId + "/refunds";
        stripe.stubFor(post("/charges").willReturn(okJson("{\"id\":\"" + paymentId + "\",\"amount\":25}")));
        stripe.stubFor(post(path).willReturn(switch (outcome) {
            case "confirmed" -> okJson("{\"id\":\"r\",\"payment_id\":\"" + paymentId + "\",\"amount\":25}");
            case "connection-reset" -> aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER);
            case "provider-error" -> aResponse().withStatus(500);
            case "wrong-payment" -> okJson("{\"id\":\"r\",\"payment_id\":\"another\",\"amount\":25}");
            default -> throw new IllegalArgumentException(outcome);
        }));

        // Roll back the actual transaction after it has updated the ledger, before it can commit the balance.
        database.execute("alter table wallet add constraint reject_credit check (id <> '"
                + UUID.fromString(walletId) + "' or balance = 0)");
        try {
            assertThat(deposit(walletId, "rollback", "25").getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        } finally {
            database.execute("alter table wallet drop constraint reject_credit");
        }

        assertThat(deposit(walletId, "rollback", "25").getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(database.queryForObject("select payment_id from wallet_transaction where wallet_id = ?",
                String.class, UUID.fromString(walletId))).isEqualTo(paymentId);
        boolean confirmed = outcome.equals("confirmed");
        assertThat(history(walletId, "").at("/items/0/status").asText())
                .isEqualTo(confirmed ? "REFUNDED" : "REFUND_PENDING");
        assertThat(balanceOf(walletId)).isEqualByComparingTo("0.00");
        stripe.verify(1, postRequestedFor(urlEqualTo("/charges")));
        stripe.stubFor(post("/charges").willReturn(okJson(RECEIPT).withTransformers("response-template")));
        assertThat(deposit(walletId, "new-key", "25").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(balanceOf(walletId)).isEqualByComparingTo("25");
        stripe.verify(2, postRequestedFor(urlEqualTo("/charges")));
        stripe.verify(1, postRequestedFor(urlEqualTo(path)));
    }

    @Test
    void settlementOutageLeavesARecoverableIntentAndNeverSendsAnUnrecordedRefund() {
        String walletId = createWallet();
        String paymentId = UUID.randomUUID().toString();
        stripe.stubFor(post("/charges").willReturn(okJson("{\"id\":\"" + paymentId + "\",\"amount\":25}")));

        // Simulate losing the ability to write both the credit and its compensation after the charge.
        database.execute("alter table wallet_transaction add constraint reject_settlement check (wallet_id <> '"
                + UUID.fromString(walletId) + "' or status = 'PENDING')");
        try {
            assertThat(deposit(walletId, "outage", "25").getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(history(walletId, "").at("/items/0/status").asText()).isEqualTo("PENDING");
            assertThat(deposit(walletId, "outage", "25").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        } finally {
            database.execute("alter table wallet_transaction drop constraint reject_settlement");
        }

        database.update("update wallet_transaction set created_at = now() - interval '1 minute' where wallet_id = ?",
                UUID.fromString(walletId));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(history(walletId, "").at("/items/0/status").asText()).isEqualTo("RECONCILIATION"));
        assertThat(deposit(walletId, "outage", "25").getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(balanceOf(walletId)).isEqualByComparingTo("0");
        stripe.verify(1, postRequestedFor(urlEqualTo("/charges")));
        stripe.verify(0, postRequestedFor(urlEqualTo("/payments/" + paymentId + "/refunds")));
    }

    @Test
    void aPurchaseAndDepositRacingForOneKeyCanOnlyMoveMoneyOnce() throws Exception {
        String walletId = createWallet();
        assertThat(deposit(walletId, "funding", "100").getStatusCode()).isEqualTo(HttpStatus.CREATED);

        var results = inParallel(2, i -> i == 0
                ? deposit(walletId, "shared", "25")
                : purchase(walletId, "shared", "25", "booking"));

        assertThat(results).extracting(ResponseEntity::getStatusCode)
                .containsExactlyInAnyOrder(HttpStatus.CREATED, HttpStatus.CONFLICT);
        boolean depositWon = results.get(0).getStatusCode() == HttpStatus.CREATED;
        assertThat(balanceOf(walletId)).isEqualByComparingTo(depositWon ? "125" : "75");
        assertThat(history(walletId, "").get("items")).hasSize(2);
        stripe.verify(depositWon ? 2 : 1, postRequestedFor(urlEqualTo("/charges")));
        assertTheBalanceMatchesTheLedger(walletId);
    }

    @Test
    void concurrentDepositsOfTheSameWalletAreAllCredited() throws Exception {
        stripe.stubFor(post("/charges").willReturn(okJson(RECEIPT).withTransformers("response-template").withFixedDelay(50)));
        String walletId = createWallet();
        int requests = 30;

        List<HttpStatusCode> statuses = inParallel(requests, i -> deposit(walletId, "key-" + i, "10.00").getStatusCode());

        assertThat(statuses).containsOnly(HttpStatus.CREATED);
        assertThat(balanceOf(walletId)).isEqualByComparingTo("300.00");
        stripe.verify(requests, postRequestedFor(urlEqualTo("/charges")));
    }

    @Test
    void concurrentDepositsWithTheSameKeyChargeTheCardOnce() throws Exception {
        stripe.stubFor(post("/charges").willReturn(okJson(RECEIPT).withTransformers("response-template").withFixedDelay(300)));
        String walletId = createWallet();

        List<HttpStatusCode> statuses = inParallel(10, i -> deposit(walletId, "same-key", "10.00").getStatusCode());

        // One request wins; the others are told it is in progress, or replay it if they arrive after it finished.
        assertThat(statuses).contains(HttpStatus.CREATED).containsOnly(HttpStatus.CREATED, HttpStatus.CONFLICT);
        assertThat(balanceOf(walletId)).isEqualByComparingTo("10.00");
        stripe.verify(1, postRequestedFor(urlEqualTo("/charges")));
    }

    // ---------------------------------------------------------------- purchases

    @Test
    void aPurchaseSpendsTheBalanceWithoutCallingThePaymentsPlatform() {
        String walletId = createWallet();
        deposit(walletId, "deposit-1", "50.00");

        ResponseEntity<JsonNode> purchase = purchase(walletId, "purchase-1", "20.00", "booking");

        assertThat(purchase.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(purchase.getBody().get("type").asText()).isEqualTo("PURCHASE");
        assertThat(purchase.getBody().get("reference").asText()).isEqualTo("booking");
        assertThat(balanceOf(walletId)).isEqualByComparingTo("30.00");
        stripe.verify(1, postRequestedFor(urlEqualTo("/charges")));
    }

    @Test
    void aRepeatedPurchaseDoesNotSpendTwice() {
        String walletId = createWallet();
        deposit(walletId, "deposit-1", "50.00");

        ResponseEntity<JsonNode> first = purchase(walletId, "purchase-1", "20.00", "booking");
        ResponseEntity<JsonNode> second = purchase(walletId, "purchase-1", "20.00", "booking");

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(idOf(second)).isEqualTo(idOf(first));
        assertThat(balanceOf(walletId)).isEqualByComparingTo("30.00");
        // A different amount with that key is not the same purchase, and neither is a different reference.
        assertThat(purchase(walletId, "purchase-1", "25.00", "booking").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(purchase(walletId, "purchase-1", "20.00", "lesson").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(balanceOf(walletId)).isEqualByComparingTo("30.00");
    }

    @Test
    void aPurchaseWithoutEnoughFundsLeavesNothingBehind() {
        String walletId = createWallet();
        deposit(walletId, "deposit-1", "10.00");

        assertThat(purchase(walletId, "purchase-1", "10.01", "booking").getStatusCode())
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(balanceOf(walletId)).isEqualByComparingTo("10.00");
        assertThat(history(walletId, "").get("items")).hasSize(1);

        // Nothing was recorded, so the same key works once there is enough money.
        deposit(walletId, "deposit-2", "20.00");
        assertThat(purchase(walletId, "purchase-1", "30.00", "booking").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(balanceOf(walletId)).isEqualByComparingTo("0.00");
    }

    @Test
    void concurrentPurchasesCanNotSpendMoreThanTheBalance() throws Exception {
        String walletId = createWallet();
        deposit(walletId, "deposit-1", "100.00");

        List<HttpStatusCode> statuses = inParallel(20,
                i -> purchase(walletId, "purchase-" + i, "10.00", "booking").getStatusCode());

        // There is money for exactly ten of the twenty.
        assertThat(statuses).filteredOn(HttpStatus.CREATED::equals).hasSize(10);
        assertThat(statuses).filteredOn(HttpStatus.UNPROCESSABLE_ENTITY::equals).hasSize(10);
        assertThat(balanceOf(walletId)).isEqualByComparingTo("0.00");
        assertTheBalanceMatchesTheLedger(walletId);
    }

    @Test
    void concurrentPurchasesWithTheSameKeySpendOnce() throws Exception {
        String walletId = createWallet();
        deposit(walletId, "deposit-1", "100.00");

        List<ResponseEntity<JsonNode>> purchases = inParallel(10,
                i -> purchase(walletId, "same-key", "10.00", "booking"));

        assertThat(purchases).extracting(ResponseEntity::getStatusCode).containsOnly(HttpStatus.CREATED);
        assertThat(purchases).extracting(WalletApplicationIT::idOf).containsOnly(idOf(purchases.get(0)));
        assertThat(balanceOf(walletId)).isEqualByComparingTo("90.00");
    }

    // ---------------------------------------------------------------- refunds

    @Test
    void aRefundGivesThePurchaseBackOnce() {
        String walletId = createWallet();
        deposit(walletId, "deposit-1", "50.00");
        String purchaseId = idOf(purchase(walletId, "purchase-1", "20.00", "booking"));

        ResponseEntity<JsonNode> refund = refund(walletId, purchaseId);

        assertThat(refund.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(refund.getBody().get("type").asText()).isEqualTo("REFUND");
        assertThat(refund.getBody().get("amount").decimalValue()).isEqualByComparingTo("20.00");
        assertThat(refund.getBody().get("refunded_transaction_id").asText()).isEqualTo(purchaseId);
        assertThat(balanceOf(walletId)).isEqualByComparingTo("50.00");

        // Refunding again returns the same refund and gives nothing more back.
        assertThat(idOf(refund(walletId, purchaseId))).isEqualTo(idOf(refund));
        assertThat(balanceOf(walletId)).isEqualByComparingTo("50.00");
    }

    @Test
    void onlyAPurchaseOfThatWalletCanBeRefunded() {
        String walletId = createWallet();
        String depositId = idOf(deposit(walletId, "deposit-1", "50.00"));
        String purchaseId = idOf(purchase(walletId, "purchase-1", "20.00", "booking"));
        String refundId = idOf(refund(walletId, purchaseId));
        String otherWalletId = createWallet();

        assertThat(refund(walletId, UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(refund(walletId, depositId).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(refund(walletId, refundId).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(refund(otherWalletId, purchaseId).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(balanceOf(walletId)).isEqualByComparingTo("50.00");
        assertThat(balanceOf(otherWalletId)).isEqualByComparingTo("0.00");
    }

    @Test
    void concurrentRefundsOfTheSamePurchaseGiveTheMoneyBackOnce() throws Exception {
        String walletId = createWallet();
        deposit(walletId, "deposit-1", "50.00");
        String purchaseId = idOf(purchase(walletId, "purchase-1", "20.00", "booking"));

        List<ResponseEntity<JsonNode>> refunds = inParallel(10, i -> refund(walletId, purchaseId));

        assertThat(refunds).extracting(ResponseEntity::getStatusCode).containsOnly(HttpStatus.CREATED);
        assertThat(refunds).extracting(WalletApplicationIT::idOf).containsOnly(idOf(refunds.get(0)));
        assertThat(balanceOf(walletId)).isEqualByComparingTo("50.00");
    }

    // ---------------------------------------------------------------- everything at once

    @Test
    void depositsPurchasesAndRefundsAtTheSameTimeKeepTheBalanceRight() throws Exception {
        String walletId = createWallet();
        deposit(walletId, "deposit-before", "100.00");
        List<String> purchaseIds = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            purchaseIds.add(idOf(purchase(walletId, "purchase-before-" + i, "10.00", "booking")));
        }
        // 50 left. At the same time: 10 deposits of 10, every purchase refunded twice over,
        // and 10 new purchases of 25 competing for whatever money there is at that instant.
        List<HttpStatusCode> statuses = inParallel(30, i -> (switch (i % 3) {
            case 0 -> deposit(walletId, "deposit-" + i, "10.00");
            case 1 -> refund(walletId, purchaseIds.get((i / 3) % purchaseIds.size()));
            default -> purchase(walletId, "purchase-" + i, "25.00", "booking");
        }).getStatusCode());

        // Every deposit and every refund went through. A purchase did too, or there was no money for it.
        for (int i = 0; i < statuses.size(); i++) {
            if (i % 3 == 2) {
                assertThat(statuses.get(i)).isIn(HttpStatus.CREATED, HttpStatus.UNPROCESSABLE_ENTITY);
            } else {
                assertThat(statuses.get(i)).isEqualTo(HttpStatus.CREATED);
            }
        }
        // Whatever order the database chose: nothing overspent, each purchase refunded once,
        // and the balance is exactly what the ledger adds up to.
        assertThat(balanceOf(walletId)).isGreaterThanOrEqualTo(BigDecimal.ZERO);
        assertThat(history(walletId, "?size=100").get("items"))
                .filteredOn(item -> item.get("type").asText().equals("REFUND")).hasSize(5);
        assertTheBalanceMatchesTheLedger(walletId);
    }

    // ---------------------------------------------------------------- history

    @Test
    void theHistoryIsReadOnePageAtATime() {
        String walletId = createWallet();
        deposit(walletId, "deposit-1", "50.00");
        purchase(walletId, "purchase-1", "10.00", "booking");
        purchase(walletId, "purchase-2", "15.00", "booking");

        JsonNode first = history(walletId, "?size=2");
        assertThat(first.get("items")).extracting(WalletApplicationIT::amountOf)
                .containsExactly("15.00", "10.00");
        assertThat(first.get("has_next").asBoolean()).isTrue();

        JsonNode second = history(walletId, "?size=2&page=1");
        assertThat(second.get("items")).extracting(item -> item.get("type").asText()).containsExactly("DEPOSIT");
        assertThat(second.get("has_next").asBoolean()).isFalse();
    }

    @Test
    void aNewWalletHasNoHistory() {
        JsonNode history = history(createWallet(), "");

        assertThat(history.get("items")).isEmpty();
        assertThat(history.get("has_next").asBoolean()).isFalse();
    }

    // ---------------------------------------------------------------- what is not allowed

    @Test
    void nothingCanBeDoneWithAWalletThatDoesNotExist() {
        String unknown = UUID.randomUUID().toString();

        assertThat(rest().getForEntity("/wallets/" + unknown, JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(deposit(unknown, "key-1", "25.00").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(purchase(unknown, "key-2", "25.00", "booking").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(refund(unknown, UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rest().getForEntity("/wallets/" + unknown + "/transactions", JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        stripe.verify(0, postRequestedFor(urlEqualTo("/charges")));
    }

    @Test
    void invalidRequestsChangeNothing() {
        String walletId = createWallet();
        deposit(walletId, "deposit-1", "50.00");

        assertThat(deposit(walletId, null, "25.00").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(deposit(walletId, "key-1", "-25.00").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(deposit(walletId, "key-2", "25.001").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(purchase(walletId, null, "25.00", "booking").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(purchase(walletId, "key-3", "0", "booking").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(refund(walletId, "not-a-uuid").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rest().getForEntity("/wallets/" + walletId + "/transactions?size=0", JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(balanceOf(walletId)).isEqualByComparingTo("50.00");
        assertThat(history(walletId, "").get("items")).hasSize(1);
        stripe.verify(1, postRequestedFor(urlEqualTo("/charges")));
    }

    // ---------------------------------------------------------------- health

    @Test
    void aShortBurstWaitsForCapacityAndCreditsEachKeyOnce() throws Exception {
        stripe.stubFor(post("/charges").willReturn(okJson(RECEIPT).withTransformers("response-template")
                .withFixedDelay(250)));
        String walletId = createWallet();
        try (var limited = startInstance("--stripe.simulator.max-concurrent-calls=1",
                "--stripe.simulator.slot-wait-timeout=PT2S")) {
            var client = clientOf(limited.getEnvironment().getRequiredProperty("local.server.port", Integer.class));
            var statuses = inParallel(3, i -> deposit(client, walletId, "burst-" + i, "25").getStatusCode());
            assertThat(statuses).hasSize(3).containsOnly(HttpStatus.CREATED);
            stripe.verify(3, postRequestedFor(urlEqualTo("/charges")));
            assertThat(balanceOf(walletId)).isEqualByComparingTo("75");
            assertTheBalanceMatchesTheLedger(walletId);
        }
    }

    @Test
    void aSlowChargeLeavesReadsAvailableAndReleasesCapacityAfterTimeout() throws Exception {
        stripe.stubFor(post("/charges").willReturn(okJson(RECEIPT).withTransformers("response-template")
                .withFixedDelay(4_000)));
        String walletId = createWallet();
        String path = "/wallets/" + walletId;

        // Isolate the concurrency limit and the breaker from the rest of the scenarios.
        try (var limited = startInstance("--stripe.simulator.max-concurrent-calls=1", "--stripe.simulator.read-timeout=PT2S")) {
            var client = clientOf(limited.getEnvironment().getRequiredProperty("local.server.port", Integer.class));
            var first = CompletableFuture.supplyAsync(() -> deposit(client, walletId, "first", "25.00"));
            var second = CompletableFuture.supplyAsync(() -> deposit(client, walletId, "second", "25.00"));

            var refused = first.applyToEither(second, response -> response).get(5, TimeUnit.SECONDS);
            assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(client.getForObject(path, JsonNode.class).get("balance").decimalValue()).isZero();
            assertThat(first.isDone() && second.isDone()).isFalse();

            var responses = List.of(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
            assertThat(responses).extracting(ResponseEntity::getStatusCode)
                    .containsExactlyInAnyOrder(HttpStatus.SERVICE_UNAVAILABLE, HttpStatus.BAD_GATEWAY);
            stripe.verify(1, postRequestedFor(urlEqualTo("/charges")));
            assertThat(history(walletId, "").get("items")).extracting(item -> item.get("status").asText())
                    .containsExactlyInAnyOrder("FAILED", "RECONCILIATION");

            stripe.stubFor(post("/charges").willReturn(okJson(RECEIPT).withTransformers("response-template")));
            // The other instance replays both outcomes, even after the provider recovers.
            assertThat(deposit(walletId, "first", "25.00").getStatusCode()).isEqualTo(responses.get(0).getStatusCode());
            assertThat(deposit(walletId, "second", "25.00").getStatusCode()).isEqualTo(responses.get(1).getStatusCode());
            stripe.verify(1, postRequestedFor(urlEqualTo("/charges")));

            assertThat(deposit(client, walletId, "recovered", "25.00").getStatusCode()).isEqualTo(HttpStatus.CREATED);
            stripe.verify(2, postRequestedFor(urlEqualTo("/charges")));
            assertThat(balanceOf(walletId)).isEqualByComparingTo("25");
            assertTheBalanceMatchesTheLedger(walletId);
        }
    }

    @Test
    void anOpenChargeCircuitIsLocalToOneInstance() {
        stripe.stubFor(post("/charges").willReturn(aResponse().withStatus(500)));
        String walletId = createWallet();
        try (var isolated = startInstance()) {
            var client = clientOf(isolated.getEnvironment().getRequiredProperty("local.server.port", Integer.class));
            for (int i = 0; i < 10; i++) {
                var failed = deposit(client, walletId, "outage-" + i, "25");
                assertThat(failed.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
            }
            stripe.stubFor(post("/charges").willReturn(okJson(RECEIPT).withTransformers("response-template")));
            assertThat(deposit(client, walletId, "open", "25").getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            stripe.verify(10, postRequestedFor(urlEqualTo("/charges")));

            assertThat(deposit(walletId, "healthy", "25").getStatusCode()).isEqualTo(HttpStatus.CREATED);
            assertThat(client.getForObject("/wallets/" + walletId, JsonNode.class).get("balance").decimalValue())
                    .isEqualByComparingTo("25");
            stripe.verify(11, postRequestedFor(urlEqualTo("/charges")));
            assertTheBalanceMatchesTheLedger(walletId);
        }
    }

    @Test
    void eachInstanceReportsItsHealthIncludingTheDatabase() {
        for (TestRestTemplate instance : instances) {
            assertThat(instance.getForObject("/actuator/health", JsonNode.class).get("status").asText()).isEqualTo("UP");
            assertThat(instance.getForObject("/actuator/health/readiness", JsonNode.class).get("status").asText())
                    .isEqualTo("UP");
        }
    }

    // ---------------------------------------------------------------- documentation

    @Test
    void theApiDocumentationDescribesEveryEndpoint() {
        JsonNode docs = rest().getForObject("/v3/api-docs", JsonNode.class);

        assertThat(docs.get("paths").fieldNames()).toIterable().containsExactlyInAnyOrder(
                "/wallets",
                "/wallets/{walletId}",
                "/wallets/{walletId}/deposits",
                "/wallets/{walletId}/purchases",
                "/wallets/{walletId}/purchases/{purchaseId}/refunds",
                "/wallets/{walletId}/transactions");
        // The documented field names are the ones on the wire.
        assertThat(docs.at("/components/schemas/DepositRequest/properties").fieldNames()).toIterable()
                .containsExactlyInAnyOrder("credit_card", "amount");
        assertThat(rest().getForEntity("/swagger-ui/index.html", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // ---------------------------------------------------------------- helpers

    private String createWallet() {
        ResponseEntity<JsonNode> created = rest().postForEntity("/wallets", null, JsonNode.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return idOf(created);
    }

    private BigDecimal balanceOf(String walletId) {
        return rest().getForObject("/wallets/" + walletId, JsonNode.class).get("balance").decimalValue();
    }

    private ResponseEntity<JsonNode> deposit(String walletId, String idempotencyKey, String amount) {
        return deposit(rest(), walletId, idempotencyKey, amount);
    }

    private ResponseEntity<JsonNode> deposit(TestRestTemplate client, String walletId,
                                             String idempotencyKey, String amount) {
        Map<String, Object> body = Map.of("credit_card", CARD, "amount", new BigDecimal(amount));
        return client.postForEntity("/wallets/" + walletId + "/deposits", json(body, idempotencyKey), JsonNode.class);
    }

    private ResponseEntity<JsonNode> purchase(String walletId, String idempotencyKey, String amount, String reference) {
        Map<String, Object> body = Map.of("amount", new BigDecimal(amount), "reference", reference);
        return rest().postForEntity("/wallets/" + walletId + "/purchases", json(body, idempotencyKey), JsonNode.class);
    }

    private ResponseEntity<JsonNode> refund(String walletId, String purchaseId) {
        return rest().postForEntity("/wallets/" + walletId + "/purchases/" + purchaseId + "/refunds", null, JsonNode.class);
    }

    private JsonNode history(String walletId, String query) {
        return rest().getForObject("/wallets/" + walletId + "/transactions" + query, JsonNode.class);
    }

    private static HttpEntity<Map<String, Object>> json(Map<String, Object> body, String idempotencyKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return new HttpEntity<>(body, headers);
    }

    /** The amount of a transaction with two decimals, however the JSON parser read the number. */
    private static String amountOf(JsonNode transaction) {
        return transaction.get("amount").decimalValue().setScale(2).toPlainString();
    }

    private static String idOf(ResponseEntity<JsonNode> response) {
        return response.getBody().get("id").asText();
    }

    /**
     * The invariant of the whole design: the balance is exactly what the ledger adds up to,
     * completed deposits plus refunds minus purchases.
     */
    private void assertTheBalanceMatchesTheLedger(String walletId) {
        Map<String, BigDecimal> totals = new HashMap<>();
        JsonNode history = history(walletId, "?size=100");
        assertThat(history.get("has_next").asBoolean()).isFalse();
        for (JsonNode item : history.get("items")) {
            if (item.get("status").asText().equals("COMPLETED")) {
                totals.merge(item.get("type").asText(), item.get("amount").decimalValue(), BigDecimal::add);
            }
        }
        BigDecimal expected = totals.getOrDefault("DEPOSIT", BigDecimal.ZERO)
                .add(totals.getOrDefault("REFUND", BigDecimal.ZERO))
                .subtract(totals.getOrDefault("PURCHASE", BigDecimal.ZERO));
        assertThat(balanceOf(walletId)).isEqualByComparingTo(expected);
    }

    /** Runs the calls on as many threads, released together so they really overlap. */
    private static <T> List<T> inParallel(int calls, IntFunction<T> call) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(calls);
        try {
            CyclicBarrier start = new CyclicBarrier(calls);
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < calls; i++) {
                int n = i;
                Callable<T> task = () -> {
                    start.await();
                    return call.apply(n);
                };
                futures.add(executor.submit(task));
            }
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get());
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }
}
