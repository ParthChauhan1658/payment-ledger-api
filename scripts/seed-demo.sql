-- Demo data for trying the balance endpoint by hand. Safe to run more than once.
INSERT INTO accounts (id, name, type, currency) VALUES
    ('11111111-1111-1111-1111-111111111111', 'Demo customer', 'CUSTOMER', 'inr'),
    ('22222222-2222-2222-2222-222222222222', 'Demo merchant', 'MERCHANT', 'inr')
ON CONFLICT (id) DO NOTHING;

WITH demo AS (
    INSERT INTO transactions (id, idempotency_key, status, amount, currency, request_hash)
    VALUES ('33333333-3333-3333-3333-333333333333', 'demo-seed', 'SUCCEEDED', 50000, 'inr', repeat('0', 64))
    ON CONFLICT DO NOTHING
    RETURNING id
)
INSERT INTO journal_entries (transaction_id, account_id, entry_type, amount)
SELECT demo.id, leg.account_id::uuid, leg.entry_type, 50000
FROM demo
CROSS JOIN (VALUES
    ('11111111-1111-1111-1111-111111111111', 'DEBIT'),
    ('22222222-2222-2222-2222-222222222222', 'CREDIT')
) AS leg (account_id, entry_type);
