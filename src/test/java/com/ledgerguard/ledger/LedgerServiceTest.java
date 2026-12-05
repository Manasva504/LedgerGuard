package com.ledgerguard.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerguard.IntegrationTestBase;
import com.ledgerguard.LedgerChecks;
import com.ledgerguard.ledger.LedgerRefusedException.Reason;
import java.util.List;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

class LedgerServiceTest extends IntegrationTestBase {

    private record PostingRow(long accountId, long amountPaise) {
    }

    private List<PostingRow> postingsOf(long journalEntryId) {
        return jdbc.sql("SELECT account_id, amount_paise FROM postings WHERE journal_entry_id = :id ORDER BY id")
                .param("id", journalEntryId)
                .query((rs, n) -> new PostingRow(rs.getLong("account_id"), rs.getLong("amount_paise")))
                .list();
    }

    private String kindOf(long journalEntryId) {
        return jdbc.sql("SELECT kind FROM journal_entries WHERE id = :id").param("id", journalEntryId)
                .query(String.class).single();
    }

    /** Runs a call that must be refused for the given reason and checks that it changed nothing at all. */
    private void assertRefusedAndNothingChanged(Reason reason, ThrowingCallable call) {
        LedgerChecks.Snapshot before = snapshot();

        assertThatThrownBy(call)
                .isInstanceOf(LedgerRefusedException.class)
                .extracting(e -> ((LedgerRefusedException) e).reason())
                .isEqualTo(reason);

        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void createAccount_startsAtZeroInInr() {
        Account account = ledger.createAccount("  Asha  ");

        assertThat(account.id()).isPositive();
        assertThat(account.name()).isEqualTo("Asha");
        assertThat(account.type()).isEqualTo(AccountType.CUSTOMER);
        assertThat(account.currency()).isEqualTo("INR");
        assertThat(account.balancePaise()).isZero();
        assertThat(account.createdAt()).isNotNull();
        assertThat(ledger.getAccount(account.id())).isEqualTo(account);
    }

    @Test
    void fund_movesMoneyFromFundingAccount_withBalancedEntry() {
        long fundingId = ledger.fundingAccountId();
        long fundingBefore = ledger.getBalance(fundingId);
        long customer = newAccount("funded").id();

        TransferResult result = ledger.fund(customer, 10_000);

        assertThat(result.toBalancePaise()).isEqualTo(10_000);
        assertThat(ledger.getBalance(customer)).isEqualTo(10_000);
        assertThat(ledger.getBalance(fundingId)).isEqualTo(fundingBefore - 10_000);
        assertThat(result.fromBalancePaise()).isEqualTo(fundingBefore - 10_000);
        assertThat(kindOf(result.journalEntryId())).isEqualTo("FUNDING");
        assertThat(postingsOf(result.journalEntryId()))
                .containsExactly(new PostingRow(fundingId, -10_000), new PostingRow(customer, 10_000));
    }

    @Test
    void transfer_movesMoneyAndCreatesBalancedPostings() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();

        TransferResult result = ledger.transfer(a, b, 2_550);

        assertThat(ledger.getBalance(a)).isEqualTo(7_450);
        assertThat(ledger.getBalance(b)).isEqualTo(2_550);
        assertThat(result.fromBalancePaise()).isEqualTo(7_450);
        assertThat(result.toBalancePaise()).isEqualTo(2_550);
        assertThat(kindOf(result.journalEntryId())).isEqualTo("TRANSFER");
        assertThat(postingsOf(result.journalEntryId()))
                .containsExactly(new PostingRow(a, -2_550), new PostingRow(b, 2_550));
    }

    @Test
    void transfer_ofEntireBalance_leavesZero() {
        long a = fundedAccount("a", 5_000);
        long b = newAccount("b").id();

        ledger.transfer(a, b, 5_000);

        assertThat(ledger.getBalance(a)).isZero();
        assertThat(ledger.getBalance(b)).isEqualTo(5_000);
    }

    @Test
    void refuses_zeroAmount() {
        long a = fundedAccount("a", 1_000);
        long b = newAccount("b").id();
        assertRefusedAndNothingChanged(Reason.INVALID_AMOUNT, () -> ledger.transfer(a, b, 0));
        assertRefusedAndNothingChanged(Reason.INVALID_AMOUNT, () -> ledger.fund(a, 0));
    }

    @Test
    void refuses_negativeAmount() {
        long a = fundedAccount("a", 1_000);
        long b = newAccount("b").id();
        assertRefusedAndNothingChanged(Reason.INVALID_AMOUNT, () -> ledger.transfer(a, b, -100));
        assertRefusedAndNothingChanged(Reason.INVALID_AMOUNT, () -> ledger.fund(a, -100));
    }

    @Test
    void refuses_sameAccount() {
        long a = fundedAccount("a", 1_000);
        assertRefusedAndNothingChanged(Reason.SAME_ACCOUNT, () -> ledger.transfer(a, a, 100));
    }

    @Test
    void refuses_unknownFromAccount() {
        long b = newAccount("b").id();
        assertRefusedAndNothingChanged(Reason.UNKNOWN_ACCOUNT, () -> ledger.transfer(999_999_999L, b, 100));
    }

    @Test
    void refuses_unknownToAccount() {
        long a = fundedAccount("a", 1_000);
        assertRefusedAndNothingChanged(Reason.UNKNOWN_ACCOUNT, () -> ledger.transfer(a, 999_999_999L, 100));
        assertRefusedAndNothingChanged(Reason.UNKNOWN_ACCOUNT, () -> ledger.fund(999_999_999L, 100));
    }

    @Test
    void refuses_insufficientFunds() {
        long a = fundedAccount("a", 1_000);
        long b = newAccount("b").id();
        assertRefusedAndNothingChanged(Reason.INSUFFICIENT_FUNDS, () -> ledger.transfer(a, b, 1_001));

        long empty = newAccount("empty").id();
        assertRefusedAndNothingChanged(Reason.INSUFFICIENT_FUNDS, () -> ledger.transfer(empty, b, 1));
    }

    @Test
    void refuses_systemAccountInTransfer() {
        long fundingId = ledger.fundingAccountId();
        long a = fundedAccount("a", 1_000);
        assertRefusedAndNothingChanged(Reason.NOT_A_CUSTOMER_ACCOUNT, () -> ledger.transfer(fundingId, a, 100));
        assertRefusedAndNothingChanged(Reason.NOT_A_CUSTOMER_ACCOUNT, () -> ledger.transfer(a, fundingId, 100));
        assertRefusedAndNothingChanged(Reason.NOT_A_CUSTOMER_ACCOUNT, () -> ledger.fund(fundingId, 100));
    }

    @Test
    void getBalance_unknownAccount_refused() {
        assertRefusedAndNothingChanged(Reason.UNKNOWN_ACCOUNT, () -> ledger.getBalance(999_999_999L));
    }
}
