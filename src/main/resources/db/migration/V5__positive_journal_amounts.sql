-- The balance trigger only compares the two sides, so a pair of negative (or zero) legs would pass it.
ALTER TABLE journal_entries ADD CONSTRAINT journal_entries_amount_positive CHECK (amount > 0);
