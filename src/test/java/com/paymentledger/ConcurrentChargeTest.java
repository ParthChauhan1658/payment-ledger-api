package com.paymentledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.paymentledger.idempotency.IdempotencyLock;
import com.paymentledger.ledger.LedgerService;

/**
 * 50 simultaneous {@code POST /v1/charges} with one idempotency key must create exactly one
 * transaction. Real HTTP server, real Postgres, real Redis.
 *
 * <p>Run twice: with the Redis lock, and with it switched off so that only the database's unique
 * constraint stands between the requests and a double charge.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        // Enough connections for all 50 to be inside the database at once, plus the test's own two.
        properties = "spring.datasource.hikari.maximum-pool-size=55")
@DirtiesContext // hands those connections back to Postgres
class ConcurrentChargeTest {

    private static final int REQUESTS = 50;
    private static final long AMOUNT = 5_000;

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    DataSource dataSource;

    @Autowired
    LedgerService ledger;

    @MockitoSpyBean
    IdempotencyLock lock;

    final ExecutorService executor = Executors.newFixedThreadPool(REQUESTS);
    final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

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
    void fiftyParallelRequestsWithOneKeyChargeOnce() throws Exception {
        List<HttpResponse<String>> responses = collect(fireSimultaneously());

        assertThat(responses).extracting(HttpResponse::statusCode).containsOnly(201, 409).contains(201);
        assertThat(responses).filteredOn(response -> response.statusCode() == 409)
                .allSatisfy(response -> assertThat(response.body()).isEqualTo("{\"error\":\"request_in_progress\"}"));
        List<String> accepted = responses.stream()
                .filter(response -> response.statusCode() == 201)
                .map(HttpResponse::body)
                .toList();
        assertThat(accepted).containsOnly(accepted.get(0));
        assertChargedExactlyOnce(accepted.get(0));

        // The lock was released: a client that got 409 can retry and receives the same charge.
        HttpResponse<String> retry = http.send(chargeRequest(), HttpResponse.BodyHandlers.ofString());
        assertThat(retry.statusCode()).isEqualTo(201);
        assertThat(retry.body()).isEqualTo(accepted.get(0));
    }

    @Test
    void theDatabaseAloneChargesOnceWhenTheLockIsOff() throws Exception {
        doAnswer(invocation -> invocation.<Supplier<?>>getArgument(1).get())
                .when(lock).whileLocked(any(), any());
        List<Future<HttpResponse<String>>> inFlight;

        // An uncommitted row on the same key: every request finds no committed charge, goes on to
        // INSERT, and has to wait. Rolling it back then releases all of them into the race at once.
        try (Connection gate = dataSource.getConnection()) {
            gate.setAutoCommit(false);
            try {
                holdKey(gate);
                inFlight = fireSimultaneously();
                awaitBlockedInserts(REQUESTS);
            } finally {
                gate.rollback();
                gate.setAutoCommit(true);
            }
        }
        List<HttpResponse<String>> responses = collect(inFlight);

        verify(lock, times(REQUESTS)).whileLocked(any(), any());
        assertThat(responses).extracting(HttpResponse::statusCode).containsOnly(201);
        assertThat(responses).extracting(HttpResponse::body).containsOnly(responses.get(0).body());
        assertChargedExactlyOnce(responses.get(0).body());
    }

    /** Starts every request on its own thread and releases them together. */
    private List<Future<HttpResponse<String>>> fireSimultaneously() throws InterruptedException {
        HttpRequest request = chargeRequest();
        CountDownLatch ready = new CountDownLatch(REQUESTS);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        for (int i = 0; i < REQUESTS; i++) {
            futures.add(executor.submit(() -> {
                ready.countDown();
                start.await();
                return http.send(request, HttpResponse.BodyHandlers.ofString());
            }));
        }
        assertThat(ready.await(10, TimeUnit.SECONDS)).as("all threads ready").isTrue();
        start.countDown();
        return futures;
    }

    private static List<HttpResponse<String>> collect(List<Future<HttpResponse<String>>> futures)
            throws InterruptedException, ExecutionException, TimeoutException {
        List<HttpResponse<String>> responses = new ArrayList<>();
        for (Future<HttpResponse<String>> future : futures) {
            responses.add(future.get(30, TimeUnit.SECONDS));
        }
        assertThat(responses).hasSize(REQUESTS);
        return responses;
    }

    private HttpRequest chargeRequest() {
        String body = """
                {"amount": %d, "currency": "inr", "source_account": "acc_%s", "destination_account": "acc_%s"}
                """.formatted(AMOUNT, customer, merchant);
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/charges"))
                .header("Idempotency-Key", key)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
    }

    private void assertChargedExactlyOnce(String responseBody) throws IOException {
        List<UUID> transactions = jdbc.sql("SELECT id FROM transactions WHERE idempotency_key = :key")
                .param("key", key)
                .query(UUID.class)
                .list();
        assertThat(transactions).hasSize(1);
        assertThat(responseBody).contains("\"id\":\"txn_" + transactions.get(0) + "\"");

        // Counted by account, so entries hung off any other transaction would show up too.
        assertThat(jdbc.sql("""
                SELECT transaction_id || ' ' || entry_type || ' ' || account_id || ' ' || amount
                FROM journal_entries WHERE account_id IN (:customer, :merchant)
                """)
                .param("customer", customer)
                .param("merchant", merchant)
                .query(String.class)
                .list())
                .containsExactlyInAnyOrder(
                        transactions.get(0) + " DEBIT " + customer + " " + AMOUNT,
                        transactions.get(0) + " CREDIT " + merchant + " " + AMOUNT);
        assertThat(ledger.getBalance(customer).balance()).isEqualTo(-AMOUNT);
        assertThat(ledger.getBalance(merchant).balance()).isEqualTo(AMOUNT);
    }

    private void holdKey(Connection gate) throws SQLException {
        try (PreparedStatement insert = gate.prepareStatement("""
                INSERT INTO transactions (idempotency_key, status, amount, currency, request_hash)
                VALUES (?, 'PENDING', 1, 'inr', 'gate')
                """)) {
            insert.setString(1, key);
            insert.executeUpdate();
        }
    }

    private void awaitBlockedInserts(int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        long blocked;
        while ((blocked = jdbc.sql("""
                SELECT COUNT(*) FROM pg_stat_activity
                WHERE datname = current_database() AND wait_event_type = 'Lock'
                  AND query LIKE '%INSERT INTO transactions%'
                """).query(Long.class).single()) < expected) {
            assertThat(System.nanoTime()).as("only %s of %s inserts are waiting", blocked, expected)
                    .isLessThan(deadline);
            Thread.sleep(20);
        }
    }
}
