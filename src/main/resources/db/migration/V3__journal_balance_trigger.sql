-- Database-level backstop for the core invariant: for every transaction_id, debits = credits.
-- LedgerService is what keeps it true; this rejects anything that gets past the application,
-- including hand-written SQL.
CREATE FUNCTION assert_transaction_balanced(checked_id UUID) RETURNS void
LANGUAGE plpgsql AS $$
DECLARE
    difference NUMERIC;
BEGIN
    SELECT COALESCE(SUM(CASE entry_type WHEN 'DEBIT' THEN amount ELSE -amount END), 0)
      INTO difference
      FROM journal_entries
     WHERE transaction_id = checked_id;

    IF difference <> 0 THEN
        RAISE EXCEPTION 'unbalanced journal for transaction %: debits minus credits = %', checked_id, difference
            USING ERRCODE = 'check_violation', CONSTRAINT = 'journal_entries_balanced';
    END IF;
END;
$$;

CREATE FUNCTION check_journal_balance() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP IN ('INSERT', 'UPDATE') THEN
        PERFORM assert_transaction_balanced(NEW.transaction_id);
    END IF;
    IF TG_OP IN ('UPDATE', 'DELETE') THEN
        PERFORM assert_transaction_balanced(OLD.transaction_id);
    END IF;
    RETURN NULL;
END;
$$;

-- Deferred to commit time, so the two legs may be written by separate statements.
CREATE CONSTRAINT TRIGGER journal_entries_balanced
    AFTER INSERT OR UPDATE OR DELETE ON journal_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_journal_balance();
