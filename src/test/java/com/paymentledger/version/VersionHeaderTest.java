package com.paymentledger.version;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

import com.paymentledger.LedgerFixtures;

/** The resolution order as seen over HTTP, including that the settings bind from configuration. */
@SpringBootTest(properties = {
        "ledger.api.versions=2025-01-15,2026-03-01,2026-12-10",
        "ledger.api.clients[0].id=acme_web",
        "ledger.api.clients[0].version=2026-03-01"
})
@AutoConfigureMockMvc
class VersionHeaderTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Test
    void theResponseNamesTheVersionThatWasApplied() throws Exception {
        String url = "/v1/accounts/acc_" + LedgerFixtures.account(jdbc, "MERCHANT") + "/balance";

        mvc.perform(get(url))
                .andExpect(header().string("Stripe-Version", "2026-12-10"));
        mvc.perform(get(url).header("Client-Id", "acme_web"))
                .andExpect(header().string("Stripe-Version", "2026-03-01"));
        mvc.perform(get(url).header("Client-Id", "acme_web").header("Stripe-Version", "2025-01-15"))
                .andExpect(header().string("Stripe-Version", "2025-01-15"));
    }

    @Test
    void errorResponsesCarryTheVersionToo() throws Exception {
        mvc.perform(get("/v1/accounts/acc_" + UUID.randomUUID() + "/balance"))
                .andExpect(status().isNotFound())
                .andExpect(header().string("Stripe-Version", "2026-12-10"));
    }

    @Test
    void aChargeWithAnUnreleasedVersionIsRefusedBeforeAnythingIsWritten() throws Exception {
        String key = UUID.randomUUID().toString();
        String body = """
                {"amount": 10, "currency": "inr", "source_account": "acc_%s", "destination_account": "acc_%s"}
                """.formatted(LedgerFixtures.account(jdbc, "CUSTOMER"), LedgerFixtures.account(jdbc, "MERCHANT"));

        mvc.perform(post("/v1/charges")
                        .header("Idempotency-Key", key)
                        .header("Stripe-Version", "2026-06-01")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_version"));

        assertThat(jdbc.sql("SELECT count(*) FROM transactions WHERE idempotency_key = :key")
                .param("key", key)
                .query(Long.class)
                .single()).isZero();
    }
}
