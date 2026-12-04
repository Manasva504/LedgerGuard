package com.ledgerguard.ledger;

import static com.ledgerguard.ledger.LedgerRefusedException.Reason.INSUFFICIENT_FUNDS;
import static com.ledgerguard.ledger.LedgerRefusedException.Reason.INVALID_AMOUNT;
import static com.ledgerguard.ledger.LedgerRefusedException.Reason.NOT_A_CUSTOMER_ACCOUNT;
import static com.ledgerguard.ledger.LedgerRefusedException.Reason.SAME_ACCOUNT;
import static com.ledgerguard.ledger.LedgerRefusedException.Reason.UNKNOWN_ACCOUNT;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The double-entry ledger. Every money movement is one journal entry with two postings that sum to
 * zero, written in one database transaction together with the two cached balances.
 *
 * <p>Locking: both accounts are locked with {@code SELECT ... FOR UPDATE}, always in ascending
 * account-ID order, so two transfers between the same accounts in opposite directions queue behind
 * each other instead of deadlocking. Deadlocks and constraint violations are deliberately not caught
 * or retried: with correct lock ordering neither should happen, and hiding them would hide bugs.
 */
@Service
public class LedgerService {

    /** The SYSTEM account that money enters the ledger from. Seeded by V2__ledger_core.sql. */
    public static final String FUNDING_ACCOUNT_NAME = "FUNDING";

    private static final String ACCOUNT_COLUMNS = "id, name, type, currency, balance_paise, created_at";

    private final JdbcClient jdbc;

    public LedgerService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Creates a customer account in INR with a balance of zero. */
    @Transactional
    public Account createAccount(String name) {
        if (name == null || name.isBlank() || name.strip().length() > 200) {
            throw new IllegalArgumentException("account name must be 1 to 200 characters");
        }
        return jdbc.sql("INSERT INTO accounts (name, type) VALUES (:name, 'CUSTOMER') RETURNING " + ACCOUNT_COLUMNS)
                .param("name", name.strip())
                .query(LedgerService::mapAccount)
                .single();
    }

    @Transactional(readOnly = true)
    public Account getAccount(long accountId) {
        return jdbc.sql("SELECT " + ACCOUNT_COLUMNS + " FROM accounts WHERE id = :id")
                .param("id", accountId)
                .query(LedgerService::mapAccount)
                .optional()
                .orElseThrow(() -> unknownAccount(accountId));
    }

    /** The account's cached balance, in paise. */
    @Transactional(readOnly = true)
    public long getBalance(long accountId) {
        return getAccount(accountId).balancePaise();
    }

    /** The ID of the FUNDING account. */
    @Transactional(readOnly = true)
    public long fundingAccountId() {
        return jdbc.sql("SELECT id FROM accounts WHERE type = 'SYSTEM' AND name = :name")
                .param("name", FUNDING_ACCOUNT_NAME)
                .query(Long.class)
                .single();
    }

    /**
     * Moves money into a customer account from the FUNDING account, which may go negative.
     * This is the only way money enters the ledger.
     */
    @Transactional
    public TransferResult fund(long customerAccountId, long amountPaise) {
        requirePositive(amountPaise);
        long fundingId = fundingAccountId();
        if (customerAccountId == fundingId) {
            throw new LedgerRefusedException(NOT_A_CUSTOMER_ACCOUNT, "cannot fund the FUNDING account itself");
        }

        Map<Long, LockedAccount> locked = lockInAscendingIdOrder(fundingId, customerAccountId);
        LockedAccount to = requireCustomer(locked.get(customerAccountId));

        return post("FUNDING", locked.get(fundingId), to, amountPaise);
    }

    /**
     * Moves money between two customer accounts. Refuses (and changes nothing) when the amount is not
     * positive, both sides are the same account, an account does not exist or is not a customer
     * account, or the source does not hold enough money.
     */
    @Transactional
    public TransferResult transfer(long fromAccountId, long toAccountId, long amountPaise) {
        requirePositive(amountPaise);
        if (fromAccountId == toAccountId) {
            throw new LedgerRefusedException(SAME_ACCOUNT, "cannot transfer from account " + fromAccountId + " to itself");
        }

        Map<Long, LockedAccount> locked = lockInAscendingIdOrder(fromAccountId, toAccountId);
        LockedAccount from = requireCustomer(locked.get(fromAccountId));
        LockedAccount to = requireCustomer(locked.get(toAccountId));

        // The row is locked, so this balance cannot change before we commit.
        if (from.balancePaise() < amountPaise) {
            throw new LedgerRefusedException(INSUFFICIENT_FUNDS,
                    "account " + from.id() + " holds " + from.balancePaise() + " paise, needs " + amountPaise);
        }

        return post("TRANSFER", from, to, amountPaise);
    }

