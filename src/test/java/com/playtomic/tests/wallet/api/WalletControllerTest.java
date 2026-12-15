package com.playtomic.tests.wallet.api;

import com.playtomic.tests.wallet.core.DepositNotCreditedException;
import com.playtomic.tests.wallet.core.DepositRejectedException;
import com.playtomic.tests.wallet.core.DepositService;
import com.playtomic.tests.wallet.core.IdempotencyConflictException;
import com.playtomic.tests.wallet.core.InsufficientFundsException;
import com.playtomic.tests.wallet.core.PaymentGatewayException;
import com.playtomic.tests.wallet.core.PaymentGatewayUnavailableException;
import com.playtomic.tests.wallet.core.PurchaseNotFoundException;
import com.playtomic.tests.wallet.core.PurchaseService;
import com.playtomic.tests.wallet.core.TransactionStatus;
import com.playtomic.tests.wallet.core.TransactionType;
import com.playtomic.tests.wallet.core.Wallet;
import com.playtomic.tests.wallet.core.WalletNotFoundException;
import com.playtomic.tests.wallet.core.WalletService;
import com.playtomic.tests.wallet.core.WalletTransaction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.SliceImpl;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Web layer test: the HTTP contract (paths, JSON, validation, status codes) with the services mocked. */
@WebMvcTest(WalletController.class)
class WalletControllerTest {

    static final UUID WALLET_ID = UUID.fromString("7b0a0c8e-6f0c-4d57-9d6e-2f6f1f3c9a11");
    static final UUID PURCHASE_ID = UUID.fromString("0d6f0a57-3b8e-4f43-8f0e-5a1c2f7b9d22");
    static final String DEPOSITS = "/wallets/" + WALLET_ID + "/deposits";
    static final String PURCHASES = "/wallets/" + WALLET_ID + "/purchases";
    static final String REFUNDS = PURCHASES + "/" + PURCHASE_ID + "/refunds";
    static final String TRANSACTIONS = "/wallets/" + WALLET_ID + "/transactions";
    static final String CARD = "4242 4242 4242 4242";

    @Autowired MockMvc mvc;
    @MockBean WalletService walletService;
    @MockBean DepositService depositService;
    @MockBean PurchaseService purchaseService;

