package com.ledgerguard.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerguard.IntegrationTestBase;
import com.ledgerguard.ledger.LedgerRefusedException.Reason;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.core.NestedExceptionUtils;

/**
 * Many transfers at once, through the real service and a real PostgreSQL. Every outcome is recorded;
 * anything other than success or an expected refusal (a deadlock, a constraint violation, ...) fails
 * the test. The ledger invariants are also checked after each test by {@link IntegrationTestBase}.
 */
class ConcurrencyTest extends IntegrationTestBase {

    private static final int THREADS = 32;

    /** One transfer to attempt. */
    private record Transfer(long from, long to, long amountPaise) {
    }

    /** What happened to one transfer: exactly one of the fields is set. */
    private record Outcome(Transfer transfer, TransferResult success, Reason refusal, Throwable error) {
    }

    private record Results(List<Outcome> outcomes, long millis, long unfinished) {

        long successes() {
            return outcomes.stream().filter(o -> o.success() != null).count();
        }

        long refusals(Reason reason) {
            return outcomes.stream().filter(o -> o.refusal() == reason).count();
        }

        List<Outcome> unexpected(Reason... allowed) {
            List<Reason> ok = List.of(allowed);
            return outcomes.stream()
                    .filter(o -> o.error() != null || (o.refusal() != null && !ok.contains(o.refusal())))
                    .toList();
        }

        /**
         * Unexpected outcomes grouped by root cause (for example "PSQLException: ERROR: deadlock
         * detected"), most frequent first, for assertion messages.
         */
        static String describe(List<Outcome> unexpected) {
            Map<String, Long> byCause = unexpected.stream().collect(Collectors.groupingBy(
                    o -> o.error() != null ? rootCause(o.error()) : "refused " + o.refusal(),
                    LinkedHashMap::new, Collectors.counting()));
            StringBuilder sb = new StringBuilder(unexpected.size() + " unexpected outcomes:");
            byCause.entrySet().stream()
                    .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                    .forEach(e -> sb.append("\n  ").append(e.getValue()).append(" x ").append(e.getKey()));
            return sb.toString();
        }

        private static String rootCause(Throwable error) {
            Throwable root = NestedExceptionUtils.getMostSpecificCause(error);
            String message = String.valueOf(root.getMessage()).lines().findFirst().orElse("");
            return root.getClass().getSimpleName() + ": " + message;
        }
    }

    /**
     * Starts all transfers at the same moment on {@link #THREADS} threads and waits for them, at most
     * {@code limit}. Transfers still unfinished then are recorded as errors, so a stalled run (for
     * example one slowed down by repeated deadlocks) reports what happened instead of just timing out.
     */
    private Results runConcurrently(List<Transfer> transfers, Duration limit) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Outcome>> futures = new ArrayList<>();
            for (Transfer t : transfers) {
                Callable<Outcome> task = () -> {
                    start.await();
                    try {
                        return new Outcome(t, ledger.transfer(t.from(), t.to(), t.amountPaise()), null, null);
                    } catch (LedgerRefusedException e) {
                        return new Outcome(t, null, e.reason(), null);
                    } catch (Throwable e) {
                        return new Outcome(t, null, null, e);
                    }
                };
                futures.add(pool.submit(task));
            }
            long began = System.nanoTime();
            long deadline = began + limit.toNanos();
            start.countDown();

