package com.paymentledger.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.paymentledger.LedgerFixtures;
import com.paymentledger.idempotency.IdempotencyService;
import com.paymentledger.ledger.LedgerService;

@SpringBootTest
@AutoConfigureMockMvc
class PaymentControllerTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    LedgerService ledger;

    @Autowired
    IdempotencyService idempotency;

    @Autowired
    PlatformTransactionManager transactionManager;

    final ExecutorService executor = Executors.newSingleThreadExecutor();

    UUID customer;
    UUID merchant;
    String key;

    @BeforeEach
    void setUp() {
        customer = LedgerFixtures.account(jdbc, "CUSTOMER");
        merchant = LedgerFixtures.account(jdbc, "MERCHANT");
        key = UUID.randomUUID().toString();
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    @Test
    void chargeIsCreatedAndMovesTheMoney() throws Exception {
        ResultActions result = charge(key, body(50_000, "inr"));

        result.andExpect(status().isCreated())
                .andExpect(content().json("""
                        {"id": "txn_%s", "status": "succeeded", "amount": 50000, "currency": "inr",
                         "metadata": {"order_id": "ord_789"}}
                        """.formatted(storedTransactionId()), true));
        assertThat(ledger.getBalance(customer).balance()).isEqualTo(-50_000);
        assertThat(ledger.getBalance(merchant).balance()).isEqualTo(50_000);
    }

    @Test
    void repeatingARequestReturnsTheOriginalAndChargesOnce() throws Exception {
        String first = charge(key, body(700, "inr")).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String second = charge(key, body(700, "inr")).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        assertThat(second).isEqualTo(first);
        assertThat(transactionCount()).isEqualTo(1);
        assertThat(entryCount()).isEqualTo(2);
        assertThat(ledger.getBalance(merchant).balance()).isEqualTo(700);
    }

    @Test
    void reusingAKeyWithADifferentBodyIs422() throws Exception {
        charge(key, body(700, "inr")).andExpect(status().isCreated());

        expectError(charge(key, body(701, "inr")), 422, "idempotency_key_reused_with_different_params");

        assertThat(transactionCount()).isEqualTo(1);
        assertThat(ledger.getBalance(merchant).balance()).isEqualTo(700);
    }

    @Test
    void sameRequestWithReorderedKeysAndWhitespaceIsADuplicate() throws Exception {
        String original = """
                {"amount":700,"currency":"inr","source_account":"acc_%s","destination_account":"acc_%s",\
                "metadata":{"order_id":"ord_1","cart":"c_9"}}""".formatted(customer, merchant);
        String reordered = """
                {
                  "metadata": { "cart": "c_9", "order_id": "ord_1" },
                  "destination_account": "acc_%s",
                  "source_account": "acc_%s",
                  "currency": "inr",
                  "amount": 700
                }
                """.formatted(merchant, customer);

        String first = charge(key, original).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String second = charge(key, reordered).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        assertThat(second).isEqualTo(first);
        assertThat(transactionCount()).isEqualTo(1);
        assertThat(entryCount()).isEqualTo(2);
    }

    @Test
    void changingAMetadataValueIsADifferentRequest() throws Exception {
        charge(key, body(700, "inr")).andExpect(status().isCreated());

        expectError(charge(key, body(700, "inr").replace("ord_789", "ord_790")),
                422, "idempotency_key_reused_with_different_params");
    }

    @Test
    void metadataIsStored() throws Exception {
        charge(key, body(100, "inr")).andExpect(status().isCreated());

        assertThat(jdbc.sql("SELECT metadata ->> 'order_id' FROM transactions WHERE idempotency_key = :key")
                .param("key", key)
                .query(String.class)
                .single()).isEqualTo("ord_789");
    }

    @Test
    void omittedMetadataIsReturnedAsAnEmptyObject() throws Exception {
        String body = body(100, "inr").replace(",\n \"metadata\": {\"order_id\": \"ord_789\"}", "");
        assertThat(body).doesNotContain("metadata");

        charge(key, body).andExpect(status().isCreated())
                .andExpect(jsonPath("$.metadata").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"5", "true", "null", "{}", "[]", "\"a\\u0000b\""})
    void metadataValuesMustBeStrings(String value) throws Exception {
        String body = body(100, "inr").replace("\"ord_789\"", value);

        expectError(charge(key, body), 400, "invalid_request");

        assertThat(transactionCount()).isZero();
    }

    @Test
    void currencyIsAcceptedInEitherCase() throws Exception {
        charge(key, body(100, "INR")).andExpect(status().isCreated());

        assertThat(ledger.getBalance(merchant).balance()).isEqualTo(100);
    }

    @ParameterizedTest
    @ValueSource(strings = {"source", "destination", "request"})
    void currencyMismatchIsRejectedUpFront(String mismatched) throws Exception {
        if (mismatched.equals("source")) {
            customer = LedgerFixtures.account(jdbc, "CUSTOMER", "usd");
        } else if (mismatched.equals("destination")) {
            merchant = LedgerFixtures.account(jdbc, "MERCHANT", "usd");
        }
        String currency = mismatched.equals("request") ? "usd" : "inr";

        expectError(charge(key, body(100, currency)), 400, "currency_mismatch");

        assertThat(transactionCount()).isZero();
        assertThat(entryCount()).isZero();
    }

    @Test
    void aRejectedRequestDoesNotUseUpTheKey() throws Exception {
        expectError(charge(key, body(100, "usd")), 400, "currency_mismatch");

        charge(key, body(100, "inr")).andExpect(status().isCreated());
    }

    @Test
    void unknownAccountIs404AndWritesNothing() throws Exception {
        merchant = UUID.randomUUID();

        expectError(charge(key, body(100, "inr")), 404, "account_not_found");

        assertThat(transactionCount()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-5", "500.5", "500.0", "\"500\"", "null", "99999999999999999999"})
    void amountMustBeAPositiveInteger(String amount) throws Exception {
        String body = body(1, "inr").replace("\"amount\": 1,", "\"amount\": " + amount + ",");

        expectError(charge(key, body), 400, "invalid_request");

        assertThat(transactionCount()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "[]", "not json", "{}", "{\"amount\": 1} trailing"})
    void malformedBodyIs400(String body) throws Exception {
        expectError(charge(key, body), 400, "invalid_request");
    }

    @Test
    void sourceAndDestinationMustDiffer() throws Exception {
        merchant = customer;

        expectError(charge(key, body(100, "inr")), 400, "invalid_request");
    }

    @Test
    void accountIdsNeedTheirPrefix() throws Exception {
        expectError(charge(key, body(100, "inr").replace("acc_", "")), 400, "invalid_request");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 256})
    void idempotencyKeyMustBeOneTo255Characters(int length) throws Exception {
        expectError(charge("k".repeat(length), body(100, "inr")), 400, "invalid_request");
    }

    @Test
    void missingIdempotencyKeyIs400() throws Exception {
        expectError(mvc.perform(post("/v1/charges")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(100, "inr"))), 400, "invalid_request");
    }

    /**
     * The race the unique constraint exists for, forced deterministically: a request passes the
     * "does this key exist?" check while the first charge for the key is still uncommitted.
     * The first charge here takes no Redis lock, as if the lock had expired or Redis had lost it.
     */
    @Test
    void duplicateArrivingBeforeTheFirstCommitsGetsTheFirstResult() throws Exception {
        String body = body(300, "inr");
        CompletableFuture<MockHttpServletResponse> duplicate = new CompletableFuture<>();

        UUID winner = new TransactionTemplate(transactionManager).execute(tx -> {
            UUID id = ledger.charge(key, idempotency.hash(body.getBytes()), customer, merchant, 300, "inr", Map.of())
                    .orElseThrow().id();
            sendInBackground(body, duplicate);
            awaitBlockedInsert(duplicate);
            return id;
        });

        MockHttpServletResponse response = duplicate.get(10, TimeUnit.SECONDS);
        assertThat(response.getStatus()).isEqualTo(201);
        assertThat(response.getContentAsString()).contains("txn_" + winner);
        assertThat(transactionCount()).isEqualTo(1);
        assertThat(entryCount()).isEqualTo(2);
    }

    @Test
    void duplicateTakesOverIfTheFirstRollsBack() throws Exception {
        String body = body(300, "inr");
        CompletableFuture<MockHttpServletResponse> duplicate = new CompletableFuture<>();

        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            ledger.charge(key, idempotency.hash(body.getBytes()), customer, merchant, 300, "inr", Map.of()).orElseThrow();
            sendInBackground(body, duplicate);
            awaitBlockedInsert(duplicate);
            tx.setRollbackOnly();
        });

        assertThat(duplicate.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(201);
        assertThat(transactionCount()).isEqualTo(1);
        assertThat(entryCount()).isEqualTo(2);
    }

    @Test
    void duplicateOfARequestStillInFlightIs409() throws Exception {
        String body = body(300, "inr");
        CompletableFuture<MockHttpServletResponse> first = new CompletableFuture<>();

        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            // An uncommitted row on the same key keeps the first request in flight, holding its lock.
            ledger.charge(key, idempotency.hash(body.getBytes()), customer, merchant, 300, "inr", Map.of())
                    .orElseThrow();
            sendInBackground(body, first);
            awaitBlockedInsert(first);

            try {
                expectError(charge(key, body), 409, "request_in_progress");
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            tx.setRollbackOnly();
        });

        assertThat(first.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(201);
        // Once the first request is done the lock is gone, and a retry gets its result.
        charge(key, body).andExpect(status().isCreated());
        assertThat(transactionCount()).isEqualTo(1);
        assertThat(entryCount()).isEqualTo(2);
    }

    private void sendInBackground(String body, CompletableFuture<MockHttpServletResponse> result) {
        executor.submit(() -> {
            try {
                result.complete(charge(key, body).andReturn().getResponse());
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
    }

    /** Waits until Postgres reports the duplicate's INSERT waiting on the uncommitted key. */
    private void awaitBlockedInsert(CompletableFuture<?> duplicate) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        // A separate thread, because this one's connection is inside the open transaction.
        while (CompletableFuture.supplyAsync(() -> jdbc.sql("""
                SELECT COUNT(*) FROM pg_stat_activity
                WHERE datname = current_database() AND wait_event_type = 'Lock'
                  AND query LIKE '%INSERT INTO transactions%'
                """).query(Long.class).single()).join() == 0) {
            assertThat(duplicate).as("duplicate finished without waiting").isNotDone();
            assertThat(System.nanoTime()).as("timed out waiting for the duplicate to block").isLessThan(deadline);
            Thread.onSpinWait();
        }
    }

    private ResultActions charge(String idempotencyKey, String body) throws Exception {
        return mvc.perform(post("/v1/charges")
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private String body(long amount, String currency) {
        return """
                {"amount": %d, "currency": "%s", "source_account": "acc_%s", "destination_account": "acc_%s",
                 "metadata": {"order_id": "ord_789"}}
                """.formatted(amount, currency, customer, merchant);
    }

    private static void expectError(ResultActions result, int httpStatus, String code) throws Exception {
        result.andExpect(status().is(httpStatus))
                .andExpect(content().json("{\"error\": \"%s\"}".formatted(code), true));
    }

    private long transactionCount() {
        return jdbc.sql("SELECT COUNT(*) FROM transactions WHERE idempotency_key = :key")
                .param("key", key)
                .query(Long.class)
                .single();
    }

    private UUID storedTransactionId() {
        return jdbc.sql("SELECT id FROM transactions WHERE idempotency_key = :key")
                .param("key", key)
                .query(UUID.class)
                .single();
    }

    private long entryCount() {
        return jdbc.sql("SELECT COUNT(*) FROM journal_entries WHERE account_id IN (:source, :destination)")
                .param("source", customer)
                .param("destination", merchant)
                .query(Long.class)
                .single();
    }
}
