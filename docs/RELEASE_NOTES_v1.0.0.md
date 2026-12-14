# LedgerGuard v1.0.0

LedgerGuard is a payments backend that never loses or double-applies money, scores every payment for fraud before the money moves, and keeps paying when the fraud model goes down. v1.0.0 is the first release: the ledger, the payments API, the fraud model and its service, live scoring with fallback, the analyst review desk, a live dashboard, a one-command demo and a benchmark, with documentation for all of it.

![The LedgerGuard dashboard: the model deciding, payments streaming in, analysts working the review desk](https://github.com/Manasva504/LedgerGuard/blob/v1.0.0/docs/images/dashboard-live.png?raw=true)

## Highlights

- **A double-entry ledger** in PostgreSQL. Money is whole paise; every movement is a balanced journal entry, and all balances always sum to zero. Accounts are locked in ascending ID order, so concurrent transfers never deadlock or lose an update. The database itself refuses unbalanced entries, negative customer balances and edits to history.
- **A payments API with idempotency keys.** A payment, its journal entry and its stored response commit in one transaction, so a client can retry after any failure and pay exactly once. Crash tests prove it by killing the app as a process mid-payment.
- **A fraud model** (XGBoost, trained on the PaySim dataset), served by a Python FastAPI service. It uses only facts known before the payment, and its thresholds were chosen on validation days and measured on later ones.
- **Live scoring that survives the model.** Each payment is scored before money moves, with no lock or transaction held during the call. A 150 ms deadline, strict response validation and a circuit breaker mean a dead, slow or wrong risk service is decided around by fallback rules: no payment fails because of it.
- **Review holds and an analyst desk.** Risky payments wait in a `SUSPENSE` account. Each case is pushed to the least-busy analyst on duty, within a cap, or waits in a queue ordered by deadline and risk. Cases move when an analyst decides, lets a lease run out, goes off duty, or a supervisor steps in. One lock order with `SKIP LOCKED` makes deadlocks impossible by construction.
- **A live dashboard**, a one-command Windows demo with simulated traffic and analysts, and a benchmark.

## In numbers

Measured for this release on 2026-12-13, on one Windows 11 laptop:

| What | Result |
|---|---|
| Java tests | 293, 0 failures; 271 of them against real PostgreSQL (Testcontainers), 22 unit tests without a database |
| Python tests | 161 (159 passed and 2 skipped locally without the dataset; CI runs them the same way) |
| Crash tests | 10: the app killed at 5 points in a payment and restarted; every retry paid exactly once |
| Concurrency | 5,000 parallel transfers; 50 threads on one idempotency key, 20 times; 3 desk stress rounds of 300 payments, 32 threads and 6 analysts. No deadlock, no lost money, no case owned twice |
| Demo, 14 minutes at 20 payments/s | 17,115 requests, all answered 201; risk service killed for about 50 s; 970 payments decided by the fallback rules in that window; reconciliation clean |
| Benchmark, scoring on | 182.8 payments/s, p50 78.55 ms, p99 197.67 ms, 0 errors |
| Benchmark, risk service down | 462.7 payments/s, p50 32.36 ms, p99 71.41 ms, 0 errors |
| Fraud model, test days | all 534 frauds declined, no genuine payment declined, 0.69% sent to review |

**About the benchmark.** The analyst desk (M4b) changed the payment path after the benchmark was first published: a REVIEW payment is now routed to the desk after its commit. The benchmark was rerun for this release. It gave 182.8 and 462.7 payments/s, against 189.0 and 526.2 at M4 (2026-12-08); a second run gave 182.1 and 466.2. The benchmark's payments are all allowed, so none is routed, and the demo database has grown since M4; the cause of the difference was not measured. These are numbers from one laptop, not a capacity claim.

**About the model.** PaySim's simulated fraud is almost separable, so the model's results are far better than real data would allow. It would wrongly decline honest customers who send their whole balance. See the [model card](https://github.com/Manasva504/LedgerGuard/blob/v1.0.0/risk-service/MODEL_CARD.md).

## New in this release (M5)

- Documentation: a new [README](https://github.com/Manasva504/LedgerGuard/blob/v1.0.0/README.md), [DESIGN.md](https://github.com/Manasva504/LedgerGuard/blob/v1.0.0/docs/DESIGN.md) (decisions D1 to D18 with alternatives and trade-offs), [TESTING.md](https://github.com/Manasva504/LedgerGuard/blob/v1.0.0/docs/TESTING.md) (including every milestone's deliberate breaks; M1's and M2's were rerun for this release), [API.md](https://github.com/Manasva504/LedgerGuard/blob/v1.0.0/docs/API.md) and [DEMO.md](https://github.com/Manasva504/LedgerGuard/blob/v1.0.0/docs/DEMO.md), with dashboard screenshots.
- The version: `GET /info` returns `{"app":{"name":"LedgerGuard","version":"1.0.0"}}`, filled in from `pom.xml` at build time, and the dashboard's footer shows it.
- Fix: a dashboard tab closing its live event stream was logged as `ERROR unexpected error` with a stack trace, and the error handler then failed to write a JSON body onto the stream. A disconnected client is now handled on its own, logged at DEBUG only, with a test that closes the stream and checks the log.
- Fix: the demo deletes jars from earlier builds before building, so after a version change it can no longer start a stale `ledgerguard-<old version>.jar`.
- Tests and CI: the desk stress test now gives scoring a deadline a busy CI runner cannot miss, and says how each payment was decided when one is missing; the real-model test's stream of payments uses facts checked at every hour, after it failed when run between midnight and 9 a.m. India time; the CI `test` job uploads its test reports when it fails ([TESTING.md](https://github.com/Manasva504/LedgerGuard/blob/v1.0.0/docs/TESTING.md#the-ci-scoring-deadline)).
- The benchmark rerun on v1.0.0 ([`bench/results.json`](https://github.com/Manasva504/LedgerGuard/blob/v1.0.0/bench/results.json)).

## How to run it

You need JDK 25, Docker Desktop (running) and Python 3.14. On Windows:

```powershell
git clone --branch v1.0.0 https://github.com/Manasva504/LedgerGuard.git
cd LedgerGuard
.\demo.cmd                 # opens http://localhost:8081/dashboard
.\demo.cmd risk-stop       # kill the risk service: the fallback rules take over
.\demo.cmd risk-start      # the model takes back
.\demo.cmd stop
```

Tests: `.\mvnw test` (Docker running), and `.\.venv\Scripts\python.exe -m pytest` in `risk-service`. Running by hand, on macOS or Linux, and every option: [DEMO.md](https://github.com/Manasva504/LedgerGuard/blob/v1.0.0/docs/DEMO.md).

## Known limitations

- **No authentication.** The app listens on `127.0.0.1` only for that reason and must not be exposed as it is. Analyst identity is self-declared: a decision names its analyst in the request.
- **One instance.** The circuit breaker, live metrics and the dashboard's event stream live in memory; it has only been run and tested as a single instance.
- **Synthetic data and a static model.** Trained on PaySim; no retraining, drift monitoring or feedback from analysts' decisions.
- **INR only.** Idempotency keys never expire and are global, not per client. Funding has no idempotency key.
- **The one-command demo is Windows-only.** The app, the tests and the Python scripts run anywhere.

The full list is in the [README](https://github.com/Manasva504/LedgerGuard/blob/v1.0.0/README.md#known-limitations).
