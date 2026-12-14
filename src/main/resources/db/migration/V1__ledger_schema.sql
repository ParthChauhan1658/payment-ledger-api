CREATE TABLE accounts (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name VARCHAR(100) NOT NULL,
    type VARCHAR(20) NOT NULL,   -- CUSTOMER, MERCHANT, CLEARING
    created_at TIMESTAMPTZ DEFAULT now()
);

CREATE TABLE transactions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    idempotency_key VARCHAR(255) UNIQUE NOT NULL,
    status VARCHAR(20) NOT NULL,   -- PENDING, SUCCEEDED, FAILED
    amount BIGINT NOT NULL,        -- paise/cents, never float
    currency CHAR(3) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,   -- SHA-256 of request body
    created_at TIMESTAMPTZ DEFAULT now()
);

CREATE TABLE journal_entries (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    transaction_id UUID NOT NULL REFERENCES transactions(id),
    account_id UUID NOT NULL REFERENCES accounts(id),
    entry_type VARCHAR(6) NOT NULL CHECK (entry_type IN ('DEBIT','CREDIT')),
    amount BIGINT NOT NULL,
    created_at TIMESTAMPTZ DEFAULT now()
);
-- append-only: no UPDATE/DELETE grants on this table in prod, only INSERT

-- Balances are derived by scanning an account's entries.
CREATE INDEX idx_journal_entries_account_id ON journal_entries (account_id);
CREATE INDEX idx_journal_entries_transaction_id ON journal_entries (transaction_id);
