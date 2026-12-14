package com.paymentledger.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.paymentledger.LedgerFixtures;

/**
 * Runs against real Postgres. Deliberately not {@code @Transactional}: commits and rollbacks
 * must really happen for these assertions to mean anything.
 */
@SpringBootTest
class LedgerServiceTest {

    @Autowired
    LedgerService ledger;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PlatformTransactionManager transactionManager;

    TransactionTemplate tx;
    UUID customer;
    UUID merchant;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        customer = LedgerFixtures.account(jdbc, "CUSTOMER");
        merchant = LedgerFixtures.account(jdbc, "MERCHANT");
    }

    @Test
    void newAccountHasZeroBalanceInItsOwnCurrency() {
        assertThat(ledger.getBalance(customer)).isEqualTo(new AccountBalance(customer, 0, "inr"));
    }

    @Test
    void unknownAccountIsRejected() {
        assertThatThrownBy(() -> ledger.getBalance(UUID.randomUUID()))
                .isInstanceOf(AccountNotFoundException.class);
    }

    @Test
    void transferWritesOneDebitAndOneCreditOfEqualAmount() {
        UUID transaction = post(customer, merchant, 50_000, "inr");

        assertThat(jdbc.sql("""
                SELECT entry_type || ' ' || account_id || ' ' || amount
                FROM journal_entries WHERE transaction_id = :id
                """)
                .param("id", transaction)
                .query(String.class)
                .list())
                .containsExactlyInAnyOrder("DEBIT " + customer + " 50000", "CREDIT " + merchant + " 50000");
    }

    @Test
    void balanceIsCreditsMinusDebitsAndTheLedgerNetsToZero() {
        post(customer, merchant, 50_000, "inr");
        post(customer, merchant, 2_500, "inr");
        post(merchant, customer, 1_000, "inr");

        assertThat(ledger.getBalance(merchant).balance()).isEqualTo(51_500);
        assertThat(ledger.getBalance(customer).balance()).isEqualTo(-51_500);
    }

    @Test
    void balanceReportsTheAccountsCurrency() {
        UUID dollars = LedgerFixtures.account(jdbc, "MERCHANT", "usd");

        assertThat(ledger.getBalance(dollars).currency()).isEqualTo("usd");
    }

    @Test
    void transferIsRejectedWhenEitherAccountHoldsAnotherCurrency() {
        UUID dollars = LedgerFixtures.account(jdbc, "MERCHANT", "usd");

        assertThatThrownBy(() -> post(customer, dollars, 100, "inr"))
                .isInstanceOf(CurrencyMismatchException.class);
        assertThatThrownBy(() -> post(dollars, merchant, 100, "inr"))
                .isInstanceOf(CurrencyMismatchException.class);
        assertThatThrownBy(() -> post(customer, merchant, 100, "usd"))
                .isInstanceOf(CurrencyMismatchException.class);
        assertThat(entryCount(customer)).isZero();
        assertThat(entryCount(merchant)).isZero();
        assertThat(entryCount(dollars)).isZero();
    }

    @Test
    void failureAfterPostingRollsBackBothEntries() {
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            UUID transaction = LedgerFixtures.transaction(jdbc, 900, "inr");
            ledger.recordTransfer(transaction, customer, merchant, 900, "inr");
            throw new IllegalStateException("simulated crash before commit");
        })).hasMessage("simulated crash before commit");

        assertThat(entryCount(customer)).isZero();
        assertThat(entryCount(merchant)).isZero();
    }

    @Test
    void unknownDestinationLeavesNoDebitBehind() {
        assertThatThrownBy(() -> post(customer, UUID.randomUUID(), 900, "inr"))
                .isInstanceOf(AccountNotFoundException.class);

        assertThat(entryCount(customer)).isZero();
    }

    @Test
    void transferOutsideADatabaseTransactionIsRefused() {
        UUID transaction = LedgerFixtures.transaction(jdbc, 900, "inr");

        assertThatThrownBy(() -> ledger.recordTransfer(transaction, customer, merchant, 900, "inr"))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(entryCount(customer)).isZero();
    }

    @Test
    void nonPositiveAmountsAreRejected() {
        assertThatThrownBy(() -> post(customer, merchant, 0, "inr"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> post(customer, merchant, -5, "inr"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(entryCount(customer)).isZero();
    }

    @Test
    void transferToTheSameAccountIsRejected() {
        assertThatThrownBy(() -> post(customer, customer, 100, "inr"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(entryCount(customer)).isZero();
    }

    private UUID post(UUID source, UUID destination, long amount, String currency) {
        return tx.execute(status -> {
            UUID transaction = LedgerFixtures.transaction(jdbc, amount, currency);
            ledger.recordTransfer(transaction, source, destination, amount, currency);
            return transaction;
        });
    }

    private long entryCount(UUID account) {
        return jdbc.sql("SELECT COUNT(*) FROM journal_entries WHERE account_id = :id")
                .param("id", account)
                .query(Long.class)
                .single();
    }
}
