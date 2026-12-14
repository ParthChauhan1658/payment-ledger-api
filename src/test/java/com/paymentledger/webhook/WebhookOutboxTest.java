package com.paymentledger.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paymentledger.LedgerFixtures;
import com.paymentledger.ledger.LedgerService;
import com.paymentledger.ledger.Transaction;

/** The charge and its event commit together or not at all. */
@SpringBootTest
class WebhookOutboxTest {

    @Autowired
    LedgerService ledger;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    PlatformTransactionManager transactionManager;

    @MockitoSpyBean
    WebhookOutbox outbox;

    UUID customer;
    UUID merchant;
    String key;

    @BeforeEach
    void setUp() {
        customer = LedgerFixtures.account(jdbc, "CUSTOMER");
        merchant = LedgerFixtures.account(jdbc, "MERCHANT");
        key = UUID.randomUUID().toString();
    }

    @Test
    void aChargeRecordsOnePendingEventCarryingItsOwnId() throws Exception {
        Transaction charge = charge().orElseThrow();

        List<Map<String, Object>> events = jdbc.sql("""
                SELECT 'evt_' || id AS id, event_type, status, attempts, payload::text AS payload
                FROM webhook_events WHERE payload -> 'data' ->> 'id' = :charge
                """)
                .param("charge", "txn_" + charge.id())
                .query()
                .listOfRows();
        assertThat(events).hasSize(1);
        assertThat(events.get(0))
                .containsEntry("event_type", "charge.succeeded")
                .containsEntry("status", "PENDING")
                .containsEntry("attempts", 0);
        JsonNode payload = objectMapper.readTree((String) events.get(0).get("payload"));
        assertThat(payload.path("id").asText()).isEqualTo(events.get(0).get("id"));
        assertThat(payload.path("data").path("amount").asLong()).isEqualTo(250);
        assertThat(payload.path("data").path("source_account").asText()).isEqualTo("acc_" + customer);
        assertThat(payload.path("data").path("destination_account").asText()).isEqualTo("acc_" + merchant);
        assertThat(payload.path("data").path("metadata").path("order_id").asText()).isEqualTo("ord_1");
    }

    @Test
    void repeatingAChargeRecordsNoSecondEvent() {
        charge().orElseThrow();

        assertThat(charge()).isEmpty();
        assertThat(eventCount()).isEqualTo(1);
    }

    @Test
    void aRolledBackChargeLeavesNoEvent() {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            charge().orElseThrow();
            assertThat(eventCount()).isEqualTo(1); // written, not yet committed
            tx.setRollbackOnly();
        });

        assertThat(eventCount()).isZero();
    }

    @Test
    void ifTheEventCannotBeWrittenTheChargeDoesNotHappen() {
        doAnswer(invocation -> {
            throw new IllegalStateException("outbox unavailable");
        }).when(AopTestUtils.<WebhookOutbox>getUltimateTargetObject(outbox)) // behind the transaction proxy
                .chargeSucceeded(any(), any(), any());

        assertThatThrownBy(this::charge).hasMessage("outbox unavailable");

        assertThat(ledger.findByIdempotencyKey(key)).isEmpty();
        assertThat(ledger.getBalance(merchant).balance()).isZero();
    }

    private Optional<Transaction> charge() {
        return ledger.charge(key, "0".repeat(64), customer, merchant, 250, "inr", Map.of("order_id", "ord_1"));
    }

    private long eventCount() {
        return jdbc.sql("SELECT COUNT(*) FROM webhook_events WHERE payload -> 'data' ->> 'destination_account' = :account")
                .param("account", "acc_" + merchant)
                .query(Long.class)
                .single();
    }
}