    // --- internals ----------------------------------------------------------------------------

    private record LockedAccount(long id, AccountType type, long balancePaise) {
    }

    /** Locks both accounts, lower ID first. Refuses if either does not exist. */
    private Map<Long, LockedAccount> lockInAscendingIdOrder(long accountA, long accountB) {
        Map<Long, LockedAccount> locked = new HashMap<>();
        for (long id : ascending(accountA, accountB)) {
            locked.put(id, lockAccount(id));
        }
        return locked;
    }

    private static long[] ascending(long a, long b) {
        return a < b ? new long[] {a, b} : new long[] {b, a};
    }

    private LockedAccount lockAccount(long accountId) {
        return jdbc.sql("SELECT id, type, balance_paise FROM accounts WHERE id = :id FOR UPDATE")
                .param("id", accountId)
                .query((rs, rowNum) -> new LockedAccount(
                        rs.getLong("id"), AccountType.valueOf(rs.getString("type")), rs.getLong("balance_paise")))
                .optional()
                .orElseThrow(() -> unknownAccount(accountId));
    }

    /** Writes the journal entry, its two postings and both cached balances. Both accounts must be locked. */
    private TransferResult post(String kind, LockedAccount from, LockedAccount to, long amountPaise) {
        long entryId = jdbc.sql("INSERT INTO journal_entries (kind) VALUES (:kind) RETURNING id")
                .param("kind", kind)
                .query(Long.class)
                .single();

        insertPosting(entryId, from.id(), -amountPaise);
        insertPosting(entryId, to.id(), amountPaise);

        // Update the cached balances in the same order as the locks.
        long fromAfter;
        long toAfter;
        if (from.id() < to.id()) {
            fromAfter = addToBalance(from, -amountPaise);
            toAfter = addToBalance(to, amountPaise);
        } else {
            toAfter = addToBalance(to, amountPaise);
            fromAfter = addToBalance(from, -amountPaise);
        }
        return new TransferResult(entryId, fromAfter, toAfter);
    }

    private void insertPosting(long entryId, long accountId, long amountPaise) {
        jdbc.sql("INSERT INTO postings (journal_entry_id, account_id, amount_paise) VALUES (:entry, :account, :amount)")
                .param("entry", entryId)
                .param("account", accountId)
                .param("amount", amountPaise)
                .update();
    }

    /** Relative update: even if a lock were ever missing, this cannot overwrite another transaction's change. */
    private long addToBalance(LockedAccount account, long deltaPaise) {
        return jdbc.sql("UPDATE accounts SET balance_paise = balance_paise + :delta WHERE id = :id RETURNING balance_paise")
                .param("delta", deltaPaise)
                .param("id", account.id())
                .query(Long.class)
                .single();
    }

    private static void requirePositive(long amountPaise) {
        if (amountPaise <= 0) {
            throw new LedgerRefusedException(INVALID_AMOUNT, "amount must be positive, was " + amountPaise + " paise");
        }
    }

    private static LockedAccount requireCustomer(LockedAccount account) {
        if (account.type() != AccountType.CUSTOMER) {
            throw new LedgerRefusedException(NOT_A_CUSTOMER_ACCOUNT, "account " + account.id() + " is not a customer account");
        }
        return account;
    }

    private static LedgerRefusedException unknownAccount(long accountId) {
        return new LedgerRefusedException(UNKNOWN_ACCOUNT, "account " + accountId + " does not exist");
    }

    private static Account mapAccount(ResultSet rs, int rowNum) throws SQLException {
        return new Account(
                rs.getLong("id"),
                rs.getString("name"),
                AccountType.valueOf(rs.getString("type")),
                rs.getString("currency"),
                rs.getLong("balance_paise"),
                rs.getObject("created_at", OffsetDateTime.class));
    }
}
