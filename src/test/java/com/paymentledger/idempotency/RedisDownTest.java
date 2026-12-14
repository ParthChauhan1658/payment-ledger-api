package com.paymentledger.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
import com.paymentledger.ledger.LedgerService;

/** The application pointed at a port where no Redis is listening. */
@SpringBootTest(properties = "spring.data.redis.port=1")
@AutoConfigureMockMvc
class RedisDownTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    LedgerService ledger;

    @Test
    void chargesStillHappenExactlyOnce() throws Exception {
        UUID customer = LedgerFixtures.account(jdbc, "CUSTOMER");
        UUID merchant = LedgerFixtures.account(jdbc, "MERCHANT");
        String key = UUID.randomUUID().toString();
        String body = """
                {"amount": 400, "currency": "inr", "source_account": "acc_%s", "destination_account": "acc_%s"}
                """.formatted(customer, merchant);

        String first = send(key, body);
        String second = send(key, body);

        assertThat(second).isEqualTo(first);
        assertThat(ledger.getBalance(merchant).balance()).isEqualTo(400);
    }

    private String send(String key, String body) throws Exception {
        return mvc.perform(post("/v1/charges")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
    }
}
