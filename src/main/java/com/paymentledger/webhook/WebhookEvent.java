package com.paymentledger.webhook;

import java.time.Instant;
import java.util.UUID;

/** A row of {@code webhook_events}; {@code payload} is JSON text. */
public record WebhookEvent(UUID id, String type, String payload, String status, int attempts,
        Instant nextRetryAt, Instant createdAt) {
}
