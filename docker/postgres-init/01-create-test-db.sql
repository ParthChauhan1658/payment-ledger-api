-- Tests write to their own database so they never touch development data.
CREATE DATABASE ledger_test OWNER ledger;
