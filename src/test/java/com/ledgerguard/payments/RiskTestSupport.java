package com.ledgerguard.payments;

import com.ledgerguard.IntegrationTestBase;
import java.util.List;

/** Helpers shared by the M4 payment tests. */
abstract class RiskTestSupport extends IntegrationTestBase {

    /** One posting of a journal entry. */
    record Posting(long accountId, long amountPaise) {
    }

    List<Posting> postingsOf(long entryId) {
        return jdbc.sql("SELECT account_id, amount_paise FROM postings WHERE journal_entry_id = :e ORDER BY id")
                .param("e", entryId)
                .query((rs, n) -> new Posting(rs.getLong("account_id"), rs.getLong("amount_paise")))
                .list();
    }

    String kindOf(long entryId) {
        return jdbc.sql("SELECT kind FROM journal_entries WHERE id = :e").param("e", entryId)
                .query(String.class).single();
    }

    long suspenseId() {
        return ledger.suspenseAccountId();
    }

    long suspense() {
        return ledger.getBalance(suspenseId());
    }

    long balance(long accountId) {
        return ledger.getBalance(accountId);
    }

    /** The hour of the payment's created_at in Asia/Kolkata: what its hourOfDay feature must be. */
    int createdHour(long paymentId) {
        return jdbc.sql("SELECT EXTRACT(HOUR FROM created_at AT TIME ZONE 'Asia/Kolkata')::int FROM payments WHERE id = :id")
                .param("id", paymentId).query(Integer.class).single();
    }

    String column(long paymentId, String column) {
        return jdbc.sql("SELECT " + column + "::text FROM payments WHERE id = :id").param("id", paymentId)
                .query(String.class).list().get(0);
    }
}
