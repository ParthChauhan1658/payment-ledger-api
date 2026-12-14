package com.paymentledger.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.paymentledger.LedgerFixtures;
import com.paymentledger.ledger.LedgerService;

/** The scheduler delivers on its own: nothing here calls the dispatcher. */
@SpringBootTest
@DirtiesContext // stops the fast poller before other tests run
class ScheduledDeliveryTest {

    static final StubReceiver receiver = new StubReceiver();

    @DynamicPropertySource
    static void webhook(DynamicPropertyRegistry registry) {
        registry.add("ledger.webhook.url", receiver::url);
        registry.add("ledger.webhook.secret", () -> ReceiverVerification.SECRET);
        registry.add("ledger.webhook.poll-interval", () -> "100ms");
    }

    @Autowired
    LedgerService ledger;

    @Autowired
    JdbcClient jdbc;

    @Test
    void aChargeIsAnnouncedToTheConfiguredUrl() throws InterruptedException {
        jdbc.sql("DELETE FROM webhook_events").update(); // test database only: no backlog ahead of ours
        String chargeId = "txn_" + ledger.charge(UUID.randomUUID().toString(), "0".repeat(64),
                LedgerFixtures.account(jdbc, "CUSTOMER"), LedgerFixtures.account(jdbc, "MERCHANT"),
                10, "inr", Map.of()).orElseThrow().id();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (receiver.deliveries.stream().noneMatch(delivery -> delivery.body().contains(chargeId))) {
            assertThat(System.nanoTime()).as("no delivery for %s", chargeId).isLessThan(deadline);
            Thread.sleep(50);
        }
    }
}
