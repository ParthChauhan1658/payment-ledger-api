package com.paymentledger;

import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;

/** Creates rows with fresh random ids, so tests do not depend on an empty database. */
public final class LedgerFixtures {

    private LedgerFixtures() {
    }

    public static UUID account(JdbcClient jdbc, String type) {
        return account(jdbc, type, "inr");
    }

    public static UUID account(JdbcClient jdbc, String type, String currency) {
        return jdbc.sql("INSERT INTO accounts (name, type, currency) VALUES (:name, :type, :currency) RETURNING id")
                .param("name", "test " + type.toLowerCase())
                .param("type", type)
                .param("currency", currency)
                .query(UUID.class)
                .single();
    }

    public static UUID transaction(JdbcClient jdbc, long amount, String currency) {
        return jdbc.sql("""
                INSERT INTO transactions (idempotency_key, status, amount, currency, request_hash)
                VALUES (:key, 'SUCCEEDED', :amount, :currency, :hash)
                RETURNING id
                """)
                .param("key", UUID.randomUUID().toString())
                .param("amount", amount)
                .param("currency", currency)
                .param("hash", "0".repeat(64))
                .query(UUID.class)
                .single();
    }
}