            List<Outcome> outcomes = new ArrayList<>();
            long unfinished = 0;
            for (int i = 0; i < futures.size(); i++) {
                try {
                    outcomes.add(futures.get(i).get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
                } catch (TimeoutException e) {
                    unfinished++;
                    outcomes.add(new Outcome(transfers.get(i), null, null,
                            new TimeoutException("not finished within " + limit.toSeconds() + " s")));
                }
            }
            return new Results(outcomes, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began), unfinished);
        } finally {
            // Drop the transfers that have not started; let the running ones (at most THREADS) finish,
            // so they do not overlap the next test.
            pool.shutdownNow();
            pool.awaitTermination(30, TimeUnit.SECONDS);
        }
    }

    private long transferEntryCount() {
        return jdbc.sql("SELECT COUNT(*) FROM journal_entries WHERE kind = 'TRANSFER'").query(Long.class).single();
    }

    @Test
    @Timeout(60)  // safety net; the run itself is limited to 20 s
    void bidirectionalTransfers_sameTwoAccounts_noDeadlockNoLostMoney() throws Exception {
        long a = fundedAccount("a", 100_000);
        long b = fundedAccount("b", 100_000);
        Random random = new Random(42);

        // 100 transfers A->B and 100 B->A, interleaved, 1..1000 paise each. Each side starts with
        // 100 000 and can lose at most 100 000 in total, so every transfer must succeed.
        List<Transfer> transfers = new ArrayList<>();
        long expectedA = 100_000;
        for (int i = 0; i < 100; i++) {
            long ab = 1 + random.nextInt(1_000);
            long ba = 1 + random.nextInt(1_000);
            transfers.add(new Transfer(a, b, ab));
            transfers.add(new Transfer(b, a, ba));
            expectedA += ba - ab;
        }

        Results results = runConcurrently(transfers, Duration.ofSeconds(20));
        System.out.printf("bidirectional: %d transfers in %d ms, %d succeeded, %d unfinished%n",
                transfers.size(), results.millis(), results.successes(), results.unfinished());

        List<Outcome> unexpected = results.unexpected();
        assertThat(unexpected.size()).as(Results.describe(unexpected)).isZero();
        assertThat(results.successes()).isEqualTo(200);
        assertThat(ledger.getBalance(a)).as("exact balance of A (catches lost updates)").isEqualTo(expectedA);
        assertThat(ledger.getBalance(b)).as("exact balance of B").isEqualTo(200_000 - expectedA);
        assertThat(ledger.getBalance(a) + ledger.getBalance(b)).isEqualTo(200_000);
    }

    @Test
    @Timeout(60)  // safety net; the run itself is limited to 20 s
    void overdraftRace_exactlyTheAffordableTransfersSucceed() throws Exception {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        long entriesBefore = transferEntryCount();

        // 50 transfers of 1 000 from an account holding 10 000: exactly 10 can succeed.
        List<Transfer> transfers = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            transfers.add(new Transfer(a, b, 1_000));
        }

        Results results = runConcurrently(transfers, Duration.ofSeconds(20));
        System.out.printf("overdraft race: %d transfers in %d ms, %d succeeded, %d refused%n",
                transfers.size(), results.millis(), results.successes(), results.refusals(Reason.INSUFFICIENT_FUNDS));

        List<Outcome> unexpected = results.unexpected(Reason.INSUFFICIENT_FUNDS);
        assertThat(unexpected.size()).as(Results.describe(unexpected)).isZero();
        assertThat(results.successes()).isEqualTo(10);
        assertThat(results.refusals(Reason.INSUFFICIENT_FUNDS)).isEqualTo(40);
        assertThat(ledger.getBalance(a)).isZero();
        assertThat(ledger.getBalance(b)).isEqualTo(10_000);
        assertThat(transferEntryCount() - entriesBefore).isEqualTo(10);
    }

    @Test
    @Timeout(150)  // safety net; the run itself is limited to 90 s
    void stress_thousandsOfRandomTransfers_totalUnchangedAndReconciliationClean() throws Exception {
        int accountCount = 10;
        long initial = 10_000;
        long seed = 20261204L;
        Random random = new Random(seed);

        List<Long> accounts = new ArrayList<>();
        for (int i = 0; i < accountCount; i++) {
            accounts.add(fundedAccount("stress", initial));
        }
        long entriesBefore = transferEntryCount();

        List<Transfer> transfers = new ArrayList<>();
        for (int i = 0; i < 5_000; i++) {
            int from = random.nextInt(accountCount);
            int to = (from + 1 + random.nextInt(accountCount - 1)) % accountCount;  // never the same account
            transfers.add(new Transfer(accounts.get(from), accounts.get(to), 1 + random.nextInt(5_000)));
        }

        Results results = runConcurrently(transfers, Duration.ofSeconds(90));

        long total = 0;
        long lowest = Long.MAX_VALUE;
        for (long id : accounts) {
            long balance = ledger.getBalance(id);
            lowest = Math.min(lowest, balance);
            total += balance;
        }
        var report = reconciliation.reconcile();
        System.out.printf("stress (seed %d): %d transfers in %d ms, %d succeeded, %d refused (insufficient funds),"
                        + " %d unfinished; total %d paise (expected %d); reconciliation clean=%s%n",
                seed, transfers.size(), results.millis(), results.successes(),
                results.refusals(Reason.INSUFFICIENT_FUNDS), results.unfinished(), total, accountCount * initial,
                report.clean());

        List<Outcome> unexpected = results.unexpected(Reason.INSUFFICIENT_FUNDS);
        assertThat(unexpected.size()).as(Results.describe(unexpected)).isZero();
        assertThat(lowest).as("lowest balance of the 10 accounts").isNotNegative();
        assertThat(total).as("total money in the 10 accounts").isEqualTo(accountCount * initial);
        assertThat(transferEntryCount() - entriesBefore).isEqualTo(results.successes());
        assertThat(results.successes()).as("a meaningful number of transfers succeeded").isGreaterThan(1_000);
        assertThat(report.clean()).isTrue();
    }
}
