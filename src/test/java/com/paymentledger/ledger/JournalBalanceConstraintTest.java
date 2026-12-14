package com.paymentledger.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.paymentledger.LedgerFixtures;

/**
 * Proves the database rejects an unbalanced journal by itself. Everything here is raw SQL over
 * JDBC; {@link LedgerService} is deliberately not involved.
 */
@SpringBootTest
class JournalBalanceConstraintTest {

    private static final String CHECK_VIOLATION = "23514";

    @Autowired
    DataSource dataSource;

    @Autowired
    JdbcClient jdbc;

    UUID customer;
    UUID merchant;
    UUID transaction;

    @BeforeEach
    void setUp() {
        customer = LedgerFixtures.account(jdbc, "CUSTOMER");
        merchant = LedgerFixtures.account(jdbc, "MERCHANT");
        transaction = LedgerFixtures.transaction(jdbc, 100, "inr");
    }

    @Test
    void singleUnbalancedInsertIsRejected() {
        assertThatThrownBy(() -> {
            try (Connection connection = dataSource.getConnection()) {
                insert(connection, customer, "DEBIT", 100); // autocommit: commits immediately
            }
        })
                .isInstanceOfSatisfying(SQLException.class,
                        e -> assertThat(e.getSQLState()).isEqualTo(CHECK_VIOLATION))
                .hasMessageContaining("unbalanced journal");

        assertThat(entryCount()).isZero();
    }

    @Test
    void unequalLegsAreRejectedAtCommitAndNotBefore() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                // Both inserts succeed: the check is deferred.
                insert(connection, customer, "DEBIT", 100);
                insert(connection, merchant, "CREDIT", 99);

                assertThatThrownBy(connection::commit)
                        .isInstanceOfSatisfying(SQLException.class,
                                e -> assertThat(e.getSQLState()).isEqualTo(CHECK_VIOLATION));
            } finally {
                connection.rollback();
                connection.setAutoCommit(true);
            }
        }
        assertThat(entryCount()).isZero();
    }

    @Test
    void balancedLegsWrittenByTwoStatementsAreAccepted() throws SQLException {
        insertBalancedPair();

        assertThat(entryCount()).isEqualTo(2);
    }

    @Test
    void extraLegOnACommittedTransactionIsRejected() throws SQLException {
        insertBalancedPair();

        assertRejected("""
                INSERT INTO journal_entries (transaction_id, account_id, entry_type, amount)
                SELECT transaction_id, account_id, entry_type, amount FROM journal_entries
                WHERE transaction_id = ? AND entry_type = 'CREDIT'
                """);
        assertThat(entryCount()).isEqualTo(2);
    }

    /** Balanced as far as the trigger can tell, so only the CHECK constraint can stop these. */
    @ParameterizedTest
    @ValueSource(longs = {-100, 0})
    void balancedLegsThatAreNotPositiveAreRejected(long amount) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            assertThatThrownBy(() -> insert(connection, customer, "DEBIT", amount))
                    .isInstanceOfSatisfying(SQLException.class,
                            e -> assertThat(e.getSQLState()).isEqualTo(CHECK_VIOLATION))
                    .hasMessageContaining("journal_entries_amount_positive");
        }
        assertThat(entryCount()).isZero();
    }

    @Test
    void updatingOneLegIsRejected() throws SQLException {
        insertBalancedPair();

        assertRejected("UPDATE journal_entries SET amount = 1 WHERE transaction_id = ? AND entry_type = 'DEBIT'");
    }

    @Test
    void deletingOneLegIsRejected() throws SQLException {
        insertBalancedPair();

        assertRejected("DELETE FROM journal_entries WHERE transaction_id = ? AND entry_type = 'DEBIT'");
        assertThat(entryCount()).isEqualTo(2);
    }

    private void insertBalancedPair() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            insert(connection, customer, "DEBIT", 100);
            insert(connection, merchant, "CREDIT", 100);
            connection.commit();
            connection.setAutoCommit(true);
        }
    }

    private void insert(Connection connection, UUID account, String type, long amount) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO journal_entries (transaction_id, account_id, entry_type, amount) VALUES (?, ?, ?, ?)")) {
            statement.setObject(1, transaction);
            statement.setObject(2, account);
            statement.setString(3, type);
            statement.setLong(4, amount);
            statement.executeUpdate();
        }
    }

    private void assertRejected(String sql) {
        assertThatThrownBy(() -> {
            try (Connection connection = dataSource.getConnection();
                    PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setObject(1, transaction);
                statement.executeUpdate();
            }
        }).isInstanceOfSatisfying(SQLException.class,
                e -> assertThat(e.getSQLState()).isEqualTo(CHECK_VIOLATION));
    }

    private long entryCount() {
        return jdbc.sql("SELECT COUNT(*) FROM journal_entries WHERE transaction_id = :id")
                .param("id", transaction)
                .query(Long.class)
                .single();
    }
}
