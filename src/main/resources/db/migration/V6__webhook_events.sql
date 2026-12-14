CREATE TABLE webhook_events (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    event_type VARCHAR(50) NOT NULL,
    payload JSONB NOT NULL,
    status VARCHAR(20) DEFAULT 'PENDING',   -- PENDING, DELIVERED, DEAD_LETTER
    attempts INT DEFAULT 0,
    next_retry_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ DEFAULT now()
);

-- The dispatcher only ever looks for pending events, oldest first.
CREATE INDEX idx_webhook_events_pending ON webhook_events (created_at) WHERE status = 'PENDING';
