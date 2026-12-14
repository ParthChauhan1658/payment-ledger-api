-- Every account holds exactly one currency, stored as a lowercase ISO 4217 code.
-- Accounts that existed before this column are INR; the default is dropped so new rows must say.
ALTER TABLE accounts ADD COLUMN currency CHAR(3) NOT NULL DEFAULT 'inr';
ALTER TABLE accounts ALTER COLUMN currency DROP DEFAULT;
ALTER TABLE accounts ADD CONSTRAINT accounts_currency_format CHECK (currency ~ '^[a-z]{3}$');
