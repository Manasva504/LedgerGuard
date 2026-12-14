# LedgerGuard

[![CI](https://github.com/Manasva504/LedgerGuard/actions/workflows/ci.yml/badge.svg)](https://github.com/Manasva504/LedgerGuard/actions/workflows/ci.yml)

**Version 1.0.0** · [Release notes](docs/RELEASE_NOTES_v1.0.0.md)

A payments backend that never loses or double-applies money, scores every payment for fraud before the money moves, and keeps paying when the fraud model goes down.

- **Tested against a real database.** 293 Java tests, 271 of them against real PostgreSQL in throwaway containers (the rest are unit tests that need no database), plus 161 Python tests for the fraud model; CI runs both on every push. After every test, independent SQL re-checks that every entry balances and all balances sum to zero.
- **Crash-safe payments.** Crash tests kill the app as a real process at 5 points inside a payment and restart it. A retry with the same idempotency key pays exactly once.
- **Correct under concurrency.** 5,000 random parallel transfers keep the total unchanged. 50 threads sending one key make exactly one payment. Desk stress runs (300 payments, 6 analysts, 32 threads) end with no deadlock and no case owned twice.
- **No failed payments when the model is down.** In the demo, the risk service was killed for about 50 s at 20 payments/s: 970 payments were decided by fallback rules, and all 17,115 requests in the run were answered 201. Benchmark on one laptop: 182.8 payments/s with every payment scored, 462.7/s with the risk service down, 0 errors, reconciliation clean ([details](docs/DEMO.md#benchmark)).

![The live dashboard: the model deciding, payments streaming in, analysts working the review desk](docs/images/dashboard-live.png)

## Architecture

```mermaid
flowchart LR
  subgraph lg["LedgerGuard app: Java 25, Spring Boot, port 8081 in the demo"]
    payments["Payments and idempotency"] --> riskclient["Risk client<br/>150 ms deadline, circuit breaker,<br/>fallback-v1 rules"]
    payments --> ledger["Double-entry ledger<br/>FUNDING, SUSPENSE"]
    payments --> desk["Analyst desk<br/>routing, leases, desk job"]
    recon["Reconciliation"]
  end
  traffic["Traffic generator<br/>demo/traffic.py"] -->|POST /payments| payments
  analysts["Analysts and a supervisor<br/>demo/analysts.py or the dashboard"] -->|approve, decline, extend, reassign| desk
  browser["Dashboard in a browser<br/>/dashboard"] -->|desk API, server-sent events back| lg
  riskclient -->|POST /score| risk["Risk service: Python, FastAPI<br/>XGBoost trained on PaySim<br/>port 8090, or 8091 to 8099 if taken"]
  lg -->|JDBC| db[("PostgreSQL 18<br/>ledger, payments, desk")]
```

## How a payment flows

1. **Replay check.** A repeated `Idempotency-Key` gets the stored response back. Nothing runs twice, and the model isn't called.
2. **Score first, lock later.** The facts (both balances, the receiver's history, the hour) are read without locks and scored by the risk service, with no transaction open. If the service is down, slow or answers nonsense, or the circuit breaker is open, LedgerGuard's own fallback rules decide instead.
3. **One transaction.** Lock the key, then the accounts in ascending ID order. Check funds and that the scored balance is still current: if it changed, score again, and after 3 tries the fallback decides. Then commit the journal entry, the payment and the stored response together.
4. **The decision.** ALLOW moves the money to the receiver. DECLINE moves nothing. REVIEW moves it to a `SUSPENSE` account, where it is held.
5. **The review desk.** After the commit, a held payment is pushed to the least-busy analyst on duty, or waits in a shared queue ordered by deadline and risk.
6. **The analyst decides.** Approve sends the money from `SUSPENSE` to the receiver; decline sends it back. Only the analyst holding the case can decide, before the lease runs out. Expired leases, breaks and a supervisor move cases on. Reconciliation checks every step.

Each step is a design decision with its reasons and the alternatives not taken in [DESIGN.md](docs/DESIGN.md).

![The review desk: an analyst's cases with lease countdowns, the assignment log and the queue](docs/images/review-desk.png)

![The risk service killed: the breaker is open, the fallback rules decide and nothing fails](docs/images/fallback-circuit-open.png)

## Quick start

You need JDK 25, Docker Desktop (running) and Python 3.14. On Windows, from the repository root:

```powershell
git clone https://github.com/Manasva504/LedgerGuard.git
cd LedgerGuard
.\demo.cmd                     # PostgreSQL, the risk service, the app, traffic and analysts; opens the dashboard
```

The dashboard is at **http://localhost:8081/dashboard**. Then:

```powershell
.\demo.cmd risk-stop           # kill the risk service: the breaker opens, the fallback rules decide
.\demo.cmd risk-start          # start it again: the model takes over
.\demo.cmd analysts-stop       # the simulated analysts go off duty: work the cases yourself on the dashboard
.\demo.cmd analysts-start      # they come back
.\demo.cmd status              # who is deciding, the desk, reconciliation
.\demo.cmd stop                # stop everything; prints what the traffic and the analysts did
```

Run the tests (Docker must be running; the Java tests start their own PostgreSQL containers):

```powershell
.\mvnw test                                         # 293 Java tests, 3 to 4 minutes
cd risk-service; .\.venv\Scripts\python.exe -m pytest   # 161 Python tests (the demo creates the .venv)
```

Without the demo script, on macOS or Linux, or for the options: [DEMO.md](docs/DEMO.md#running-it-by-hand).

## Documentation

| Document | What is in it |
|---|---|
| [DESIGN.md](docs/DESIGN.md) | Every design decision (D1 to D18): why, the alternatives not taken, the trade-off. Lock order, money per path |
| [TESTING.md](docs/TESTING.md) | The tests by area, how to run each kind, crash tests, and the deliberate bugs each milestone's tests caught |
| [API.md](docs/API.md) | Every endpoint, every error code, idempotency rules, examples |
| [DEMO.md](docs/DEMO.md) | The demo and its options, a recorded run, running by hand, settings, the benchmark |
| [Model card](risk-service/MODEL_CARD.md) | The fraud model: data, features, results, thresholds, limitations |
| [Risk service](risk-service/README.md) | The Python service: setup, the dataset, the API |
| [Benchmark results](bench/results.json) | The raw numbers behind the benchmark |
| [Release notes](docs/RELEASE_NOTES_v1.0.0.md) | What v1.0.0 contains |

## Stack

| Part | Choice |
|---|---|
| App | Java 25, Spring Boot 4.2.0 (Spring MVC, JDBC, Actuator), Maven wrapper |
| Database | PostgreSQL 18.7 in Docker, Flyway migrations |
| Risk service | Python 3.14: XGBoost 3.4, scikit-learn 1.9, FastAPI 0.165 on uvicorn |
| Dashboard | One HTML page, plain JavaScript and SVG, server-sent events; no build step |
| Tests | JUnit 6 and Testcontainers 2.0 against real PostgreSQL; pytest |
| CI | GitHub Actions: both test suites on every push and pull request |

## Known limitations

LedgerGuard is a portfolio project, not a production payments system.

- **No authentication.** Anyone who can reach the app can make payments, fund accounts and decide reviews. It listens on `127.0.0.1` only for that reason, and must not be exposed as it is.
- **Analyst identity is self-declared.** A decision names its analyst in the request body; anyone can send any analyst's name.
- **One instance.** The circuit breaker, the live metrics and the dashboard's event stream live in the app's memory, and it has only been run and tested as a single instance.
- **Synthetic data.** The model is trained on PaySim, a simulation whose fraud is almost separable. It would wrongly decline honest customers who send their whole balance ([model card](risk-service/MODEL_CARD.md#limitations)).
- **No retraining or monitoring.** The model is trained once and committed; there is no drift detection, feedback from analysts' decisions or retraining pipeline.
- **INR only.** Each account has a currency column, but only INR is allowed.
- **Idempotency keys never expire, and are global**, not per client: there are no clients without authentication. Funding has no idempotency key; it is an admin tool for test money.
- **The one-command demo is Windows-only** (PowerShell 5.1). The app, the tests and the Python scripts run anywhere.
- **Benchmark numbers come from one laptop**, with everything on the same machine. They are not a capacity claim.

## Project layout

```
src/main/java/com/ledgerguard/
  ledger/            double-entry ledger: accounts, funding, transfers, SUSPENSE moves
  payments/          payments, idempotency, scoring before locking, review holds and decisions
  risk/              risk service client, response validation, circuit breaker, fallback rules
  analysts/          the analyst desk: routing, leases, rebalancing, the desk job
  reconciliation/    the read-only reconciliation check
  live/              the dashboard's metrics and event stream
  api/               the error format and strict JSON reading
src/main/resources/
  db/migration/      Flyway migrations V1 to V5
  static/dashboard/  the dashboard: one HTML page, CSS and JavaScript
src/test/java/       293 tests, most against Testcontainers PostgreSQL
risk-service/        the fraud model and the Python risk service, with its own tests
demo.cmd, demo/      the one-command demo, the traffic generator, the simulated analysts
bench/               the benchmark and its results
docs/                design, testing, API, demo, release notes, screenshots
```

## Roadmap

| Milestone | Scope |
|---|---|
| M0 | Skeleton: Spring Boot, PostgreSQL, Flyway, `/health`, Testcontainers, CI |
| M1 | Ledger core: double-entry postings, safe concurrent transfers, reconciliation |
| M2 | Payments API: idempotency keys, crash and retry safety |
| M3 | Fraud model: XGBoost trained on PaySim, served by a Python risk service |
| M4 | Live scoring: fallback rules and a circuit breaker, review holds, live dashboard, demo, benchmark |
| M4b | Analyst desk: push assignment with caps, a shared queue by deadline and risk, leases, rebalancing |
| **M5 (v1.0.0)** | Documentation, screenshots, version, release |
