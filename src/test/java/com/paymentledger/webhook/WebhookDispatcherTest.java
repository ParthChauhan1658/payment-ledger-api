package com.paymentledger.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import com.paymentledger.LedgerFixtures;
import com.paymentledger.ledger.LedgerService;

/** Drives {@code dispatchDue()} by hand against a real HTTP receiver. */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext
class WebhookDispatcherTest {

    static final StubReceiver receiver = new StubReceiver();

    @DynamicPropertySource
    static void webhook(DynamicPropertyRegistry registry) {
        registry.add("ledger.webhook.url", receiver::url);
        registry.add("ledger.webhook.secret", () -> ReceiverVerification.SECRET);
        registry.add("ledger.webhook.poll-interval", () -> "1h"); // the test does the polling
        registry.add("ledger.webhook.request-timeout", () -> "1s");
    }

    @Autowired
    WebhookDispatcher dispatcher;

    @Autowired
    LedgerService ledger;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        receiver.reset();
        jdbc.sql("DELETE FROM webhook_events").update(); // test database only
    }

    @Test
    void deliversTheStoredPayloadOnce() {
        UUID event = newEvent();

        dispatcher.dispatchDue();
        dispatcher.dispatchDue();

        assertThat(receiver.deliveries).singleElement().satisfies(delivery -> {
            assertThat(delivery.eventId()).isEqualTo("evt_" + event);
            assertThat(delivery.body()).isEqualTo(column(event, "payload"));
        });
        assertThat(column(event, "status")).isEqualTo("DELIVERED");
        assertThat(column(event, "attempts")).isEqualTo("0");
    }

    @Test
    void aReceiverCanVerifyTheSignatureAndATamperedBodyFails() {
        newEvent();

        dispatcher.dispatchDue();

        StubReceiver.Delivery delivery = receiver.deliveries.get(0);
        long now = Instant.now().getEpochSecond();
        assertThat(ReceiverVerification.verify(
                ReceiverVerification.SECRET, delivery.signature(), delivery.rawBody(), now)).isTrue();

        byte[] tampered = delivery.body().replaceFirst("10", "99").getBytes(StandardCharsets.UTF_8);
        assertThat(tampered).isNotEqualTo(delivery.rawBody());
        assertThat(ReceiverVerification.verify(
                ReceiverVerification.SECRET, delivery.signature(), tampered, now)).isFalse();
        assertThat(ReceiverVerification.verify(
                "whsec_someone_else", delivery.signature(), delivery.rawBody(), now)).isFalse();
    }

    @Test
    void eachRetryIsSignedAtTheTimeItIsSent() throws InterruptedException {
        UUID event = newEvent();
        receiver.status = 500;
        dispatcher.dispatchDue();
        Thread.sleep(1_100); // into a later second
        makeDue(event);

        dispatcher.dispatchDue();

        assertThat(receiver.deliveries).hasSize(2).allSatisfy(delivery -> assertThat(ReceiverVerification.verify(
                ReceiverVerification.SECRET, delivery.signature(), delivery.rawBody(),
                Instant.now().getEpochSecond())).isTrue());
        assertThat(ReceiverVerification.timestamp(receiver.deliveries.get(1).signature()))
                .isGreaterThan(ReceiverVerification.timestamp(receiver.deliveries.get(0).signature()));
    }

    @ParameterizedTest
    @ValueSource(ints = {301, 400, 500})
    void aNonSuccessAnswerSchedulesARetry(int httpStatus) {
        UUID event = newEvent();
        receiver.status = httpStatus;

        dispatcher.dispatchDue();

        assertThat(column(event, "status")).isEqualTo("PENDING");
        assertThat(column(event, "attempts")).isEqualTo("1");
        assertThat(secondsUntilRetry(event)).isBetween(1.0, 2.5);
    }

    @Test
    void aSlowReceiverCountsAsAFailure() {
        UUID event = newEvent();
        receiver.delayMillis = 3_000;

        dispatcher.dispatchDue();

        assertThat(column(event, "attempts")).isEqualTo("1");
        assertThat(column(event, "status")).isEqualTo("PENDING");
    }

    @Test
    void retriesBackOffThenDeadLetterAfterTheFifthFailure() throws Exception {
        UUID event = newEvent();
        receiver.status = 503;

        for (int attempt = 1; attempt <= 4; attempt++) {
            dispatcher.dispatchDue();
            assertThat(column(event, "attempts")).isEqualTo(String.valueOf(attempt));
            double delay = Math.pow(2, attempt);
            assertThat(secondsUntilRetry(event)).isBetween(delay - 1, delay + 0.5);

            dispatcher.dispatchDue(); // not due yet
            assertThat(receiver.deliveries).hasSize(attempt);
            makeDue(event);
        }
        dispatcher.dispatchDue();

        assertThat(column(event, "status")).isEqualTo("DEAD_LETTER");
        assertThat(column(event, "attempts")).isEqualTo("5");
        assertThat(column(event, "next_retry_at")).isNull();
        makeDue(event);
        dispatcher.dispatchDue();
        assertThat(receiver.deliveries).hasSize(5)
                .extracting(StubReceiver.Delivery::eventId).containsOnly("evt_" + event);

        mvc.perform(get("/v1/webhook-events").param("status", "dead_letter"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value("evt_" + event))
                .andExpect(jsonPath("$.data[0].status").value("dead_letter"))
                .andExpect(jsonPath("$.data[0].attempts").value(5))
                .andExpect(jsonPath("$.data[0].payload.id").value("evt_" + event));
        mvc.perform(get("/v1/webhook-events").param("status", "delivered"))
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    void anUnknownStatusFilterIs400() throws Exception {
        mvc.perform(get("/v1/webhook-events").param("status", "lost"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_request"));
    }

    /** What is left behind if the process dies between claiming an event and recording the result. */
    @Test
    void anEventWhoseDeliveryWasNeverRecordedIsSentAgainAfterTheLease() {
        UUID event = newEvent();
        dispatcher.dispatchDue();
        jdbc.sql("""
                UPDATE webhook_events SET status = 'PENDING', next_retry_at = now() + interval '30 seconds'
                WHERE id = :id
                """)
                .param("id", event)
                .update();

        dispatcher.dispatchDue();
        assertThat(receiver.deliveries).hasSize(1); // still leased

        makeDue(event);
        dispatcher.dispatchDue();
        assertThat(receiver.deliveries).hasSize(2)
                .extracting(StubReceiver.Delivery::eventId).containsOnly("evt_" + event);
        assertThat(column(event, "status")).isEqualTo("DELIVERED");
    }

    @Test
    void dispatchersRunningTogetherDoNotSendAnEventTwice() {
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            expected.add("evt_" + newEvent());
        }
        receiver.delayMillis = 20;

        CompletableFuture.allOf(IntStream.range(0, 4)
                .mapToObj(i -> CompletableFuture.runAsync(dispatcher::dispatchDue))
                .toArray(CompletableFuture[]::new)).join();

        assertThat(receiver.deliveries).extracting(StubReceiver.Delivery::eventId)
                .containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    void backoffDoublesAndStaysWithinTheJitterRange() {
        for (int attempts = 1; attempts <= 4; attempts++) {
            long base = (1L << attempts) * 1000;
            for (int i = 0; i < 200; i++) {
                assertThat(WebhookDispatcher.backoff(attempts).toMillis()).isBetween(base, base + 500);
            }
        }
    }

    private UUID newEvent() {
        UUID merchant = LedgerFixtures.account(jdbc, "MERCHANT");
        ledger.charge(UUID.randomUUID().toString(), "0".repeat(64),
                LedgerFixtures.account(jdbc, "CUSTOMER"), merchant, 10, "inr", Map.of()).orElseThrow();
        return jdbc.sql("SELECT id FROM webhook_events WHERE payload -> 'data' ->> 'destination_account' = :account")
                .param("account", "acc_" + merchant)
                .query(UUID.class)
                .single();
    }

    private String column(UUID event, String name) {
        return jdbc.sql("SELECT CAST(" + name + " AS text) AS value FROM webhook_events WHERE id = :id")
                .param("id", event)
                .query((rs, rowNum) -> Optional.ofNullable(rs.getString("value")))
                .single()
                .orElse(null);
    }

    private double secondsUntilRetry(UUID event) {
        return jdbc.sql("""
                SELECT EXTRACT(EPOCH FROM (next_retry_at - clock_timestamp())) FROM webhook_events WHERE id = :id
                """)
                .param("id", event)
                .query(Double.class)
                .single();
    }

    private void makeDue(UUID event) {
        jdbc.sql("UPDATE webhook_events SET next_retry_at = now() WHERE id = :id").param("id", event).update();
    }
}
