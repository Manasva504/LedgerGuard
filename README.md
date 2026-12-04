# LedgerGuard

[![CI](https://github.com/Manasva504/LedgerGuard/actions/workflows/ci.yml/badge.svg)](https://github.com/Manasva504/LedgerGuard/actions/workflows/ci.yml)

A payments backend that never loses or double-applies money, and scores every payment for fraud in real time with a model trained and measured in this project.

> **Status: M1, the ledger core.** A double-entry ledger inside the app: accounts, transfers that stay correct under heavy concurrency, and a reconciliation check. There is no payments API yet: it arrives in M2. See the [roadmap](#roadmap).

## Stack

| Part | Choice |
|---|---|
| Language | Java 25 (LTS) |
| Framework | Spring Boot 4.2.0: Spring MVC, Actuator, JDBC |
| Database | PostgreSQL 18.7, run in Docker |
| Migrations | Flyway 12.11 |
| Tests | JUnit 6 (Jupiter) and Testcontainers 2.0: the tests run against a real PostgreSQL |
| Build | Maven wrapper: Maven 3.10.2 is downloaded automatically |
| CI | GitHub Actions |

## Prerequisites

- JDK 25, for example [Eclipse Temurin 25](https://adoptium.net/), with `JAVA_HOME` pointing at it
- [Docker Desktop](https://www.docker.com/products/docker-desktop/) (on Windows, with WSL 2), running
- Git

You don't need to install Maven: `mvnw` downloads the right version the first time it runs.

## Run it locally

The commands are for Windows PowerShell. On macOS or Linux, use `./mvnw` instead of `.\mvnw` and `curl` instead of `curl.exe`.

```powershell
git clone https://github.com/Manasva504/LedgerGuard.git
cd LedgerGuard
docker compose up -d --wait   # start PostgreSQL on localhost:5432 and wait until it is ready
.\mvnw spring-boot:run        # start the app on http://localhost:8080
```

If port 8080 is already in use, choose another port for this terminal session first: `$env:SERVER_PORT = '8081'`.

The app listens on `127.0.0.1` only (`server.address` in `application.properties`), so it is reachable from this machine but not from the network, like the database port. This matters because the admin endpoint below has no authentication yet.

In a second terminal, check the app's health:

```powershell
curl.exe http://localhost:8080/health
```

```json
{
  "components": {
    "db": { "details": { "database": "PostgreSQL", "validationQuery": "isValid()" }, "status": "UP" },
    "livenessState": { "status": "UP" },
    "ping": { "status": "UP" },
    "readinessState": { "status": "UP" }
  },
  "groups": ["liveness", "readiness"],
  "status": "UP"
}
```

`/health` returns HTTP 200 with `"status": "UP"` when the app can reach its database, and HTTP 503 with `"status": "DOWN"` when it cannot.

To stop, press `Ctrl+C` in the app's terminal, then run `docker compose down`. Add `-v` to also delete the database's data.

## The ledger

Money is stored as a whole number of **paise** (`BIGINT`), never as a floating-point number. Only INR is supported for now; each account has a currency column for later.

**Double entry.** Every movement of money is one *journal entry* with two *postings* that sum to zero. A posting's amount is signed: positive increases the account's balance, negative decreases it. A transfer of ₹25.50 from A to B is one entry with the postings A −2550 and B +2550.

**Where money comes from.** A system account named `FUNDING` is the only source of money. `fund(account, amount)` moves money from `FUNDING` into a customer account, so `FUNDING` goes negative: minus its balance is all the money held by customers, and the sum of every balance in the ledger is always exactly zero. Customer accounts can never go below zero. `transfer` works only between customer accounts.

**Concurrency.** Each transfer is one database transaction. It locks both accounts with `SELECT ... FOR UPDATE`, always in ascending account-ID order, so transfers in opposite directions queue instead of deadlocking. It then checks the balance, writes the entry and its postings, and updates both cached balances.

**What the database enforces** (in `V2__ledger_core.sql`), even against code bugs or manual SQL:
- foreign keys and `NOT NULL` throughout; no zero-amount postings; one posting per account per entry;
- a customer balance can never be negative;
- every journal entry has at least two postings that sum to zero, checked at commit by a deferred constraint trigger;
- postings and journal entries are append-only: a mistake is corrected with a new, reversing entry.

**Reconciliation.** Each account keeps a cached balance, updated in the same transaction as its postings. The reconciliation check recomputes every balance from the postings and reports:
- accounts whose cached balance differs from the sum of their postings;
- unbalanced journal entries;
- negative customer balances;
- a total that is not zero.

It runs in a read-only transaction and never changes anything.

```powershell
curl.exe http://localhost:8080/admin/reconciliation
```

```json
{
  "checkedAt": "2026-12-04T08:30:00.123456Z",
  "clean": true,
  "accountsChecked": 1,
  "journalEntriesChecked": 0,
  "totalBalancePaise": 0,
  "balanceMismatches": [],
  "unbalancedEntries": [],
  "negativeCustomerAccounts": []
}
```

The endpoint always returns HTTP 200; `"clean": false` signals a problem.

> **Warning:** `/admin/reconciliation` has **no authentication** in M1 and shows account IDs and balances. It is only safe because the app listens on `127.0.0.1`. It must be protected before the app is deployed anywhere.

## Run the tests

```powershell
.\mvnw test
```

Docker must be running. The tests start their own throwaway PostgreSQL 18.7 container with Testcontainers, so they don't use or change the `docker compose` database. The first run downloads Maven, the dependencies and the PostgreSQL image, so it takes a few minutes; later runs take under a minute.

After every test, the ledger invariants are checked: reconciliation is clean, every journal entry is balanced, and all balances sum to zero. The tests include:
- every refusal case (bad amount, same account, unknown or non-customer account, insufficient funds), each checked to change nothing;
- the database rules on their own, using raw SQL;
- reconciliation finding deliberately corrupted data;
- concurrency: 200 transfers in both directions between two accounts, an overdraft race, and a stress run of 5,000 random parallel transfers across 10 accounts.

Tests run one at a time, because some assertions count rows across the whole database. To run one test class:

```powershell
.\mvnw test "-Dtest=ConcurrencyTest"
```

CI runs the same tests on every push and every pull request.

## Project layout

```
src/main/java/com/ledgerguard/
  ledger/                            accounts, funding and transfers (LedgerService)
  reconciliation/                    reconciliation check and GET /admin/reconciliation
src/main/resources/
  application.properties             database connection, server address and /health settings
  db/migration/                      Flyway migrations (V1 is intentionally empty; V2 is the ledger)
src/test/java/com/ledgerguard/       tests, run against a Testcontainers PostgreSQL
docker-compose.yml                   local PostgreSQL for running the app
.github/workflows/ci.yml             CI: the tests on every push and pull request
```

## Roadmap

| Milestone | Scope |
|---|---|
| M0 | Skeleton: Spring Boot, PostgreSQL, Flyway, `/health`, Testcontainers, CI |
| **M1 (current)** | Ledger core: double-entry accounts and postings, safe concurrent transfers, reconciliation |
| M2 | Payments API: idempotency keys, crash and retry safety |
| M3 | Fraud model: Python service trained on PaySim, measured by precision, recall and PR-AUC |
| M4 | Real-time scoring: fallback rules when the risk service is down, review queue, live dashboard |
| M5 | Release v1.0.0: architecture docs, benchmarks, demo |
