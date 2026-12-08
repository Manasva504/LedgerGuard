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
import java.util.Optional;
import java.util.TreeSet;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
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

    /**
     * The SYSTEM account that holds the money of payments in REVIEW until an analyst decides (D8). Seeded by
     * V4__risk_scoring.sql. Its balance never goes negative and always equals the total of payments in REVIEW.
     */
    public static final String SUSPENSE_ACCOUNT_NAME = "SUSPENSE";

    /**
     * The largest amount one funding, transfer or payment may move: 1 000 crore rupees (10^12 paise).
     * It keeps the FUNDING account's balance, which only ever decreases, millions of operations away
     * from overflowing BIGINT.
     */
    public static final long MAX_AMOUNT_PAISE = 1_000_000_000_000L;

    private static final String ACCOUNT_COLUMNS = "id, name, type, currency, balance_paise, created_at";

    private final JdbcClient jdbc;

    /** SUSPENSE's ID, looked up once: system accounts are never deleted or renamed. */
    private volatile Long suspenseId;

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

    /** The ID of the SUSPENSE account. */
    public long suspenseAccountId() {
        Long id = suspenseId;
        if (id == null) {
            id = jdbc.sql("SELECT id FROM accounts WHERE type = 'SYSTEM' AND name = :name")
                    .param("name", SUSPENSE_ACCOUNT_NAME)
                    .query(Long.class)
                    .single();
            suspenseId = id;
        }
        return id;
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
            throw new LedgerRefusedException(NOT_A_CUSTOMER_ACCOUNT, customerAccountId,
                    "cannot fund the FUNDING account itself");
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
        Assessment assessment = assess(fromAccountId, toAccountId, amountPaise);
        if (assessment.refusal() != null) {
            throw assessment.refusal();
        }
        return post("TRANSFER", assessment.from(), assessment.to(), amountPaise);
    }

    /**
     * Locks both accounts, in the same order as {@link #transfer}, and reports whether that transfer would be
     * refused, with both locked balances, without throwing and without writing anything.
     *
     * <p>It must run inside a transaction that the caller owns (MANDATORY): the locks it takes are what keep
     * the answer true until that transaction commits, so a {@code transfer} or {@code holdForReview} with the
     * same arguments later in the same transaction cannot be refused. Returning instead of throwing matters
     * here: an exception leaving a method that joined the caller's transaction would mark the whole transaction
     * rollback-only, and the caller could no longer commit a decision such as a declined payment.
     *
     * @param lockSuspense also lock the SUSPENSE account, in the same ascending-ID order, so that the caller may
     *                     then hold the payment for review. Locking SUSPENSE after the two customer accounts
     *                     instead could deadlock against an analyst's approval, which locks SUSPENSE first
     *                     whenever its ID is the lower one.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public TransferCheck checkTransfer(long fromAccountId, long toAccountId, long amountPaise, boolean lockSuspense) {
        Assessment assessment = assess(fromAccountId, toAccountId, amountPaise, lockSuspense);
        if (assessment.from() == null) {
            return new TransferCheck(Optional.of(assessment.refusal()), 0, 0);
        }
        return new TransferCheck(Optional.ofNullable(assessment.refusal()), assessment.from().balancePaise(),
                assessment.to().balancePaise());
    }

    /**
     * Holds a payment for review (D8): moves the amount from the customer account into SUSPENSE, as one
     * REVIEW_HOLD journal entry. Refuses, changing nothing, if the customer account cannot cover it.
     */
    @Transactional
    public TransferResult holdForReview(long fromAccountId, long amountPaise) {
        requirePositive(amountPaise);
        long suspense = suspenseAccountId();
        Map<Long, LockedAccount> locked = lockInAscendingIdOrder(fromAccountId, suspense);
        LockedAccount from = requireCustomer(locked.get(fromAccountId));
        if (from.balancePaise() < amountPaise) {
            throw new LedgerRefusedException(INSUFFICIENT_FUNDS, from.id(),
                    "account " + from.id() + " holds " + from.balancePaise() + " paise, needs " + amountPaise);
        }
        return post("REVIEW_HOLD", from, locked.get(suspense), amountPaise);
    }

    /** An approved review (D8): moves the amount out of SUSPENSE to the receiver, as one REVIEW_RELEASE entry. */
    @Transactional
    public TransferResult releaseFromSuspense(long toAccountId, long amountPaise) {
        return moveOutOfSuspense("REVIEW_RELEASE", toAccountId, amountPaise);
    }

    /** A declined review (D8): moves the amount out of SUSPENSE back to the sender, as one REVIEW_RETURN entry. */
    @Transactional
    public TransferResult returnFromSuspense(long fromAccountId, long amountPaise) {
        return moveOutOfSuspense("REVIEW_RETURN", fromAccountId, amountPaise);
    }

    // --- internals ----------------------------------------------------------------------------

    private record LockedAccount(long id, AccountType type, long balancePaise) {
    }

    /** A refusal, both locked accounts, or both: an insufficient-funds refusal keeps the locked accounts. */
    private record Assessment(LedgerRefusedException refusal, LockedAccount from, LockedAccount to) {

        static Assessment refused(LedgerRefusedException refusal) {
            return new Assessment(refusal, null, null);
        }
    }

    /** The checks of {@link #transfer}, in order. Locks both accounts unless the request is refused before that. */
    private Assessment assess(long fromAccountId, long toAccountId, long amountPaise) {
        return assess(fromAccountId, toAccountId, amountPaise, false);
    }

    private Assessment assess(long fromAccountId, long toAccountId, long amountPaise, boolean lockSuspense) {
        LedgerRefusedException invalidAmount = checkAmount(amountPaise);
        if (invalidAmount != null) {
            return Assessment.refused(invalidAmount);
        }
        if (fromAccountId == toAccountId) {
            return Assessment.refused(new LedgerRefusedException(SAME_ACCOUNT, fromAccountId,
                    "cannot transfer from account " + fromAccountId + " to itself"));
        }

        TreeSet<Long> ids = new TreeSet<>(java.util.List.of(fromAccountId, toAccountId));
        if (lockSuspense) {
            ids.add(suspenseAccountId());
        }
        Map<Long, LockedAccount> locked = new HashMap<>();
        for (long id : ids) {  // ascending
            Optional<LockedAccount> account = tryLockAccount(id);
            if (account.isEmpty()) {
                return Assessment.refused(unknownAccount(id));
            }
            locked.put(id, account.get());
        }
        LockedAccount from = locked.get(fromAccountId);
        LockedAccount to = locked.get(toAccountId);
        for (LockedAccount account : new LockedAccount[] {from, to}) {
            if (account.type() != AccountType.CUSTOMER) {
                return Assessment.refused(notCustomer(account.id()));
            }
        }

        // The row is locked, so this balance cannot change before we commit.
        if (from.balancePaise() < amountPaise) {
            return new Assessment(new LedgerRefusedException(INSUFFICIENT_FUNDS, from.id(),
                    "account " + from.id() + " holds " + from.balancePaise() + " paise, needs " + amountPaise), from, to);
        }
        return new Assessment(null, from, to);
    }

    private TransferResult moveOutOfSuspense(String kind, long customerAccountId, long amountPaise) {
        requirePositive(amountPaise);
        long suspense = suspenseAccountId();
        Map<Long, LockedAccount> locked = lockInAscendingIdOrder(suspense, customerAccountId);
        LockedAccount customer = requireCustomer(locked.get(customerAccountId));
        LockedAccount held = locked.get(suspense);
        if (held.balancePaise() < amountPaise) {
            // Cannot happen while SUSPENSE equals the total in REVIEW; the database would refuse it anyway.
            throw new IllegalStateException("SUSPENSE holds " + held.balancePaise() + " paise, cannot release " + amountPaise);
        }
        return post(kind, held, customer, amountPaise);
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
        return tryLockAccount(accountId).orElseThrow(() -> unknownAccount(accountId));
    }

    private Optional<LockedAccount> tryLockAccount(long accountId) {
        return jdbc.sql("SELECT id, type, balance_paise FROM accounts WHERE id = :id FOR UPDATE")
                .param("id", accountId)
                .query((rs, rowNum) -> new LockedAccount(
                        rs.getLong("id"), AccountType.valueOf(rs.getString("type")), rs.getLong("balance_paise")))
                .optional();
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
        LedgerRefusedException invalid = checkAmount(amountPaise);
        if (invalid != null) {
            throw invalid;
        }
    }

    private static LedgerRefusedException checkAmount(long amountPaise) {
        if (amountPaise <= 0) {
            return new LedgerRefusedException(INVALID_AMOUNT, "amount must be positive, was " + amountPaise + " paise");
        }
        if (amountPaise > MAX_AMOUNT_PAISE) {
            return new LedgerRefusedException(INVALID_AMOUNT,
                    "amount must be at most " + MAX_AMOUNT_PAISE + " paise, was " + amountPaise);
        }
        return null;
    }

    private static LockedAccount requireCustomer(LockedAccount account) {
        if (account.type() != AccountType.CUSTOMER) {
            throw notCustomer(account.id());
        }
        return account;
    }

    private static LedgerRefusedException notCustomer(long accountId) {
        return new LedgerRefusedException(NOT_A_CUSTOMER_ACCOUNT, accountId,
                "account " + accountId + " is not a customer account");
    }

    private static LedgerRefusedException unknownAccount(long accountId) {
        return new LedgerRefusedException(UNKNOWN_ACCOUNT, accountId, "account " + accountId + " does not exist");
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
