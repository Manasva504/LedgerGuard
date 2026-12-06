# LedgerGuard

[![CI](https://github.com/Manasva504/LedgerGuard/actions/workflows/ci.yml/badge.svg)](https://github.com/Manasva504/LedgerGuard/actions/workflows/ci.yml)

A payments backend that never loses or double-applies money, and scores every payment for fraud in real time with a model trained and measured in this project.

> **Status: M3, the fraud model.** A fraud model trained and measured on the public PaySim dataset, served by a small Python service in [`risk-service/`](risk-service/). The Java payments API from M2 does not call it yet: that wiring is M4. See the [roadmap](#roadmap).

## Stack

| Part | Choice |
|---|---|
| Language | Java 25 (LTS) |
| Framework | Spring Boot 4.2.0: Spring MVC, Actuator, JDBC |
| Database | PostgreSQL 18.7, run in Docker |
| Migrations | Flyway 12.11 |
| Tests | JUnit 6 (Jupiter) and Testcontainers 2.0: the tests run against a real PostgreSQL |
| Build | Maven wrapper: Maven 3.10.2 is downloaded automatically |
| Risk service | Python 3.14: XGBoost 3.4, scikit-learn 1.9, FastAPI 0.165 on uvicorn, pytest |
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

The app listens on `127.0.0.1` only (`server.address` in `application.properties`), so it is reachable from this machine but not from the network, like the database port. This matters because nothing has authentication yet: not the payments API, and not the admin-style endpoints for funding and reconciliation.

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

**Database timeouts.** When the database goes away, `/health` reports DOWN, and API requests answer 503 `DATABASE_UNAVAILABLE`, within about 3 seconds instead of the connection pool's default 30. The settings, and why each has its value, are in `application.properties`:

| Setting | Value | Covers |
|---|---|---|
| `hikari.connection-timeout` | 3 s | The longest any request waits for a database connection |
| `hikari.validation-timeout` | 2 s | Checking that a pooled connection still works |
| driver `connectTimeout` | 2 s | Opening a TCP connection to a database host that is down |
| driver `loginTimeout` | 3 s | A database that accepts the connection but never answers |
| driver `socketTimeout` | 10 s | Safety net: a query on an already-open connection when the database hangs |

The tests measure both cases: database stopped, about 3 s; database frozen with `docker pause`, about 4 s.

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
- a total that is not zero;
- payments without their idempotency record, and POSTED payments whose journal entry does not move exactly the payment's amount between its two accounts.

It runs in a read-only transaction and never changes anything.

```powershell
curl.exe http://localhost:8080/admin/reconciliation
```

```json
{
  "checkedAt": "2026-12-05T08:30:00.123456Z",
  "clean": true,
  "accountsChecked": 1,
  "journalEntriesChecked": 0,
  "paymentsChecked": 0,
  "totalBalancePaise": 0,
  "balanceMismatches": [],
  "unbalancedEntries": [],
  "negativeCustomerAccounts": [],
  "paymentProblems": []
}
```

The endpoint always returns HTTP 200; `"clean": false` signals a problem.

> **Warning:** `/admin/reconciliation` has **no authentication** and shows account IDs and balances. It is only safe because the app listens on `127.0.0.1`. It must be protected before the app is deployed anywhere.

## The payments API

JSON in and out, with camelCase field names. Money is always a whole number of paise. Timestamps are ISO-8601 in UTC. The examples use PowerShell's `Invoke-RestMethod`, which throws on HTTP errors; use `curl.exe -i` to see error responses.

| Method and path | What it does | Success |
|---|---|---|
| `POST /accounts` | Creates a customer account with a balance of zero | 201 |
| `GET /accounts/{id}` | Reads an account, including the SYSTEM account `FUNDING` | 200 |
| `POST /accounts/{id}/fund` | Admin-style: creates test money in a customer account from `FUNDING` | 200 |
| `POST /payments` | Pays from one customer account to another. The `Idempotency-Key` header is required. | 201 |
| `GET /payments/{id}` | Reads a payment | 200 |

```powershell
$base = 'http://localhost:8080'
$asha = Invoke-RestMethod -Method Post "$base/accounts" -ContentType application/json -Body '{"name":"Asha"}'
$ravi = Invoke-RestMethod -Method Post "$base/accounts" -ContentType application/json -Body '{"name":"Ravi"}'
Invoke-RestMethod -Method Post "$base/accounts/$($asha.id)/fund" -ContentType application/json -Body '{"amountPaise":100000}'

$key  = [guid]::NewGuid().ToString()
$body = @{ fromAccountId = $asha.id; toAccountId = $ravi.id; amountPaise = 2550 } | ConvertTo-Json
Invoke-RestMethod -Method Post "$base/payments" -ContentType application/json -Headers @{ 'Idempotency-Key' = $key } -Body $body
```

An account (`POST /accounts` returns it with HTTP 201 and `Location: /accounts/2`):

```json
{"id":2,"name":"Asha","type":"CUSTOMER","currency":"INR","balancePaise":0,"createdAt":"2026-12-05T10:15:30.123456Z"}
```

A funding (`POST /accounts/2/fund`, HTTP 200):

```json
{"accountId":2,"amountPaise":100000,"balancePaise":100000,"journalEntryId":1}
```

A payment (`POST /payments`, HTTP 201 and `Location: /payments/1`):

```json
{"id":1,"fromAccountId":2,"toAccountId":3,"amountPaise":2550,"currency":"INR","status":"POSTED",
 "declineReason":null,"journalEntryId":2,"createdAt":"2026-12-05T10:16:00.000001Z","updatedAt":"2026-12-05T10:16:00.000001Z"}
```

**Payments are decided before money moves.** A payment's `status` is `POSTED` (money moved; `journalEntryId` is set) or `DECLINED` (no money moved; `declineReason` says why, `INSUFFICIENT_FUNDS` for now). A declined payment is still a payment: it is stored and returned with HTTP 201, and clients must read `status`. M4 adds risk scoring and a third outcome, `REVIEW`.

The amount must be from 1 paisa to 10¹² paise (₹1,000 crore). The same cap applies to funding. It keeps the `FUNDING` account's ever-falling balance millions of operations away from overflowing.

### Errors

Every error, including an unknown route or a wrong HTTP method, has the same shape. `details` is always an object; its contents depend on the code.

```json
{"code":"VALIDATION_FAILED","message":"The request has 2 invalid fields.",
 "details":{"fields":[{"field":"amountPaise","issue":"is required"},{"field":"toAccountId","issue":"is required"}]}}
```

| HTTP | `code` | When |
|---|---|---|
| 400 | `MALFORMED_JSON` | The body is missing, not valid JSON, not one object, has duplicate fields or trailing content |
| 400 | `VALIDATION_FAILED` | Field problems, all listed and sorted by field: missing or null, wrong type, a decimal or quoted number, an amount out of range, an unknown field, a blank or too-long name, the same account on both sides, a non-numeric ID in the path |
| 400 | `IDEMPOTENCY_KEY_MISSING` | `POST /payments` without the header |
| 400 | `IDEMPOTENCY_KEY_INVALID` | Not exactly one value of 16 to 64 characters from `A-Z a-z 0-9 _ -` |
| 400 | `BAD_REQUEST` | The web server rejected the request before it reached the API |
| 404 | `ACCOUNT_NOT_FOUND` | `GET /accounts/{id}` or `POST /accounts/{id}/fund` for an account that does not exist |
| 404 | `PAYMENT_NOT_FOUND` | `GET /payments/{id}` for a payment that does not exist |
| 404 | `NOT_FOUND` | No such endpoint |
| 405 | `METHOD_NOT_ALLOWED` | Wrong HTTP method; `details.allowed` lists the right ones |
| 406 | `NOT_ACCEPTABLE` | The client does not accept JSON |
| 409 | `IDEMPOTENCY_KEY_REUSED` | The key was already used for a different payment request |
| 415 | `UNSUPPORTED_MEDIA_TYPE` | The body is not `application/json` |
| 422 | `UNKNOWN_ACCOUNT` | A payment names an account that does not exist; `details.field` says which side |
| 422 | `ACCOUNT_NOT_CUSTOMER` | A payment involves the `FUNDING` account, or someone tries to fund `FUNDING` itself |
| 503 | `RETRY_LATER` | Waited more than 5 s for another request with the same key or on the same accounts. Nothing was changed; comes with `Retry-After: 1`. |
| 503 | `DATABASE_UNAVAILABLE` | No database connection within 3 s |
| 500 | `INTERNAL_ERROR` | Anything unexpected. The body never contains internal details; the server logs them. |

404 means the resource in the URL does not exist. 422 means the request is well-formed but an account it refers to cannot be used. Insufficient funds is not an error: it is a `DECLINED` payment.

### Idempotency keys

`POST /payments` requires an `Idempotency-Key` header: a value of your choice, 16 to 64 characters from `A-Z a-z 0-9 _ -`, such as a UUID. Keys are case-sensitive. Send the same key again whenever you are unsure whether a payment went through, for example after a timeout or a dropped connection.

- **Same key, same request:** you get the stored response, with the same status and byte-identical body, plus the header `Idempotent-Replayed: true`. No second payment is made. "Same request" means the same values; whitespace and field order don't matter.
- **Same key, different request:** 409 `IDEMPOTENCY_KEY_REUSED`, and nothing changes.
- **A declined payment is stored too.** Retrying its key returns the same decline, even if the account has been funded since. To try again, use a new key.
- **A key is used up only when a payment is created.** Requests refused with 400, 415, 422 or 503 store nothing, so you can fix the request and send it with the same key.
- **Two requests with the same key at the same moment:** the second waits until the first has finished, then gets its stored response. If it waits more than 5 s, it gets 503 `RETRY_LATER` and nothing changes.

**How it works.** Everything about one new payment happens in **one database transaction** (D5):
1. take a lock on the key (a PostgreSQL advisory lock), which makes concurrent requests with the same key wait;
2. look for a stored response under the key;
3. lock both accounts and decide (D6);
4. write the journal entry and postings (if POSTED);
5. write the payment;
6. write the idempotency record, containing a SHA-256 hash of the request's values and the exact response body;
7. commit.

A crash before the commit leaves nothing behind, so the retry runs normally. A crash after the commit leaves the stored response, so the retry replays it.

The database also enforces this, in `V3__payments.sql`:
- a deferred trigger refuses to commit a payment without its idempotency record, or a POSTED payment whose journal entry does not match it;
- the key's primary key means that even a bug that skipped the lock could not store two payments under one key;
- payments are append-only, and stored responses never change.

**Known limitations:**
- **Keys never expire.** That costs one small row per payment. A later milestone can delete old keys after a set time; clients must then know that a key reused after that time creates a new payment.
- **Keys are global, not per client**, because there is no authentication yet. Another client that chose the same key would get your stored response. Random keys such as UUIDs make this practically impossible. With authentication, keys will be scoped to the client.
- **Funding has no idempotency key.** It is an admin tool for creating test money, and retrying it funds twice.

## The risk service

[`risk-service/`](risk-service/) holds the fraud model and the service that serves it. Its [README](risk-service/README.md) covers setup, the dataset and the API; the [model card](risk-service/MODEL_CARD.md) covers the data, the features, the results and the limitations.

- **The model** scores a payment before money moves (D6), from five facts LedgerGuard knows at that moment: the amount, both balances, the local hour, and how many payments the destination has received.
- **The service** answers `POST /score` with a score, a band (ALLOW, REVIEW or DECLINE), reason codes and the model version, in about 2.4 ms (p50) and 5.9 ms (p99).
- **The thresholds** (D8) were chosen on validation days, then measured on later days. On the test days the model declined all 534 frauds and no genuine payment, and sent 0.69% of payments (8.5 a day) to review.

Those results reflect PaySim's simulated fraud, which is almost separable. A one-line rule, "decline when the amount equals the source balance", catches 96.6% of it.

> **Warning:** the model is not fit for real payments. PaySim's fraudsters almost always send the whole balance and its genuine customers never do, so the model declines honest customers who send their whole balance, for example when moving savings. A real deployment would need real data and retraining. See the model card's [limitations](risk-service/MODEL_CARD.md#limitations).

## Run the tests

```powershell
.\mvnw test
```

The risk service has its own tests, which need Python 3.14 but neither Docker nor the dataset (setup in [its README](risk-service/README.md#setup)):

```powershell
cd risk-service
.\.venv\Scripts\python.exe -m pytest
```

Docker must be running. The tests start their own throwaway PostgreSQL 18.7 containers with Testcontainers, so they don't use or change the `docker compose` database. The first run downloads Maven, the dependencies and the PostgreSQL image, so it takes a few minutes; later runs take about two minutes, most of it the crash tests.

After every test, the ledger invariants are checked twice, by the reconciliation service and by independent SQL: every journal entry is balanced, all balances sum to zero, and every payment has its idempotency record and matches its journal entry. The tests include:
- every endpoint's normal path and every error case, with the exact HTTP status and error body, each refusal checked to change nothing and to leave its idempotency key unused;
- idempotency: the same key twice, the same key with a different body, a declined payment retried, and 50 threads sending the same key at the same moment (repeated 20 times), with exactly one payment every time;
- the database rules on their own, using raw SQL;
- reconciliation finding deliberately corrupted data;
- concurrency: 200 transfers in both directions between two accounts, an overdraft race, and a stress run of 5,000 random parallel transfers across 10 accounts;
- crash tests and database-timeout tests (below).

### Crash tests

`CrashTest` runs the real application as a **separate process**. It kills that process forcibly in the middle of a payment (TerminateProcess on Windows, SIGKILL on Linux), restarts it on the same database, and checks the result.

To kill at a controlled point, production code calls a `PaymentCheckpoints` hook at five named points in a payment:

| Checkpoint | State |
|---|---|
| `DECIDED` | Locks held, nothing written |
| `LEDGER_WRITTEN` | Journal entry, postings and balances written |
| `PAYMENT_WRITTEN` | Payment row written |
| `KEY_SAVED` | Everything written, not committed |
| `COMMITTED` | Committed, response not yet sent |

In production the hook does nothing. The crash tests start the app with a test-only implementation that blocks the payment at one checkpoint while its transaction stays open. Before the kill, the test confirms through `pg_stat_activity` that the transaction really is open (or, at `COMMITTED`, already committed).

After each kill the tests check four things:
- nothing of an uncommitted payment survives;
- the ledger reconciles;
- after a restart, a retry with the same key pays exactly once (or replays the stored response if the crash came after the commit);
- a declined payment stays declined with no money moved.

Another test sends a second request with the same key while the first is stuck, and gets 503 `RETRY_LATER` after the 5 s lock timeout. `DatabaseTimeoutTest` stops and freezes the database under a running app and measures how fast it reports the problem.

Tests run one at a time, because some assertions count rows across the whole database. To run one test class:

```powershell
.\mvnw test "-Dtest=ConcurrencyTest"
```

CI runs both test suites on every push and every pull request, as two jobs: `test` for the Java app and `risk-service` for the Python service.

## Project layout

```
src/main/java/com/ledgerguard/
  api/                               error format, error codes, strict JSON body reading
  accounts/                          POST /accounts, GET /accounts/{id}, POST /accounts/{id}/fund
  payments/                          POST /payments, GET /payments/{id}, idempotency, decisions
  ledger/                            accounts, funding and transfers (LedgerService)
  reconciliation/                    reconciliation check and GET /admin/reconciliation
src/main/resources/
  application.properties             database connection and timeouts, server address, /health settings
  db/migration/                      Flyway migrations (V1 empty; V2 the ledger; V3 payments and idempotency)
src/test/java/com/ledgerguard/       tests, run against Testcontainers PostgreSQL
  crash/                             crash and database-timeout tests, run against the app as a separate process
risk-service/                        the fraud model and the Python risk service (M3)
  risk_service/                      features, training, evaluation, the FastAPI service
  models/                            the trained model, its thresholds and golden examples
  reports/                           generated results, data analysis, charts, latency
  tests/                             pytest; runs without the dataset
  MODEL_CARD.md                      what the model is, how it was measured, its limitations
docker-compose.yml                   local PostgreSQL for running the app
.github/workflows/ci.yml             CI: both test suites on every push and pull request
```

## Roadmap

| Milestone | Scope |
|---|---|
| M0 | Skeleton: Spring Boot, PostgreSQL, Flyway, `/health`, Testcontainers, CI |
| M1 | Ledger core: double-entry accounts and postings, safe concurrent transfers, reconciliation |
| M2 | Payments API: idempotency keys, crash and retry safety |
| **M3 (current)** | Fraud model: Python service trained on PaySim, measured by precision, recall and PR-AUC |
| M4 | Real-time scoring: fallback rules when the risk service is down, review queue, live dashboard |
| M5 | Release v1.0.0: architecture docs, benchmarks, demo |