    @Test
    void returnsAWallet() throws Exception {
        Wallet wallet = wallet();
        when(walletService.get(WALLET_ID)).thenReturn(wallet);

        mvc.perform(get("/wallets/" + WALLET_ID))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {"id": "7b0a0c8e-6f0c-4d57-9d6e-2f6f1f3c9a11", "balance": 0.00, "currency": "EUR"}
                        """));
    }

    @Test
    void createsAWallet() throws Exception {
        Wallet wallet = wallet();
        when(walletService.create()).thenReturn(wallet);

        mvc.perform(post("/wallets"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/wallets/" + WALLET_ID))
                .andExpect(jsonPath("$.id").value(WALLET_ID.toString()));
    }

    @Test
    void anUnknownWalletIsNotFound() throws Exception {
        when(walletService.get(WALLET_ID)).thenThrow(new WalletNotFoundException(WALLET_ID));

        mvc.perform(get("/wallets/" + WALLET_ID))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Wallet " + WALLET_ID + " does not exist"));
    }

    @Test
    void aWalletIdThatIsNotAUuidIsABadRequest() throws Exception {
        mvc.perform(get("/wallets/not-a-uuid")).andExpect(status().isBadRequest());
    }

    @Test
    void depositsMoneyIntoAWallet() throws Exception {
        WalletTransaction completed = transaction(TransactionType.DEPOSIT, "25.50");
        when(depositService.deposit(WALLET_ID, "key-1", CARD, new BigDecimal("25.50"))).thenReturn(completed);

        // 25.5 on the wire reaches the service as 25.50: amounts always carry two decimals.
        mvc.perform(deposit("key-1", "{\"credit_card\": \"" + CARD + "\", \"amount\": 25.5}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.wallet_id").value(WALLET_ID.toString()))
                .andExpect(jsonPath("$.type").value("DEPOSIT"))
                .andExpect(jsonPath("$.amount").value(25.50))
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.created_at").exists())
                // Fields that do not apply to a deposit are left out, not sent as null.
                .andExpect(jsonPath("$.reference").doesNotExist())
                .andExpect(jsonPath("$.refunded_transaction_id").doesNotExist());

        verify(depositService).deposit(WALLET_ID, "key-1", CARD, new BigDecimal("25.50"));
    }

    @Test
    void aDepositNeedsAnIdempotencyKey() throws Exception {
        mvc.perform(post(DEPOSITS)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"credit_card\": \"" + CARD + "\", \"amount\": 25}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(depositService);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"credit_card\": \"4242\"}",
            "{\"credit_card\": \"4242424242424242\", \"amount\": 0}",
            "{\"credit_card\": \"4242424242424242\", \"amount\": -5}",
            "{\"credit_card\": \"4242424242424242\", \"amount\": 10.001}",
            "{\"credit_card\": \" \", \"amount\": 10}",
            "{\"credit_card\": \"banana\", \"amount\": 10}",
            "{\"credit_card\": \"4242\", \"amount\": 10}",
            "{\"credit_card\": \"12345678901234567890\", \"amount\": 10}",
            "{\"amount\": 10}",
            "not json"
    })
    void anInvalidDepositIsABadRequest(String body) throws Exception {
        mvc.perform(deposit("key-1", body)).andExpect(status().isBadRequest());

        verifyNoInteractions(depositService);
    }

    @Test
    void validationErrorsNameTheField() throws Exception {
        mvc.perform(deposit("key-1", "{\"credit_card\": \"\", \"amount\": -5}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.amount").exists())
                .andExpect(jsonPath("$.errors.credit_card").exists());
    }

    @Test
    void aRejectedChargeIsUnprocessable() throws Exception {
        when(depositService.deposit(any(), any(), any(), any())).thenThrow(new DepositRejectedException("amount_too_small"));

        mvc.perform(deposit("key-1", "{\"credit_card\": \"" + CARD + "\", \"amount\": 5}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.detail").value("The payments platform rejected the charge: amount_too_small"));
    }

    @Test
    void anIdempotencyConflictIsAConflict() throws Exception {
        when(depositService.deposit(any(), any(), any(), any())).thenThrow(new IdempotencyConflictException("in progress"));

        mvc.perform(deposit("key-1", "{\"credit_card\": \"" + CARD + "\", \"amount\": 25}"))
                .andExpect(status().isConflict());
    }

    @Test
    void aPaymentsPlatformFailureIsABadGateway() throws Exception {
        when(depositService.deposit(any(), any(), any(), any())).thenThrow(new PaymentGatewayException("timeout", null));

        mvc.perform(deposit("key-1", "{\"credit_card\": \"" + CARD + "\", \"amount\": 25}"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.detail").value(containsString("The charge needs reconciliation")));
    }

    @Test
    void aChargeThatCouldNotBeCreditedIsAServerError() throws Exception {
        when(depositService.deposit(any(), any(), any(), any())).thenThrow(new DepositNotCreditedException());

        mvc.perform(deposit("key-1", "{\"credit_card\": \"" + CARD + "\", \"amount\": 25}"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value(containsString("refunded, or recorded to be refunded")));
    }

    @Test
    void anUnexpectedErrorIsAProblemDocumentThatSaysNothingAboutItsCause() throws Exception {
        when(walletService.get(WALLET_ID)).thenThrow(new IllegalStateException("connection to 10.0.0.7:5432 refused"));

        mvc.perform(get("/wallets/" + WALLET_ID))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(500))
                .andExpect(jsonPath("$.detail").value("The request could not be completed because of an unexpected error."));
    }

    @Test
    void spendsMoneyFromAWallet() throws Exception {
        WalletTransaction purchase = transaction(TransactionType.PURCHASE, "12.50");
        when(purchase.getReference()).thenReturn("booking-1");
        when(purchaseService.purchase(WALLET_ID, "key-1", new BigDecimal("12.50"), "booking-1")).thenReturn(purchase);

        mvc.perform(purchase("key-1", "{\"amount\": 12.5, \"reference\": \"booking-1\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.type").value("PURCHASE"))
                .andExpect(jsonPath("$.amount").value(12.50))
                .andExpect(jsonPath("$.reference").value("booking-1"));
    }

    @Test
    void aPurchaseWithoutEnoughFundsIsUnprocessable() throws Exception {
        when(purchaseService.purchase(any(), any(), any(), any())).thenThrow(new InsufficientFundsException(WALLET_ID));

        mvc.perform(purchase("key-1", "{\"amount\": 12.5}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.detail").value("Wallet " + WALLET_ID + " does not have enough funds"));
    }

    @Test
    void aPurchaseNeedsAnIdempotencyKey() throws Exception {
        mvc.perform(post(PURCHASES).contentType(MediaType.APPLICATION_JSON).content("{\"amount\": 12.5}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(purchaseService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"amount\": 0}", "{\"amount\": -1}", "{\"amount\": 1.234}"})
    void anInvalidPurchaseIsABadRequest(String body) throws Exception {
        mvc.perform(purchase("key-1", body)).andExpect(status().isBadRequest());

        verifyNoInteractions(purchaseService);
    }

    @Test
    void refundsAPurchase() throws Exception {
        WalletTransaction refund = transaction(TransactionType.REFUND, "12.50");
        when(refund.getRefundedTransactionId()).thenReturn(PURCHASE_ID);
        when(purchaseService.refund(WALLET_ID, PURCHASE_ID)).thenReturn(refund);

        mvc.perform(post(REFUNDS))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.type").value("REFUND"))
                .andExpect(jsonPath("$.amount").value(12.50))
                .andExpect(jsonPath("$.refunded_transaction_id").value(PURCHASE_ID.toString()));
    }

    @Test
    void refundingAnUnknownPurchaseIsNotFound() throws Exception {
        when(purchaseService.refund(WALLET_ID, PURCHASE_ID))
                .thenThrow(new PurchaseNotFoundException(WALLET_ID, PURCHASE_ID));

        mvc.perform(post(REFUNDS)).andExpect(status().isNotFound());
    }

    @Test
    void returnsTheHistoryOfAWallet() throws Exception {
        List<WalletTransaction> newestFirst = List.of(
                transaction(TransactionType.PURCHASE, "12.50"), transaction(TransactionType.DEPOSIT, "25.50"));
        // 20 is the default page size.
        when(walletService.transactions(WALLET_ID, 0, 20))
                .thenReturn(new SliceImpl<>(newestFirst, PageRequest.of(0, 20), true));

        mvc.perform(get(TRANSACTIONS))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].type").value("PURCHASE"))
                .andExpect(jsonPath("$.items[1].type").value("DEPOSIT"))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.has_next").value(true));
    }

    @Test
    void theHistoryCanBePaged() throws Exception {
        when(walletService.transactions(WALLET_ID, 3, 5))
                .thenReturn(new SliceImpl<>(List.of(), PageRequest.of(3, 5), false));

        mvc.perform(get(TRANSACTIONS + "?page=3&size=5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(3))
                .andExpect(jsonPath("$.size").value(5))
                .andExpect(jsonPath("$.has_next").value(false));
    }

    @ParameterizedTest
    @ValueSource(strings = {"?page=-1", "?size=0", "?size=101", "?page=x"})
    void anInvalidPageOfHistoryIsABadRequest(String query) throws Exception {
        mvc.perform(get(TRANSACTIONS + query)).andExpect(status().isBadRequest());
    }

    @Test
    void aPaymentsPlatformThatIsNotAvailableIsServiceUnavailable() throws Exception {
        when(depositService.deposit(any(), any(), any(), any()))
                .thenThrow(new PaymentGatewayUnavailableException("connection refused", null));

        mvc.perform(deposit("key-1", "{\"credit_card\": \"" + CARD + "\", \"amount\": 25}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.detail").value(
                        "The payments platform is not available. Nothing was charged and the deposit failed. "
                                + "Try again later with a new idempotency key."));
    }

    private static MockHttpServletRequestBuilder deposit(String idempotencyKey, String body) {
        return post(DEPOSITS)
                .header(WalletController.IDEMPOTENCY_KEY, idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    private static MockHttpServletRequestBuilder purchase(String idempotencyKey, String body) {
        return post(PURCHASES)
                .header(WalletController.IDEMPOTENCY_KEY, idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    private static WalletTransaction transaction(TransactionType type, String amount) {
        WalletTransaction transaction = mock(WalletTransaction.class);
        when(transaction.getWalletId()).thenReturn(WALLET_ID);
        when(transaction.getType()).thenReturn(type);
        when(transaction.getStatus()).thenReturn(TransactionStatus.COMPLETED);
        when(transaction.getAmount()).thenReturn(new BigDecimal(amount));
        when(transaction.getCreatedAt()).thenReturn(Instant.now());
        return transaction;
    }

    private static Wallet wallet() {
        // Only the core package can create wallets and transactions, so the web layer test uses stand-ins.
        Wallet wallet = mock(Wallet.class);
        when(wallet.getId()).thenReturn(WALLET_ID);
        when(wallet.getBalance()).thenReturn(new BigDecimal("0.00"));
        when(wallet.getCurrency()).thenReturn("EUR");
        return wallet;
    }
}
