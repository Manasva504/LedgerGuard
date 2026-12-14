# How LedgerGuard is tested

LedgerGuard has **293 Java tests** and **161 Python tests**. 271 of the Java tests run against a real PostgreSQL 18.7 in a throwaway container (Testcontainers); none uses an in-memory database or mocks the database. The other 22 are unit tests of pure logic that needs no database: the fallback rules, the circuit breaker with a fake clock, and the error handler. CI runs both suites on every push and pull request.

The design they check is in [DESIGN.md](DESIGN.md).

## Contents

- [Running the tests](#running-the-tests)
- [What runs after every test](#what-runs-after-every-test)
- [Java tests by area](#java-tests-by-area)
- [Python tests](#python-tests)
- [Concurrency tests](#concurrency-tests)
- [Crash tests](#crash-tests)
- [The real risk service](#the-real-risk-service)
- [Deliberate breaks](#deliberate-breaks)
- [The CI clock leak](#the-ci-clock-leak)
- [The CI scoring deadline](#the-ci-scoring-deadline)
- [The real model after midnight](#the-real-model-after-midnight)

## Running the tests

Docker must be running for the Java tests. They start their own PostgreSQL containers, so they never touch the demo's `docker compose` database.

| What | Command (Windows PowerShell, from the repository root) | Needs |
|---|---|---|
| All Java tests | `.\mvnw test` | Docker; JDK 25; the risk service's environment (below) |
| One class | `.\mvnw test "-Dtest=ConcurrencyTest"` | Docker |
| Everything but the slow process tests | `.\mvnw test "-Dtest=!CrashTest,!DatabaseTimeoutTest,!RealRiskServiceTest" "-Dsurefire.failIfNoSpecifiedTests=false"` | Docker |
| Concurrency | `.\mvnw test "-Dtest=ConcurrencyTest,IdempotencyTest,ReviewTest,DeskConcurrencyTest"` | Docker |
| Crash and database timeouts | `.\mvnw test "-Dtest=CrashTest,DatabaseTimeoutTest"` | Docker |
| Against the real risk service | `.\mvnw test "-Dtest=RealRiskServiceTest"` | `risk-service\.venv`, or a Python with its requirements in `RISK_SERVICE_PYTHON` |
| Python | `cd risk-service; .\.venv\Scripts\python.exe -m pytest` | Python 3.14 and `requirements-dev.txt`; no Docker, no dataset |
| Python, with the dataset tests | the same, with `PAYSIM_CSV` set to the PaySim CSV | the PaySim dataset ([risk service README](../risk-service/README.md#the-dataset)) |

On macOS or Linux, use `./mvnw` and `.venv/bin/python`.

When the CI `test` job fails, it uploads `target/surefire-reports` as the `surefire-reports` artifact (kept 14 days): each failing test's message, stack trace and output, which the job log buries under a thousand lines.

A full Java run takes 3 to 4 minutes on the development laptop; the final run on 2026-12-15 took 3 min 40 s (293 tests, 0 failures). Most of it is the crash tests (87 s), the desk stress runs (32 s) and the database timeout tests (26 s). The first run also downloads Maven, the dependencies and the PostgreSQL image.

Java tests run one at a time, because some assertions count rows across the whole database. `RealRiskServiceTest` never skips: without the risk service's environment it fails, with the setup commands in its message. Set it up with `python -m venv risk-service\.venv` and `risk-service\.venv\Scripts\python.exe -m pip install -r risk-service\requirements.txt`; the demo creates it too.

## What runs after every test

After every Java integration test, the ledger and the desk are checked twice: by the reconciliation service, and by independent SQL written in the tests (`LedgerChecks`), so a bug in reconciliation cannot hide a bug in the ledger. Both check that:

- every journal entry is balanced, and all balances sum to zero;
- every cached balance equals the sum of its postings, and no customer balance is negative;
- every payment has its idempotency record and exactly the journal entries its status calls for;
- SUSPENSE equals the total of the payments in `REVIEW`;
- every payment in review has exactly one owner who is on duty and within their cap, or is queued, and every analyst's open-case count matches their assignments.

## Java tests by area

Counts are the tests executed in the final run of 2026-12-13, from the Surefire reports. Parameterized and repeated tests count once per case, so a class can run more tests than it has methods.

| Area | Class | Tests | What it checks |
|---|---|---:|---|
| Ledger (M1) | `LedgerServiceTest` | 12 | funding and transfers with exact balances; every refusal changes nothing |
| | `DatabaseConstraintsTest` | 9 | the ledger's database rules on their own, with raw SQL: balanced entries, no negative customer balance, append-only |
| | `ConcurrencyTest` | 3 | 200 transfers in both directions between two accounts; an overdraft race; 5,000 random parallel transfers across 10 accounts |
| | `ReconciliationTest` | 11 | reconciliation finds deliberately corrupted data: a wrong cached balance, an unbalanced entry, a negative balance, a payment with wrong entries, SUSPENSE out of step |
| API (M2) | `AccountApiTest` | 29 | every account endpoint, every error with its exact status and body |
| | `PaymentApiTest` | 39 | every payment error case; each refusal changes nothing and leaves its key unused |
| | `ErrorHandlerTest` | 5 | unit tests: internal errors in the one error format with no internal details, lock and connection failures, and a disconnected client routed to its own handler |
| Payments and idempotency (M2) | `IdempotencyTest` | 30 | same key twice, same key with a different body, a declined payment retried; 50 threads sending one key at once, repeated 20 times: exactly one payment each time |
| | `PaymentDatabaseConstraintsTest` | 12 | the payment rules on their own, with raw SQL: no payment without its key, entries that match |
| | `PaymentTransitionDatabaseTest` | 8 | only `REVIEW` to `POSTED` or `DECLINED`, once, with the matching entry; each band tied to its outcome |
| Risk scoring and fallback (M4) | `RiskScoringTest` | 9 | ALLOW, REVIEW and DECLINE with exact balances and entries; what the risk service is sent; no lock or transaction held while scoring; a balance that changes during scoring, once and on every attempt |
| | `RiskFallbackTest` | 31 | the risk service down, slow, hung, answering 500, invalid JSON, an unknown band and every other invalid answer: each decided by the fallback with its reason recorded |
| | `FallbackRulesTest` | 11 | each fallback rule at its boundaries |
| | `CircuitBreakerTest` | 6 | the breaker with a fake clock: opening, the trial call, closing |
| | `CircuitBreakerIntegrationTest` | 2 | the breaker in the running app |
| Review holds (M4) | `ReviewTest` | 11 | approve and decline by the assignee with exact balances; two decisions at once, 20 times (exactly one wins); a replay after approval |
| Analyst desk (M4b) | `AnalystRoutingTest` | 8 | least-loaded routing, ties, caps and the shared queue, the queue's order (computed independently in the test), a decision pulling the next case, nobody on duty |
| | `AssigneeDecisionTest` | 4 | only the assignee decides, by name ignoring case |
| | `LeaseAndReassignTest` | 9 | lease timeouts and the cooldown; a decision exactly at the expiry refused and one microsecond before accepted; extensions; off duty; manual reassignment and its refusals |
| | `DeskDatabaseTest` | 10 | the desk's database rules on their own, with raw SQL |
| | `DeskConcurrencyTest` | 5 | 20 fills racing for one case, 20 times; two analysts going off duty at once, 30 times; and 3 stress rounds (below) |
| | `DeskReconciliationTest` | 5 | reconciliation finds corrupted desk data |
| | `SharedDeskClockTest` | 2 | the shared test clock cannot be moved ([the CI clock leak](#the-ci-clock-leak)) |
| Crash and timeouts (M2) | `CrashTest` | 10 | the app killed as a process at five points in a payment ([crash tests](#crash-tests)) |
| | `DatabaseTimeoutTest` | 2 | the database stopped, and frozen, under a running app: how fast it is reported |
| App and dashboard | `ApplicationStartupTest` | 4 | `/health`, `/info` with the version from the pom, the Flyway migrations |
| | `DashboardTest` | 4 | the page, its event stream, the risk status endpoints; a client closing the event stream is not logged as an error |
| Real risk service (M4) | `RealRiskServiceTest` | 2 | the app against the real Python service ([below](#the-real-risk-service)) |
| **Total** | 28 classes | **293** | |

## Python tests

161 tests in `risk-service/tests/`, run by the `risk-service` CI job without the dataset: training is tested on a small synthetic CSV, and the API on the committed model. Locally on 2026-12-13: 159 passed, 2 skipped (the two that need the PaySim CSV).

| File | Tests | What it checks |
|---|---:|---|
| `test_api.py` | 47 | `POST /score` and `GET /health`: answers, reason codes, every error in LedgerGuard's format |
| `test_model_loading.py` | 28 | the service refuses to start on a missing or inconsistent model |
| `test_leakage.py` | 25 | the guard that refuses leaking columns (new balances, `isFlaggedFraud`, `isFraud`) |
| `test_features.py` | 23 | one feature definition for training and serving |
| `test_thresholds.py` | 13 | threshold choice on validation data only |
| `test_split.py` | 9 | the split by time: train, validation, test and late test days never overlap |
| `test_pipeline.py` | 8 | training end to end on the synthetic CSV |
| `test_evaluation.py` | 4 | metrics and confidence intervals |
| `test_reproducibility.py` | 4 | retraining reproduces the model and reports byte for byte; 2 of the 4 need the dataset |

## Concurrency tests

- **Transfers** (`ConcurrencyTest`): 200 transfers in both directions between two accounts at once (no deadlock, because of the lock order, D4); an overdraft race (only what the balance covers goes through); and 5,000 random transfers across 10 accounts from parallel threads, after which the total is unchanged and reconciliation is clean.
- **Idempotency** (`IdempotencyTest`): 50 threads send the same key at the same moment, repeated 20 times; exactly one payment every time, and every thread gets the same response.
- **Review decisions** (`ReviewTest`): two decisions on one case at the same moment, 20 times; exactly one wins, the other gets 403 or 409.
- **The desk** (`DeskConcurrencyTest`): 20 fills racing for one queued case, 20 times (exactly one assignment each time); two analysts going off duty at the same moment, each the other's candidate, 30 times (no deadlock, no case lost). Then, 3 times, 300 payments sent into `REVIEW` by 32 threads while 6 analysts with a cap of 3 decide, extend, go off and on duty and get reassigned, and the clock jumps past every lease. A monitor checks the invariants about 230 to 320 times a run: no case with two owners, no analyst over their cap or holding a case while off duty, every case decided exactly once, no 500, no deadlock.

## Crash tests

`CrashTest` runs the real application as a **separate process**, kills it forcibly in the middle of a payment (TerminateProcess on Windows, SIGKILL on Linux), restarts it on the same database, and checks the result.

To kill at a controlled point, production code calls a `PaymentCheckpoints` hook at five named points in a payment. In production the hook does nothing. The crash tests start the app with a test-only implementation that blocks the payment at one checkpoint while its transaction stays open; before the kill, the test confirms through `pg_stat_activity` that the transaction really is open (or, at `COMMITTED`, already committed).

| Checkpoint | State when killed |
|---|---|
| `DECIDED` | Locks held, nothing written |
| `LEDGER_WRITTEN` | Journal entry, postings and balances written |
| `PAYMENT_WRITTEN` | Payment row written |
| `KEY_SAVED` | Everything written, not committed |
| `COMMITTED` | Committed, response not yet sent |

The 10 tests: a POSTED payment killed at each of the 5 checkpoints; a DECLINED payment killed at `PAYMENT_WRITTEN` and `COMMITTED`; a REVIEW hold (₹1,00,000, held by the fallback rules) killed at `KEY_SAVED` and `COMMITTED`; and a second request with the same key while the first is stuck, which gets 503 `RETRY_LATER` after the 5 s lock timeout. After each kill and restart:

- nothing of an uncommitted payment survives;
- the ledger reconciles;
- a retry with the same key pays exactly once, or replays the stored response if the crash came after the commit;
- a declined payment stays declined with no money moved, and a held payment is held exactly once.

`DatabaseTimeoutTest` stops the database under a running app (reported in about 3 s), then freezes it with `docker pause` (about 4 s).

## The real risk service

Every test except one uses a stub risk service. `RealRiskServiceTest` starts the real Python service as a separate process, with the committed model:

1. ALLOW, REVIEW and DECLINE payments, each recorded score equal to what the service answers for the same facts;
2. the service killed in the middle of a stream of payments: every payment still answered 201, decided by the fallback, and the breaker opens; then the service started again, and the model decides again. Every payment in this stream has the same facts, a new sender and receiver each time, and those facts are first checked to be `ALLOW` at all 24 hours ([why](#the-real-model-after-midnight)).

## Deliberate breaks

To check that the tests catch what they claim to, bugs were put in on purpose, one at a time, and the tests were run against each. Where a database rule stands behind the code, the bug was also run with that rule removed, to check that the tests catch it without the database's help (the "b" rows).

The M1 and M2 breaks were first run when those milestones were built (PR #2 and #3). For v1.0.0 they were run again against the current code, each in a throwaway copy of the repository outside the working tree, so the tables below name the tests that caught each one in that run. The M4 and M4b breaks are as recorded when those milestones were built.

### M1: ledger

Each break was put into `LedgerService` and the 279 tests other than the crash and database-timeout tests were run against it (2026-12-13). Where a break corrupts the shared test database, later tests' after-test checks fail too, so the larger counts include that cascade.

| Break | Caught by |
|---|---|
| **B1.** Lock the two accounts in request order (sender first) instead of ascending ID | `ConcurrencyTest`: of 200 transfers in both directions, 198 failed, 64 of them with `deadlock detected` and the rest timing out or finding no free connection; in the 5,000-transfer stress run, 4,660 failed (244 deadlocks, 4,245 unfinished after 90 s). `DeskConcurrencyTest`: all 3 stress rounds failed with exceptions in their threads (no database connection within 3 s) |
| **B2.** No `FOR UPDATE` (balances still updated relatively) | The database: `customer_balance_non_negative` refused the overdrafts. `ConcurrencyTest`: 389 refused transfers in the stress run and 19 in the overdraft race; `IdempotencyTest`: 12 of 50 racing payments got 500 instead of 201. No money was lost: every other test's after-test check passed |
| **B2b.** B2, and the balance written as an absolute value computed from the unlocked read | Lost updates. `ConcurrencyTest`: the 10 accounts held 391,238 paise instead of 100,000; account A ended at 98,641 instead of 100,357; 50 overdraft-race transfers went through instead of 10. Reconciliation reported cached balances that differ from their postings. 159 tests in 16 classes failed |
| **B3.** Write only the sender's posting | The deferred trigger refused every commit: "journal entry 51 is unbalanced: 1 postings summing to -10000 paise". 187 tests in 21 classes failed; no unbalanced entry was committed |
| **B4.** Credit the receiver's cached balance 1 paisa too much (the postings stay correct) | Reconciliation, which is the only check for this (D10): `BalanceMismatch` with cached 20,002 against 20,000 computed from the postings. `ConcurrencyTest`: the 10 accounts held 104,131 paise instead of 100,000. The after-test check "cached balance = sum of postings" failed after almost every test: 258 tests in 23 classes |

### M2: payments and idempotency

Each break was put into `PaymentService` (and, for the "b" rows, a database rule was also removed from its migration), and all 291 tests, crash tests included, were run against it (2026-12-13).

| Break | Caught by |
|---|---|
| **B1.** Never look up the stored response: neither the unlocked look-up nor the one under the key's lock | The database: the key's primary key refused the second payment under a key, so a retry got 500 instead of the stored response and money moved once. 35 tests: 25 in `IdempotencyTest` (for example the same key twice: 500 instead of 201), 9 in `CrashTest` (a retry after the restart: 500), 1 in `ReviewTest` (a replay after approval) |
| **B1b.** B1, and the primary key on `idempotency_keys.idempotency_key` removed | A second payment under the same key. 36 tests: `IdempotencyTest` (the same key twice: a new payment instead of the byte-identical stored response, no `Idempotent-Replayed` header), `CrashTest` (a DECLINED payment retried after the restart created payment 3 instead of replaying payment 2), `ReviewTest`, and `PaymentDatabaseConstraintsTest`, which expects the database to refuse a duplicate key |
| **B2.** Save the idempotency record in its own transaction, after the payment's commit | The database: the deferred trigger refused every payment's commit ("payment 1 has no idempotency key"), so every payment answered 500 and none was stored. 146 tests in 17 classes |
| **B2b.** B2, and that check removed from the trigger | `CrashTest`: killed at `COMMITTED`, between the payment's commit and the key's, each kind of payment (POSTED, DECLINED, REVIEW hold) was left committed with no idempotency record, so a retry of its key could not find it. The crash tests' check of the database after the restart caught it (`MISSING_IDEMPOTENCY_KEY`) before the retry; the other 7 crash tests then failed on the same leftover payments. `PaymentDatabaseConstraintsTest`: the database no longer refused a payment without its key. 10 failures. (When this break was first run, for PR #3, the retry was reached and paid twice.) |
| **B3.** Ignore the request hash: replay the stored response for a different request with the same key | `IdempotencyTest`, 2 tests: a different body with a used key got the old payment's response with 201 instead of 409 `IDEMPOTENCY_KEY_REUSED`; of 50 threads sending one key with 5 different bodies, all 50 got 201 instead of 10 × 201 and 40 × 409 |

### M4: live scoring and review holds

Each bug was put in on its own and every test except the crash tests was run against it. Each was then removed, and the file checked identical to the original.

| Break | Caught by |
|---|---|
| Score after money moves: transfer first, then call the risk service | 26 tests in `RiskScoringTest`, `RiskFallbackTest`, `ReviewTest`, `PaymentTransitionDatabaseTest`, `RealRiskServiceTest`. The database refused the writes too (`payments_band_outcome`) |
| No timeout on the risk call | `RiskFallbackTest`: the slow service recorded as `MODEL` after 1 s; the hung service blocked the payment past 3 s |
| Fallback approves everything | 10 tests in `FallbackRulesTest` and `RiskFallbackTest`: for example a whole-balance payment to a new payee `POSTED` instead of `DECLINED` |
| Approve a review twice: no row lock, no status check | 5 tests in `ReviewTest`: the second decision got 500 instead of 409. The transitions trigger refused it, so money still moved once |

### M4b: analyst desk

Five bugs were put into `DeskService`, and the desk test classes were run against each. Where a database rule stands behind the code, the bug was run twice: first alone, then with that rule also removed from the V5 migration. Both files were then restored and checked byte for byte against copies taken before the first break.

| Break | Alone: the database rule caught it | With the rule removed too |
|---|---|---|
| Take a queued case with no lock on the payment and no second read | `review_assignments_one_active_uq` refused the second owner. `DeskConcurrencyTest`: 20 fills at once threw `DuplicateKeyException`; the stress runs saw `duty 500` | `DeskConcurrencyTest`: 3 assignments for one case instead of 1; the monitor saw "two active owners"; the after-test check found `MULTIPLE_ACTIVE_ASSIGNMENTS` |
| No `SKIP LOCKED` when choosing an analyst | No database rule; PostgreSQL's deadlock detector stepped in | `DeskConcurrencyTest`: two analysts going off duty at once, `deadlock detected` (40P01) in the first round |
| Ignore the cap: when choosing an analyst, filling one analyst, and in a manual reassignment | `analysts_within_cap` refused the extra case: 13 errors and 3 failures in `AnalystRoutingTest`, `LeaseAndReassignTest` and `DeskConcurrencyTest`, for example an analyst coming on duty got 500 | 8 failures: the cap test (the sixth case assigned instead of queued), a reassignment to a full analyst answered 200 instead of 409 `ANALYST_AT_CAP`, the monitor's "over cap", the after-test check's `OVER_CAP` |
| Leases never expire | No database rule | 5 tests in `LeaseAndReassignTest`: no `TIMEOUT` move, and after the lease the case was still with its first analyst. `DeskConcurrencyTest` passed: none of its checks depends on a lease expiring |
| Analysts going off duty keep their cases | The deferred trigger refused the commit: "active assignment 21 is on a payment not in REVIEW or with an analyst off duty" | The off-duty test, run alone: no case moved (expected 4 moves, got 0); two analysts off duty at once still had 3 cases each instead of 0; the after-test check found `ASSIGNED_TO_OFF_DUTY_ANALYST` |

## The CI clock leak

M4b's first CI run failed 1 of 288 tests (`AssigneeDecisionTest`, line 92): a case created a moment before was reported overdue. It passed locally.

The desk's clock in tests is real time plus an offset that only grows, and it was a bean of the Spring context that most test classes share, along with their database. `LeaseAndReassignTest` moves it about 2 h 0 min 7 s ahead, past the 2 h SLA. A case's deadline counts from `payments.created_at`, stamped in real time, so every case created later in that shared context was overdue at once. Locally on Windows the classes ran in alphabetical order, so `AssigneeDecisionTest` ran before the clock moved; on Linux they ran in another order.

The fix (commit 483342d) changed no production code. `@MovesDeskClock` gives the classes that move the clock (`LeaseAndReassignTest`, `DeskConcurrencyTest`) a Spring context of their own, with their own database and clock. In the shared context the clock is real time, and moving it throws an error that names the annotation; `SharedDeskClockTest` checks both. The suite was then run locally in 4 class orders, and CI passed.

## The CI scoring deadline

The first CI run of v1.0.0 (commit 152adde) failed 1 of 293 tests. It passed locally. The job log showed only the end of the assertion message, a list of about a thousand payment ids, and the run kept no test reports, so the failing test was not named. The likeliest one is `DeskConcurrencyTest`'s stress round, which expects all 300 of its payments to enter `REVIEW` and, when they do not, prints the ids of those that did.

Every payment in that round needs its score, and scoring has a 150 ms deadline. On the CI runner, 32 threads posting payments, six analysts, the chaos thread and PostgreSQL share a few cores, so a score could arrive late. The payment was then decided by the fallback rules (D7), `ALLOW` for these small amounts: 201 and `POSTED`, never in review, and after 5 such misses the breaker opened and sent more to the fallback. Correct behaviour, and not what this test is about. With the deadline set to 1 ms locally the round fails the same way.

The fix changed no production code. `DeskConcurrencyTest` now runs with a 10 s scoring deadline (the deadline and the fallback have tests of their own), and it records how each payment was decided, so the same failure now says so. With the deadline forced to 1 ms it reads `create 201 POSTED fallback CIRCUIT_OPEN=288, create 201 POSTED fallback TIMEOUT=12` instead of a list of ids. The CI job now uploads the test reports when it fails.

## The real model after midnight

A later CI run, for the pull request on commit 5f4a759, failed `RealRiskServiceTest`'s kill-and-restart test; the push run on the same commit had passed. The uploaded reports named it: one outcome was `REVIEW MODEL`, where every payment should be `POSTED`.

The cause was the test's facts, not timing. The stream sent every payment from senders funded with ₹1 crore to one receiver whose balance and history grew with each payment, and only the first test's facts had been checked at every hour. Scored against the committed model, the stream's first payment (a receiver with no earlier payment) is `REVIEW` from 00:00 to 08:59 in Asia/Kolkata, the time zone of the database clock the model's hour comes from, and `ALLOW` from 09:00. Held payments do not count as the receiver's history, so the stream stayed `REVIEW` until the fallback posted one. The pull request's run started at 00:08 India time, the push run at 18:49, and every local run had been in the daytime. Run locally at 00:27, the unchanged test failed the same way: `REVIEW MODEL=23`. The receiver's growing history mattered too: after a few hundred payments, as a slow restart would leave it, the same payment is `REVIEW` at 04:00, and after about 1,700 to 1,900 at other hours.

The fix changed no production code. Each payment in the stream now has its own sender and receiver with the facts the first test uses, checked again against the running service at all 24 hours before the stream starts, and every sender and receiver is checked to have moved exactly one payment. A payment that is not `POSTED` is now reported with its score, band and hour, for example `payment 1: REVIEW MODEL (score 0.0010532666929066181, band REVIEW) at 00:00 Asia/Kolkata`.
