package com.paymentledger.webhook;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class WebhookEventQueries {

    static final int PAGE_SIZE = 100;

    private final JdbcClient jdbc;

    public WebhookEventQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The newest events first, at most {@value #PAGE_SIZE}; {@code status} null means any. */
    public List<WebhookEvent> list(String status) {
        return jdbc.sql("""
                SELECT id, event_type, payload::text AS payload, status, attempts, next_retry_at, created_at
                FROM webhook_events
                WHERE CAST(:status AS varchar) IS NULL OR status = :status
                ORDER BY created_at DESC
                LIMIT :limit
                """)
                .param("status", status)
                .param("limit", PAGE_SIZE)
                .query(this::toEvent)
                .list();
    }

    private WebhookEvent toEvent(ResultSet rs, int rowNum) throws SQLException {
        return new WebhookEvent(
                rs.getObject("id", UUID.class),
                rs.getString("event_type"),
                rs.getString("payload"),
                rs.getString("status"),
                rs.getInt("attempts"),
                instant(rs, "next_retry_at"),
                instant(rs, "created_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
