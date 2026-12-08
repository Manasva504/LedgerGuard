package com.ledgerguard.payments;

import com.ledgerguard.ledger.AccountType;
import com.ledgerguard.ledger.LedgerRefusedException;
import com.ledgerguard.ledger.LedgerRefusedException.Reason;
import com.ledgerguard.risk.RiskFacts;
import com.ledgerguard.risk.RiskProperties;
import java.util.HashMap;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Reads what a payment is scored on, without locking anything (step 2 of PaymentService's flow). One SQL
 * statement, so one snapshot: both accounts, the receiver's POSTED-payment count and the database clock's hour.
 *
 * <p>Nothing read here authorises a debit. The balances only feed the model; PaymentService re-reads them under
 * lock, decides funds on the locked values, and applies the score only if the sender's balance and the hour have
 * not changed.
 */
@Repository
class PaymentFacts {

    /** The facts, or the refusal that makes the request an error (unknown or non-customer account). */
    record Facts(LedgerRefusedException refusal, long fromBalancePaise, long toBalancePaise, int hourOfDay,
                 long toPriorIncomingCount) {

        boolean affordable(long amountPaise) {
            return fromBalancePaise >= amountPaise;
        }

        RiskFacts toRiskFacts(long amountPaise) {
            return new RiskFacts(amountPaise, fromBalancePaise, toBalancePaise, hourOfDay, toPriorIncomingCount);
        }
    }

    private record Row(long id, AccountType type, long balance, int hour, long toPrior) {
    }

    private final JdbcClient jdbc;
    private final String timeZone;

    PaymentFacts(JdbcClient jdbc, RiskProperties properties) {
        this.jdbc = jdbc;
        this.timeZone = properties.timeZone();
    }

    Facts read(long fromAccountId, long toAccountId) {
        Map<Long, Row> rows = new HashMap<>();
        jdbc.sql("""
                        SELECT a.id, a.type, a.balance_paise,
                               EXTRACT(HOUR FROM now() AT TIME ZONE :tz)::int AS hour_of_day,
                               (SELECT COUNT(*) FROM payments p
                                 WHERE p.to_account_id = :to AND p.status = 'POSTED') AS to_prior
                          FROM accounts a
                         WHERE a.id IN (:from, :to)
                        """)
                .param("tz", timeZone)
                .param("from", fromAccountId)
                .param("to", toAccountId)
                .query((rs, n) -> new Row(rs.getLong("id"), AccountType.valueOf(rs.getString("type")),
                        rs.getLong("balance_paise"), rs.getInt("hour_of_day"), rs.getLong("to_prior")))
                .list()
                .forEach(row -> rows.put(row.id(), row));

        // The same checks, in the same order, as LedgerService: unknown accounts in ascending ID order first.
        for (long id : new long[] {Math.min(fromAccountId, toAccountId), Math.max(fromAccountId, toAccountId)}) {
            if (!rows.containsKey(id)) {
                return refused(new LedgerRefusedException(Reason.UNKNOWN_ACCOUNT, id, "account " + id + " does not exist"));
            }
        }
        for (long id : new long[] {fromAccountId, toAccountId}) {
            if (rows.get(id).type() != AccountType.CUSTOMER) {
                return refused(new LedgerRefusedException(Reason.NOT_A_CUSTOMER_ACCOUNT, id,
                        "account " + id + " is not a customer account"));
            }
        }
        Row from = rows.get(fromAccountId);
        Row to = rows.get(toAccountId);
        return new Facts(null, from.balance(), to.balance(), from.hour(), from.toPrior());
    }

    /** The database clock's hour, in this transaction: the hour of a payment created in it (created_at = now()). */
    int hourNow() {
        return jdbc.sql("SELECT EXTRACT(HOUR FROM now() AT TIME ZONE :tz)::int")
                .param("tz", timeZone)
                .query(Integer.class)
                .single();
    }

    long postedPaymentsInto(long accountId) {
        return jdbc.sql("SELECT COUNT(*) FROM payments WHERE to_account_id = :to AND status = 'POSTED'")
                .param("to", accountId)
                .query(Long.class)
                .single();
    }

    private static Facts refused(LedgerRefusedException refusal) {
        return new Facts(refusal, 0, 0, 0, 0);
    }
}
