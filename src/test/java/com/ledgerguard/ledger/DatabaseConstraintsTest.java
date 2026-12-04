package com.ledgerguard.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerguard.IntegrationTestBase;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The database rules hold on their own, without the application code: raw SQL that breaks a rule is
 * rejected. Each case runs in its own transaction, which is always rolled back. SET CONSTRAINTS ALL
 * IMMEDIATE fires the deferred "entry is balanced" check at that statement instead of at COMMIT.
 */
class DatabaseConstraintsTest extends IntegrationTestBase {

    @Autowired
    private TransactionTemplate tx;

    private void inRolledBackTransaction(Consumer<JdbcClient> work) {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            work.accept(jdbc);
        });
    }

    private void assertRejected(String messagePart, Consumer<JdbcClient> work) {
        assertThatThrownBy(() -> inRolledBackTransaction(work))
                .hasStackTraceContaining(messagePart);
    }

    private static long insertEntry(JdbcClient sql) {
        return sql.sql("INSERT INTO journal_entries (kind) VALUES ('TRANSFER') RETURNING id").query(Long.class).single();
    }

    private static void insertPosting(JdbcClient sql, long entry, long account, long amount) {
        sql.sql("INSERT INTO postings (journal_entry_id, account_id, amount_paise) VALUES (:e, :a, :amt)")
                .param("e", entry).param("a", account).param("amt", amount).update();
    }

    @Test
    void customerBalanceCannotGoNegative_butFundingAccountCan() {
        long a = newAccount("a").id();
        long fundingId = ledger.fundingAccountId();

        assertRejected("customer_balance_non_negative", sql ->
                sql.sql("UPDATE accounts SET balance_paise = -1 WHERE id = :id").param("id", a).update());

        inRolledBackTransaction(sql -> {
            int updated = sql.sql("UPDATE accounts SET balance_paise = balance_paise - 1 WHERE id = :id")
                    .param("id", fundingId).update();
            assertThat(updated).isEqualTo(1);
        });
    }

    @Test
    void postingAmountZeroIsRejected() {
        long a = newAccount("a").id();
        assertRejected("postings_amount_paise_check", sql -> insertPosting(sql, insertEntry(sql), a, 0));
    }

    @Test
    void postingToUnknownAccountIsRejected() {
        assertRejected("postings_account_id_fkey", sql -> insertPosting(sql, insertEntry(sql), 999_999_999L, 100));
    }

    @Test
    void sameAccountTwiceInOneEntryIsRejected() {
        long a = newAccount("a").id();
        assertRejected("postings_one_per_account_per_entry", sql -> {
            long entry = insertEntry(sql);
            insertPosting(sql, entry, a, 100);
            insertPosting(sql, entry, a, -100);
        });
    }

    @Test
    void unbalancedEntryIsRejected() {
        long a = newAccount("a").id();
        long b = newAccount("b").id();
        assertRejected("2 postings summing to 1 paise", sql -> {
            long entry = insertEntry(sql);
            insertPosting(sql, entry, a, -100);
            insertPosting(sql, entry, b, 101);
            sql.sql("SET CONSTRAINTS ALL IMMEDIATE").update();
        });
    }

    @Test
    void entryWithOneOrNoPostingsIsRejected() {
        long a = newAccount("a").id();
        assertRejected("1 postings summing to 100 paise", sql -> {
            insertPosting(sql, insertEntry(sql), a, 100);
            sql.sql("SET CONSTRAINTS ALL IMMEDIATE").update();
        });
        assertRejected("0 postings summing to 0 paise", sql -> {
            insertEntry(sql);
            sql.sql("SET CONSTRAINTS ALL IMMEDIATE").update();
        });
    }

    @Test
    void balancedEntryIsAccepted() {
        long a = newAccount("a").id();
        long b = newAccount("b").id();
        inRolledBackTransaction(sql -> {
            long entry = insertEntry(sql);
            insertPosting(sql, entry, a, -100);
            insertPosting(sql, entry, b, 100);
            sql.sql("SET CONSTRAINTS ALL IMMEDIATE").update();
        });
    }

    @Test
    void postingsAndJournalEntriesAreAppendOnly() {
        long a = fundedAccount("a", 1_000);
        long entry = jdbc.sql("SELECT journal_entry_id FROM postings WHERE account_id = :a").param("a", a)
                .query(Long.class).single();

        assertRejected("postings is append-only: UPDATE", sql ->
                sql.sql("UPDATE postings SET amount_paise = 1 WHERE journal_entry_id = :e").param("e", entry).update());
        assertRejected("postings is append-only: DELETE", sql ->
                sql.sql("DELETE FROM postings WHERE journal_entry_id = :e").param("e", entry).update());
        assertRejected("postings is append-only: TRUNCATE", sql ->
                sql.sql("TRUNCATE postings").update());
        assertRejected("journal_entries is append-only: UPDATE", sql ->
                sql.sql("UPDATE journal_entries SET kind = 'FUNDING' WHERE id = :e").param("e", entry).update());
        assertRejected("journal_entries is append-only: DELETE", sql ->
                sql.sql("DELETE FROM journal_entries WHERE id = :e").param("e", entry).update());
    }

    @Test
    void currencyOtherThanInrIsRejected() {
        assertRejected("accounts_currency_check", sql ->
                sql.sql("INSERT INTO accounts (name, type, currency) VALUES ('usd', 'CUSTOMER', 'USD')").update());
    }
}
