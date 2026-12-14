package com.paymentledger.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.paymentledger.LedgerFixtures;
import com.paymentledger.ledger.LedgerService;

@SpringBootTest
@AutoConfigureMockMvc
class AccountControllerTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    LedgerService ledger;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Test
    void returnsTheDerivedBalance() throws Exception {
        UUID customer = LedgerFixtures.account(jdbc, "CUSTOMER");
        UUID merchant = LedgerFixtures.account(jdbc, "MERCHANT");
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> ledger.recordTransfer(
                LedgerFixtures.transaction(jdbc, 123_456, "inr"), customer, merchant, 123_456, "inr"));

        mvc.perform(get("/v1/accounts/{id}/balance", "acc_" + merchant))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {"account_id": "acc_%s", "balance": 123456, "currency": "inr"}
                        """.formatted(merchant), true));
    }

    @Test
    void unknownAccountIs404() throws Exception {
        mvc.perform(get("/v1/accounts/{id}/balance", "acc_" + UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(content().json("""
                        {"error": "account_not_found"}
                        """, true));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "not-an-id",
            "11111111-1111-1111-1111-111111111111",      // no prefix
            "txn_11111111-1111-1111-1111-111111111111",  // wrong prefix
            "acc_1-1-1-1-1",
            "acc_"})
    void malformedAccountIdIs400(String id) throws Exception {
        mvc.perform(get("/v1/accounts/{id}/balance", id))
                .andExpect(status().isBadRequest())
                .andExpect(content().json("""
                        {"error": "invalid_request"}
                        """, true));
    }
}
