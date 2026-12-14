package com.paymentledger.webhook;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paymentledger.api.PublicId;
import com.paymentledger.ledger.Transaction;

/**
 * Transactional outbox: the event is written by the same database transaction as the charge, so
 * there is never a charge without its event, nor an event for a charge that rolled back.
 */
@Component
public class WebhookOutbox {

    public static final String CHARGE_SUCCEEDED = "charge.succeeded";

    private final JdbcClient jdbc;
    private final ObjectMapper objectMapper;

    public WebhookOutbox(JdbcClient jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void chargeSucceeded(Transaction transaction, UUID sourceAccountId, UUID destinationAccountId) {
        UUID eventId = UUID.randomUUID();

        Map<String, Object> charge = new LinkedHashMap<>();
        charge.put("id", PublicId.TRANSACTION.format(transaction.id()));
        charge.put("status", "succeeded");
        charge.put("amount", transaction.amount());
        charge.put("currency", transaction.currency());
        charge.put("source_account", PublicId.ACCOUNT.format(sourceAccountId));
        charge.put("destination_account", PublicId.ACCOUNT.format(destinationAccountId));
        charge.put("metadata", transaction.metadata());

        // The id is inside the payload so receivers can discard a repeated delivery.
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("id", PublicId.EVENT.format(eventId));
        event.put("type", CHARGE_SUCCEEDED);
        event.put("created_at", Instant.now().toString());
        event.put("data", charge);

        jdbc.sql("INSERT INTO webhook_events (id, event_type, payload) VALUES (:id, :type, CAST(:payload AS jsonb))")
                .param("id", eventId)
                .param("type", CHARGE_SUCCEEDED)
                .param("payload", toJson(event))
                .update();
    }

    private String toJson(Map<String, Object> event) {
        try {
            return objectMapper.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("webhook event must serialize", e);
        }
    }
}
