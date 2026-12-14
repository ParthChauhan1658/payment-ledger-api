package com.paymentledger.ledger;

import java.math.BigDecimal;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The only code that writes to {@code journal_entries}.
 *
 * <p>Invariant: for every transaction, the sum of its debits equals the sum of its credits.
 * Balances are never stored; they are always derived from the journal.
 */
@Service
public class LedgerService {

    private final JdbcClient jdbc;

    public LedgerService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Fails unless both accounts exist and hold {@code currency}. */
    public void requireAccountsInCurrency(UUID sourceAccountId, UUID destinationAccountId, String currency) {
        requireCurrency(sourceAccountId, currency);
        requireCurrency(destinationAccountId, currency);
    }

    private void requireCurrency(UUID accountId, String currency) {
        String accountCurrency = jdbc.sql("SELECT currency FROM accounts WHERE id = :id")
                .param("id", accountId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new AccountNotFoundException(accountId));
        if (!accountCurrency.equals(currency)) {
            throw new CurrencyMismatchException(accountId, accountCurrency, currency);
        }
    }

    /**
     * Posts one balanced pair: a debit on the source and a credit on the destination.
     *
     * <p>Must run inside the caller's database transaction, so the entries commit or roll back
     * together with the {@code transactions} row they belong to.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordTransfer(UUID transactionId, UUID sourceAccountId, UUID destinationAccountId,
            long amount, String currency) {
        if (amount <= 0) {
            throw new IllegalArgumentException("amount must be positive: " + amount);
        }
        if (sourceAccountId.equals(destinationAccountId)) {
            throw new IllegalArgumentException("source and destination accounts must differ");
        }
        requireAccountsInCurrency(sourceAccountId, destinationAccountId, currency);

        jdbc.sql("""
                INSERT INTO journal_entries (transaction_id, account_id, entry_type, amount)
                VALUES (:transactionId, :source, 'DEBIT', :amount),
                       (:transactionId, :destination, 'CREDIT', :amount)
                """)
                .param("transactionId", transactionId)
                .param("source", sourceAccountId)
                .param("destination", destinationAccountId)
                .param("amount", amount)
                .update();
    }

    /** Balance is {@code SUM(CREDIT) - SUM(DEBIT)} over the account's journal entries. */
    @Transactional(readOnly = true)
    public AccountBalance getBalance(UUID accountId) {
        return jdbc.sql("""
                SELECT a.currency,
                       COALESCE(SUM(CASE j.entry_type WHEN 'CREDIT' THEN j.amount ELSE -j.amount END), 0) AS balance
                FROM accounts a
                LEFT JOIN journal_entries j ON j.account_id = a.id
                WHERE a.id = :accountId
                GROUP BY a.id
                """)
                .param("accountId", accountId)
                .query((rs, rowNum) -> {
                    BigDecimal balance = rs.getBigDecimal("balance");
                    return new AccountBalance(accountId, balance.longValueExact(), rs.getString("currency"));
                })
                .optional()
                .orElseThrow(() -> new AccountNotFoundException(accountId));
    }
}
