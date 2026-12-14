package com.paymentledger.ledger;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paymentledger.webhook.WebhookOutbox;

/**
 * The only code that writes to {@code journal_entries}.
 *
 * <p>Invariant: for every transaction, the sum of its debits equals the sum of its credits.
 * Balances are never stored; they are always derived from the journal.
 */
@Service
public class LedgerService {

    private final JdbcClient jdbc;

    private final ObjectMapper objectMapper;

    private final WebhookOutbox outbox;

    public LedgerService(JdbcClient jdbc, ObjectMapper objectMapper, WebhookOutbox outbox) {
        this.outbox = outbox;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    /**
     * Moves {@code amount} from source to destination in one database transaction: the
     * {@code transactions} row (PENDING), its two journal entries, then SUCCEEDED and its webhook event.
     *
     * @return empty, having written nothing, if the idempotency key is already taken
     */
    @Transactional
    public Optional<Transaction> charge(String idempotencyKey, String requestHash, UUID sourceAccountId,
            UUID destinationAccountId, long amount, String currency, Map<String, String> metadata) {
        requireAccountsInCurrency(sourceAccountId, destinationAccountId, currency);

        // If another transaction holds this key uncommitted, Postgres waits here for its outcome.
        // RETURNING gives back metadata as jsonb stores it, so a first response matches its replays.
        Optional<Transaction> inserted = jdbc.sql("""
                INSERT INTO transactions (idempotency_key, status, amount, currency, request_hash, metadata)
                VALUES (:key, 'PENDING', :amount, :currency, :hash, CAST(:metadata AS jsonb))
                ON CONFLICT (idempotency_key) DO NOTHING
                RETURNING id, 'SUCCEEDED' AS status, amount, currency, request_hash, metadata
                """)
                .param("key", idempotencyKey)
                .param("amount", amount)
                .param("currency", currency)
                .param("hash", requestHash)
                .param("metadata", toJson(metadata))
                .query(this::toTransaction)
                .optional();
        if (inserted.isEmpty()) {
            return Optional.empty();
        }
        UUID id = inserted.get().id();
        recordTransfer(id, sourceAccountId, destinationAccountId, amount, currency);
        jdbc.sql("UPDATE transactions SET status = 'SUCCEEDED' WHERE id = :id")
                .param("id", id)
                .update();
        outbox.chargeSucceeded(inserted.get(), sourceAccountId, destinationAccountId);
        return inserted;
    }

    @Transactional(readOnly = true)
    public Optional<Transaction> findByIdempotencyKey(String idempotencyKey) {
        return jdbc.sql("""
                SELECT id, status, amount, currency, request_hash, metadata
                FROM transactions
                WHERE idempotency_key = :key
                """)
                .param("key", idempotencyKey)
                .query(this::toTransaction)
                .optional();
    }

    private Transaction toTransaction(ResultSet rs, int rowNum) throws SQLException {
        try {
            return new Transaction(
                    rs.getObject("id", UUID.class),
                    rs.getString("status"),
                    rs.getLong("amount"),
                    rs.getString("currency"),
                    rs.getString("request_hash"),
                    objectMapper.readValue(rs.getString("metadata"), new TypeReference<Map<String, String>>() {
                    }));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored metadata is not a map of strings", e);
        }
    }

    private String toJson(Map<String, String> metadata) {
        try {
            return objectMapper.writeValueAsString(metadata);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("a map of strings must serialize", e);
        }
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
